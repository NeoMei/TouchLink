from __future__ import annotations

import asyncio
from datetime import timedelta
import os
from pathlib import Path
import shutil
import socket
import subprocess
import time

import pytest
from httpx import ASGITransport, AsyncClient
from sqlalchemy import select, text, update

from app.core.security import hash_secret
from app.db.models import (
    Base,
    Device,
    ServiceSubscription,
    WeChatCsChannelGrant,
    WeChatCsDeviceAuthorization,
    WeChatCsEventLog,
    utcnow,
)
from app.main import create_app
from app.services.wechat_cs_superbots import USER_CODE_ALPHABET, cleanup_stale_superbots_records


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


class _LocalPgCluster:
    def __init__(self, root: Path) -> None:
        self.root = root
        self.data_dir = root / "pgdata"
        self.log_file = root / "pg.log"
        self.port = _free_port()
        self.pg_ctl = shutil.which("pg_ctl")
        self.initdb = shutil.which("initdb")
        self.postgres = shutil.which("postgres")
        self.started = False

    def start(self) -> str:
        if os.getenv("TEST_POSTGRES_URL"):
            return os.environ["TEST_POSTGRES_URL"]
        if not (self.pg_ctl and self.initdb and self.postgres):
            raise RuntimeError("PostgreSQL binaries not found on PATH and TEST_POSTGRES_URL not set")
        self.data_dir.mkdir(parents=True, exist_ok=True)
        subprocess.run(
            [
                self.initdb,
                "-D",
                str(self.data_dir),
                "-U",
                "postgres",
                "-A",
                "trust",
                "-E",
                "UTF8",
            ],
            check=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
        opts = f"-p {self.port} -h 127.0.0.1 -c unix_socket_directories="
        subprocess.run(
            [
                self.pg_ctl,
                "-D",
                str(self.data_dir),
                "-l",
                str(self.log_file),
                "-o",
                opts,
                "-w",
                "start",
            ],
            check=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
        self.started = True
        return f"postgresql+asyncpg://postgres@127.0.0.1:{self.port}/postgres"

    def stop(self) -> None:
        if self.started and self.pg_ctl:
            subprocess.run(
                [self.pg_ctl, "-D", str(self.data_dir), "-m", "immediate", "-w", "stop"],
                check=False,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
            )


@pytest.fixture(scope="module")
def isolated_pg_url(tmp_path_factory):
    pg_dir = tmp_path_factory.mktemp("isolated_pg")
    cluster = _LocalPgCluster(pg_dir)
    url = cluster.start()
    try:
        yield url
    finally:
        cluster.stop()


def _make_app_for_backend(backend: str, tmp_path: Path, pg_url: str):
    if backend == "postgres":
        return create_app(
            database_url=pg_url,
            redis_url="",
            bootstrap_demo=True,
            start_background_loops=False,
        )
    db_path = tmp_path / "consent.db"
    return create_app(
        database_url=f"sqlite+aiosqlite:///{db_path}",
        redis_url="",
        bootstrap_demo=True,
        start_background_loops=False,
    )


async def _reset_pg_tables(app) -> None:
    if not app.state.db.database_url.startswith("postgresql"):
        return
    table_names = ", ".join(t.name for t in reversed(Base.metadata.sorted_tables))
    async with app.state.db.engine.begin() as conn:
        await conn.execute(text(f"TRUNCATE TABLE {table_names} RESTART IDENTITY CASCADE"))
    from app.bootstrap import bootstrap_demo_if_empty

    await bootstrap_demo_if_empty(app.state.db)


class _SimPhoneWs:
    def __init__(self, hub, device_id: str) -> None:
        self._hub = hub
        self._dev = device_id
        self.screen = "home"
        self.search_text = ""
        self.active_chat = "赵先生"
        self.chat_inputs: dict[str, str] = {}
        self.sent_bubbles: list[str] = []

    def _obs(self) -> dict:
        base = {
            "ts_ms": int(time.time() * 1000),
            "snapshot_id": "snap_sb",
            "active_clone_slot": "primary",
            "logged_in_wechat_id": "wx_sb_01",
            "pkg": "com.tencent.mm",
            "screen_w": 1080,
            "screen_h": 2400,
            "screenshot_b64": "",
        }
        if self.screen == "home":
            base["nodes"] = [
                {"cls": "android.widget.TextView", "text": "搜索", "bounds": [780, 40, 860, 100]},
                {"cls": "android.widget.TextView", "text": "赵先生 未读 请问发货时间", "bounds": [80, 220, 920, 300]},
                {"cls": "android.widget.TextView", "text": "微信", "bounds": [50, 905, 180, 970]},
                {"cls": "android.widget.TextView", "text": "通讯录", "bounds": [270, 905, 460, 970]},
            ]
        elif self.screen == "search":
            nodes = [{"cls": "android.widget.EditText", "text": self.search_text or "搜索", "bounds": [120, 50, 880, 110]}]
            if self.search_text:
                nodes.append({"cls": "android.widget.TextView", "text": self.search_text, "bounds": [160, 220, 620, 280]})
            base["nodes"] = nodes
        elif self.screen == "chat":
            nodes = [
                {"cls": "android.widget.TextView", "text": self.active_chat, "bounds": [180, 50, 480, 105]},
            ]
            for idx, msg in enumerate(self.sent_bubbles):
                y = 380 + idx * 80
                nodes.append({"cls": "android.widget.TextView", "text": msg, "bounds": [340, y, 920, y + 60]})
            cur_input = self.chat_inputs.get(self.active_chat, "")
            nodes.extend(
                [
                    {"cls": "android.widget.EditText", "text": cur_input, "bounds": [140, 910, 780, 980]},
                    {"cls": "android.widget.Button", "text": "发送", "bounds": [840, 910, 980, 980]},
                ]
            )
            base["nodes"] = nodes
        else:
            base["nodes"] = []
        return base

    async def send_json(self, frame: dict) -> None:
        method = frame.get("method", "")
        params = frame.get("params") or {}
        action = params.get("action") or {}
        act_type = str(action.get("type") or "")
        if method == "observe.snapshot":
            self._hub.resolve_response(self._dev, {"jsonrpc": "2.0", "id": frame["id"], "result": {"observation": self._obs()}})
            return
        if method == "action.exec":
            if act_type == "open_app":
                self.screen = "home"
            elif act_type == "tap":
                x, y = int(action.get("x", 0)), int(action.get("y", 0))
                if self.screen == "home" and x >= 700 and y <= 150:
                    self.screen = "search"
                    self.search_text = ""
                elif self.screen == "search" and 180 <= y <= 320:
                    self.active_chat = self.search_text or "赵先生"
                    self.screen = "chat"
                elif self.screen == "chat" and x >= 800 and y >= 880:
                    draft = self.chat_inputs.pop(self.active_chat, "")
                    if draft:
                        self.sent_bubbles.append(draft)
            elif act_type == "set_text":
                txt = str(action.get("text") or "")
                if self.screen == "search":
                    self.search_text = txt
                elif self.screen == "chat":
                    prev = "" if action.get("clear_first") else self.chat_inputs.get(self.active_chat, "")
                    self.chat_inputs[self.active_chat] = f"{prev}{txt}"
            res = {"ok": True, "executor": "a11y"}
            if params.get("return_observe"):
                res["observation"] = self._obs()
            self._hub.resolve_response(self._dev, {"jsonrpc": "2.0", "id": frame["id"], "result": res})


async def _register_test_device(
    app,
    device_id: str,
    *,
    owner_user_id: str | None,
    tenant_id: str | None,
    model_name: str = "TestPhone",
) -> None:
    async with app.state.db.session_factory() as session:
        dev = await session.get(Device, device_id)
        if dev is None:
            session.add(
                Device(
                    id=device_id,
                    owner_user_id=owner_user_id,
                    tenant_id=tenant_id,
                    pool_name="standard",
                    token_hash=hash_secret(f"devtok_{device_id}"),
                    model_name=model_name,
                    status="idle",
                )
            )
        else:
            dev.owner_user_id = owner_user_id
            dev.tenant_id = tenant_id
            dev.model_name = model_name
        await session.commit()


async def _setup_eligible_sub(
    app,
    client: AsyncClient,
    username: str = "sb_owner",
    device_id: str = "phone-sb-01",
    *,
    wechat_id: str = "wx_sb_01",
    model_name: str = "TestPhone",
):
    login = await client.post("/api/v1/auth/dev-login", json={"username": username, "role": "user"})
    assert login.status_code == 200
    login_body = login.json()
    hdr = {"Authorization": f"Bearer {login_body['access_token']}"}
    user_info = login_body["user"]
    user_id = user_info["id"]
    tenant_id = user_info["tenant_id"]
    assert tenant_id

    await _register_test_device(
        app,
        device_id,
        owner_user_id=user_id,
        tenant_id=tenant_id,
        model_name=model_name,
    )

    inst = await client.post(
        "/api/v1/services/wechat-cs/instances",
        headers=hdr,
        json={
            "account_label": "SuperBots 专属客服",
            "wechat_account_name": "小灵外部客服",
            "wechat_id": wechat_id,
            "wechat_clone_slot": "primary",
            "bound_device_id": device_id,
            "mode": "external_mcp",
            "external_reply_only": True,
        },
    )
    assert inst.status_code == 201
    sub = inst.json()["subscription"]
    mcp_token = inst.json()["new_mcp_token"]
    return hdr, user_id, tenant_id, sub, mcp_token


@pytest.mark.parametrize("backend", ["postgres", "sqlite"])
@pytest.mark.asyncio
async def test_superbots_device_consent_end_to_end_and_concurrency(backend: str, tmp_path: Path, isolated_pg_url: str):
    app = _make_app_for_backend(backend, tmp_path, isolated_pg_url)
    async with app.router.lifespan_context(app):
        await _reset_pg_tables(app)
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://127.0.0.1") as client:
            hdr, user_id, _, sub, old_mcp_token = await _setup_eligible_sub(
                app,
                client,
                "pg_owner",
                "phone-e2e-1",
                model_name="Pixel 8 Pro",
            )
            sub_id = sub["id"]

            dev_res = await client.post("/api/v1/services/wechat-cs/superbots/device", json={})
            assert dev_res.status_code == 200
            dev_body = dev_res.json()
            device_code = dev_body["device_code"]
            user_code = dev_body["user_code"]
            assert dev_body["expires_in"] == 300
            assert dev_body["interval"] == 5
            assert len(user_code) == 8
            assert all(ch in USER_CODE_ALPHABET for ch in user_code)
            assert device_code.startswith("tl_sbd_")

            async with app.state.db.session_factory() as session:
                auth_row = (
                    await session.execute(
                        select(WeChatCsDeviceAuthorization).where(WeChatCsDeviceAuthorization.user_code == user_code)
                    )
                ).scalar_one()
                assert auth_row.device_code_hash == hash_secret(device_code)
                assert auth_row.device_code_hash != device_code

            p1 = await client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": device_code})
            assert p1.status_code == 200
            assert p1.json() == {"status": "pending"}

            consent = await client.get(f"/api/v1/services/wechat-cs/superbots/consent?user_code={user_code}", headers=hdr)
            assert consent.status_code == 200
            c_body = consent.json()
            assert c_body["found"] is True
            assert c_body["user_code"] == user_code
            assert c_body["status"] == "pending"
            assert c_body["expires_in"] > 0
            assert len(c_body["permissions"]) >= 3
            assert len(c_body["excluded_permissions"]) >= 3
            inst_entry = next(i for i in c_body["instances"] if i["id"] == sub_id)
            assert inst_entry["eligible"] is True
            assert inst_entry["blockers"] == []
            assert inst_entry["missing_fields"] == []
            assert inst_entry["bound_device_model"] == "Pixel 8 Pro"
            assert inst_entry["bound_device_online"] is False

            approve = await client.post(
                "/api/v1/services/wechat-cs/superbots/consent/approve",
                headers=hdr,
                json={"user_code": user_code, "subscription_id": sub_id},
            )
            assert approve.status_code == 200
            ap_body = approve.json()
            assert ap_body["ok"] is True
            assert ap_body["status"] == "approved"
            assert ap_body["user_code"] == user_code
            assert ap_body["subscription_id"] == sub_id
            assert ap_body["account_label"] == "SuperBots 专属客服"
            assert ap_body["wechat_account_name"] == "小灵外部客服"
            assert "channel_token" not in ap_body

            st_pending = await client.get(f"/api/v1/services/wechat-cs/superbots/status?subscription_id={sub_id}", headers=hdr)
            assert st_pending.status_code == 200
            assert st_pending.json()["authorized"] is False
            assert st_pending.json()["pending_claim"] is True

            poll_results = await asyncio.gather(
                *[
                    client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": device_code})
                    for _ in range(10)
                ]
            )
            approved_resps = [r.json() for r in poll_results if r.json().get("status") == "approved"]
            expired_resps = [r.json() for r in poll_results if r.json().get("status") == "expired"]
            assert len(approved_resps) == 1
            assert len(expired_resps) == 9
            channel_token = approved_resps[0]["channel_token"]
            assert channel_token.startswith("tl_sb_")
            for r in expired_resps:
                assert "channel_token" not in r

            p_again = await client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": device_code})
            assert p_again.status_code == 200
            assert p_again.json() == {"status": "expired"}

            cancel_after_claim = await client.post("/api/v1/services/wechat-cs/superbots/cancel", json={"device_code": device_code})
            assert cancel_after_claim.status_code == 409

            async with app.state.db.session_factory() as session:
                grant_row = (
                    await session.execute(
                        select(WeChatCsChannelGrant).where(WeChatCsChannelGrant.subscription_id == sub_id)
                    )
                ).scalar_one()
                assert grant_row.token_hash == hash_secret(channel_token)
                assert grant_row.token_hash != channel_token
                assert grant_row.user_id == user_id
                logs = list(
                    (
                        await session.execute(
                            select(WeChatCsEventLog).where(WeChatCsEventLog.subscription_id == sub_id)
                        )
                    ).scalars().all()
                )
                for l in logs:
                    assert channel_token not in (l.action_detail or "")
                    assert device_code not in (l.action_detail or "")

            st_claimed = await client.get(f"/api/v1/services/wechat-cs/superbots/status?subscription_id={sub_id}", headers=hdr)
            assert st_claimed.status_code == 200
            assert st_claimed.json()["authorized"] is True
            assert st_claimed.json()["pending_claim"] is False
            assert st_claimed.json()["grant"]["bound_device_id"] == "phone-e2e-1"

            sb_hdr = {"Authorization": f"Bearer {channel_token}"}

            st = await client.get("/api/v1/services/wechat-cs/channel/status", headers=sb_hdr)
            assert st.status_code == 200
            st_body = st.json()
            assert st_body["subscription"]["id"] == sub_id
            assert st_body["subscription"]["wechat_id"] == "wx_sb_01"
            assert "channel_token" not in st.text
            assert old_mcp_token not in st.text

            hub = app.state.ws_hub
            sim_ws = _SimPhoneWs(hub, "phone-e2e-1")
            await hub.attach("phone-e2e-1", sim_ws)
            hub.mark_registered("phone-e2e-1")

            rec = await client.post("/api/v1/services/wechat-cs/channel/reconcile", headers=sb_hdr, json={})
            assert rec.status_code == 200
            assert any(c["customer_name"] == "赵先生" for c in rec.json()["unread_candidates"])

            ev_res = await client.get("/api/v1/services/wechat-cs/channel/events", headers=sb_hdr)
            assert ev_res.status_code == 200
            assert len(ev_res.json()["events"]) >= 1
            next_seq = ev_res.json()["next_cursor_seq"]

            ack_res = await client.post("/api/v1/services/wechat-cs/channel/events/ack", headers=sb_hdr, json={"cursor_seq": next_seq})
            assert ack_res.status_code == 200
            assert ack_res.json()["acknowledged_cursor_seq"] == next_seq

            send_res = await client.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=sb_hdr,
                json={"client_request_id": "sb-req-1", "customer_name": "赵先生", "reply_text": "今天下午顺丰发出"},
            )
            assert send_res.status_code == 200
            assert send_res.json()["ok"] is True
            assert send_res.json()["outbound"]["status"] == "ui_displayed"

            msg_get = await client.get("/api/v1/services/wechat-cs/channel/messages/sb-req-1", headers=sb_hdr)
            assert msg_get.status_code == 200
            assert msg_get.json()["outbound"]["status"] == "ui_displayed"

            tk_res = await client.post(
                "/api/v1/services/wechat-cs/channel/customers/赵先生/takeover",
                headers=sb_hdr,
                json={"reason": "人工跟进"},
            )
            assert tk_res.status_code == 200
            assert tk_res.json()["customer"]["human_takeover"] is True

            rel_res = await client.post(
                "/api/v1/services/wechat-cs/channel/customers/赵先生/release",
                headers=sb_hdr,
                json={},
            )
            assert rel_res.status_code == 200
            assert rel_res.json()["customer"]["human_takeover"] is False

            mcp_preempt = await client.post(
                "/mcp/wechat-cs",
                headers={"Authorization": f"Bearer {old_mcp_token}"},
                json={"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"clientInfo": {"name": "OtherAgent"}}},
            )
            assert mcp_preempt.status_code == 409
            assert mcp_preempt.json()["error"]["data"]["error_code"] == "AGENT_SLOT_OCCUPIED"

            rev = await client.post("/api/v1/services/wechat-cs/superbots/revoke", headers=hdr, json={"subscription_id": sub_id})
            assert rev.status_code == 200
            assert rev.json()["revoked_count"] >= 1

            st_after_rev = await client.get(f"/api/v1/services/wechat-cs/superbots/status?subscription_id={sub_id}", headers=hdr)
            assert st_after_rev.status_code == 200
            assert st_after_rev.json()["authorized"] is False
            assert st_after_rev.json()["pending_claim"] is False
            assert st_after_rev.json()["eligible"] is True

            st_revoked = await client.get("/api/v1/services/wechat-cs/channel/status", headers=sb_hdr)
            assert st_revoked.status_code == 401

            mcp_after_revoke = await client.post(
                "/mcp/wechat-cs",
                headers={"Authorization": f"Bearer {old_mcp_token}"},
                json={"jsonrpc": "2.0", "id": 2, "method": "initialize", "params": {"clientInfo": {"name": "OldMcpAgent"}}},
            )
            assert mcp_after_revoke.status_code == 200


@pytest.mark.asyncio
async def test_superbots_token_scope_isolation_and_privilege_blocks(tmp_path: Path, isolated_pg_url: str):
    app = _make_app_for_backend("postgres", tmp_path, isolated_pg_url)
    async with app.router.lifespan_context(app):
        await _reset_pg_tables(app)
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://127.0.0.1") as client:
            hdr_a, user_a, tenant_a, sub_a, _ = await _setup_eligible_sub(
                app,
                client,
                "user_scope_a",
                "phone-scope-a",
                wechat_id="wx_sb_scope_a",
                model_name="PhoneScopeA",
            )
            hdr_b, user_b, tenant_b, sub_b, _ = await _setup_eligible_sub(
                app,
                client,
                "user_scope_b",
                "phone-scope-b",
                wechat_id="wx_sb_scope_b",
                model_name="PhoneScopeB",
            )
            assert user_a != user_b
            assert tenant_a == tenant_b

            slot_conflict = await client.post(
                "/api/v1/services/wechat-cs/instances",
                headers=hdr_b,
                json={
                    "account_label": "抢占他人主微信槽位",
                    "wechat_account_name": "抢占槽位",
                    "wechat_id": "wx_slot_conflict",
                    "wechat_clone_slot": "primary",
                    "bound_device_id": "phone-scope-a",
                    "mode": "external_mcp",
                    "external_reply_only": True,
                },
            )
            assert slot_conflict.status_code == 409

            cross_dev_res = await client.post(
                "/api/v1/services/wechat-cs/instances",
                headers=hdr_b,
                json={
                    "account_label": "绑定他人设备分身",
                    "wechat_account_name": "跨归属测试",
                    "wechat_id": "wx_cross_dev",
                    "wechat_clone_slot": "clone",
                    "bound_device_id": "phone-scope-a",
                    "mode": "external_mcp",
                    "external_reply_only": True,
                },
            )
            assert cross_dev_res.status_code == 201
            sub_b_cross = cross_dev_res.json()["subscription"]

            d = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            c_b = (await client.get(f"/api/v1/services/wechat-cs/superbots/consent?user_code={d['user_code']}", headers=hdr_b)).json()
            c_b_by_id = {i["id"]: i for i in c_b["instances"]}
            assert c_b_by_id[sub_b["id"]]["eligible"] is True
            assert c_b_by_id[sub_b["id"]]["bound_device_model"] == "PhoneScopeB"
            assert c_b_by_id[sub_b_cross["id"]]["eligible"] is False
            assert any(b["code"] == "DEVICE_OWNERSHIP_MISMATCH" for b in c_b_by_id[sub_b_cross["id"]]["blockers"])

            cross_dev_ap = await client.post(
                "/api/v1/services/wechat-cs/superbots/consent/approve",
                headers=hdr_b,
                json={"user_code": d["user_code"], "subscription_id": sub_b_cross["id"]},
            )
            assert cross_dev_ap.status_code == 409

            cross_approve = await client.post(
                "/api/v1/services/wechat-cs/superbots/consent/approve",
                headers=hdr_b,
                json={"user_code": d["user_code"], "subscription_id": sub_a["id"]},
            )
            assert cross_approve.status_code == 403

            ok_ap = await client.post(
                "/api/v1/services/wechat-cs/superbots/consent/approve",
                headers=hdr_a,
                json={"user_code": d["user_code"], "subscription_id": sub_a["id"]},
            )
            assert ok_ap.status_code == 200

            other_user_lookup = (
                await client.get(f"/api/v1/services/wechat-cs/superbots/consent?user_code={d['user_code']}", headers=hdr_b)
            ).json()
            assert other_user_lookup["found"] is False
            assert other_user_lookup["status"] == "not_found"

            d_dup_pending = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            c_a_pending = (
                await client.get(
                    f"/api/v1/services/wechat-cs/superbots/consent?user_code={d_dup_pending['user_code']}",
                    headers=hdr_a,
                )
            ).json()
            inst_a_pending = next(i for i in c_a_pending["instances"] if i["id"] == sub_a["id"])
            assert inst_a_pending["eligible"] is False
            assert any(b["code"] == "PENDING_APPROVAL_EXISTS" for b in inst_a_pending["blockers"])
            ap_dup_pending = await client.post(
                "/api/v1/services/wechat-cs/superbots/consent/approve",
                headers=hdr_a,
                json={"user_code": d_dup_pending["user_code"], "subscription_id": sub_a["id"]},
            )
            assert ap_dup_pending.status_code == 409

            token = (await client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": d["device_code"]})).json()["channel_token"]
            sb_hdr = {"Authorization": f"Bearer {token}"}

            d_dup_active = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            c_a_active = (
                await client.get(
                    f"/api/v1/services/wechat-cs/superbots/consent?user_code={d_dup_active['user_code']}",
                    headers=hdr_a,
                )
            ).json()
            inst_a_active = next(i for i in c_a_active["instances"] if i["id"] == sub_a["id"])
            assert inst_a_active["eligible"] is False
            assert any(b["code"] == "OCCUPIED_BY_SUPERBOTS" for b in inst_a_active["blockers"])
            ap_dup_active = await client.post(
                "/api/v1/services/wechat-cs/superbots/consent/approve",
                headers=hdr_a,
                json={"user_code": d_dup_active["user_code"], "subscription_id": sub_a["id"]},
            )
            assert ap_dup_active.status_code == 409

            d_b = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            assert (
                await client.post(
                    "/api/v1/services/wechat-cs/superbots/consent/approve",
                    headers=hdr_b,
                    json={"user_code": d_b["user_code"], "subscription_id": sub_b["id"]},
                )
            ).status_code == 200
            token_b = (
                await client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": d_b["device_code"]})
            ).json()["channel_token"]
            assert (
                await client.get(
                    f"/api/v1/services/wechat-cs/channel/status?subscription_id={sub_a['id']}",
                    headers={"Authorization": f"Bearer {token_b}"},
                )
            ).status_code == 403
            assert (
                await client.get(
                    f"/api/v1/services/wechat-cs/superbots/status?subscription_id={sub_a['id']}",
                    headers=hdr_b,
                )
            ).status_code == 403
            assert (
                await client.post(
                    "/api/v1/services/wechat-cs/superbots/revoke",
                    headers=hdr_b,
                    json={"subscription_id": sub_a["id"]},
                )
            ).status_code == 403

            assert (await client.post("/mcp/wechat-cs", headers=sb_hdr, json={"jsonrpc": "2.0", "id": 1, "method": "tools/list"})).status_code == 403
            assert (await client.delete("/mcp/wechat-cs", headers=sb_hdr)).status_code == 403
            assert (await client.get("/api/v1/auth/me", headers=sb_hdr)).status_code == 401
            assert (await client.get("/api/v1/services/wechat-cs", headers=sb_hdr)).status_code == 401
            assert (await client.put("/api/v1/services/wechat-cs/config", headers=sb_hdr, json={"mode": "hybrid"})).status_code == 401
            assert (await client.post("/api/v1/services/wechat-cs/simulate", headers=sb_hdr, json={"customer_name": "a", "message": "hi"})).status_code == 401
            assert (await client.post("/api/v1/services/wechat-cs/mcp-token/rotate", headers=sb_hdr)).status_code == 401
            assert (await client.post("/api/v1/services/wechat-cs/run-now", headers=sb_hdr, json={})).status_code == 401
            assert (await client.post("/api/v1/services/wechat-cs/superbots/revoke", headers=sb_hdr, json={"subscription_id": sub_a["id"]})).status_code == 401
            assert (await client.post("/mcp", headers={"X-API-Key": token}, json={"jsonrpc": "2.0", "id": 1, "method": "tools/list"})).status_code == 401
            assert (await client.get("/api/v1/tenants/me", headers={"X-API-Key": token})).status_code == 401
            assert (await client.post("/api/v1/tenants", headers={"X-Admin-Key": token}, json={"code": "x", "name": "x"})).status_code == 401

            ingest_res = await client.post(
                "/api/v1/services/wechat-cs/channel/events/ingest",
                headers=sb_hdr,
                json={"customer_name": "恶意注入", "content_text": "伪造消息"},
            )
            assert ingest_res.status_code == 403

            wrong_sub = await client.get(
                f"/api/v1/services/wechat-cs/channel/status?subscription_id={sub_b['id']}",
                headers=sb_hdr,
            )
            assert wrong_sub.status_code == 403


@pytest.mark.asyncio
async def test_superbots_eligibility_blockers_deny_cancel_and_invalidation(tmp_path: Path, isolated_pg_url: str):
    app = _make_app_for_backend("postgres", tmp_path, isolated_pg_url)
    async with app.router.lifespan_context(app):
        await _reset_pg_tables(app)
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://127.0.0.1") as client:
            login = await client.post("/api/v1/auth/dev-login", json={"username": "elig_user", "role": "user"})
            assert login.status_code == 200
            login_body = login.json()
            hdr = {"Authorization": f"Bearer {login_body['access_token']}"}
            elig_user_id = login_body["user"]["id"]
            elig_tenant_id = login_body["user"]["tenant_id"]
            assert elig_tenant_id

            await _register_test_device(
                app,
                "phone-occ-1",
                owner_user_id=elig_user_id,
                tenant_id=elig_tenant_id,
                model_name="TestPhone-Occ1",
            )
            await _register_test_device(
                app,
                "phone-occ-2",
                owner_user_id=elig_user_id,
                tenant_id=elig_tenant_id,
                model_name="TestPhone-Occ2",
            )

            incomplete_inst = (
                await client.post(
                    "/api/v1/services/wechat-cs/instances",
                    headers=hdr,
                    json={
                        "account_label": "资料不全实例",
                        "mode": "hybrid",
                        "external_reply_only": False,
                    },
                )
            ).json()["subscription"]

            d1 = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            c1 = (await client.get(f"/api/v1/services/wechat-cs/superbots/consent?user_code={d1['user_code']}", headers=hdr)).json()
            inst_info = next(i for i in c1["instances"] if i["id"] == incomplete_inst["id"])
            assert inst_info["eligible"] is False
            blocker_codes = {b["code"] for b in inst_info["blockers"]}
            assert {"MISSING_WECHAT_ID", "MISSING_BOUND_DEVICE", "NOT_EXTERNAL_ONLY"}.issubset(blocker_codes)
            joined_missing = "；".join(inst_info["missing_fields"])
            assert "微信号" in joined_missing
            assert "手机设备" in joined_missing
            assert "外部" in joined_missing

            ap_fail = await client.post(
                "/api/v1/services/wechat-cs/superbots/consent/approve",
                headers=hdr,
                json={"user_code": d1["user_code"], "subscription_id": incomplete_inst["id"]},
            )
            assert ap_fail.status_code == 409
            assert "手机设备" in ap_fail.json()["detail"]

            deny_res = await client.post(
                "/api/v1/services/wechat-cs/superbots/consent/deny",
                headers=hdr,
                json={"user_code": d1["user_code"]},
            )
            assert deny_res.status_code == 200
            assert (await client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": d1["device_code"]})).json() == {"status": "denied"}

            d_cancel = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            assert (await client.post("/api/v1/services/wechat-cs/superbots/cancel", json={"device_code": d_cancel["device_code"]})).status_code == 200
            assert (await client.post("/api/v1/services/wechat-cs/superbots/cancel", json={"device_code": d_cancel["device_code"]})).status_code == 200
            assert (await client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": d_cancel["device_code"]})).json() == {"status": "expired"}

            occ_inst = (
                await client.post(
                    "/api/v1/services/wechat-cs/instances",
                    headers=hdr,
                    json={
                        "account_label": "已占用实例",
                        "wechat_account_name": "已接MCP",
                        "wechat_id": "wx_occ",
                        "bound_device_id": "phone-occ-1",
                        "mode": "external_mcp",
                        "external_reply_only": True,
                    },
                )
            ).json()
            occ_sub_id = occ_inst["subscription"]["id"]
            occ_mcp_tok = occ_inst["new_mcp_token"]
            init_mcp = await client.post(
                "/mcp/wechat-cs",
                headers={"Authorization": f"Bearer {occ_mcp_tok}"},
                json={"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"clientInfo": {"name": "ExistingAgent"}}},
            )
            assert init_mcp.status_code == 200

            d_occ = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            ap_occ = await client.post(
                "/api/v1/services/wechat-cs/superbots/consent/approve",
                headers=hdr,
                json={"user_code": d_occ["user_code"], "subscription_id": occ_sub_id},
            )
            assert ap_occ.status_code == 409
            assert "ExistingAgent" in ap_occ.json()["detail"]

            await client.post(f"/api/v1/services/wechat-cs/agent/disconnect?subscription_id={occ_sub_id}", headers=hdr)
            assert (
                await client.post(
                    "/api/v1/services/wechat-cs/superbots/consent/approve",
                    headers=hdr,
                    json={"user_code": d_occ["user_code"], "subscription_id": occ_sub_id},
                )
            ).status_code == 200

            d_second = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            ap_second = await client.post(
                "/api/v1/services/wechat-cs/superbots/consent/approve",
                headers=hdr,
                json={"user_code": d_second["user_code"], "subscription_id": occ_sub_id},
            )
            assert ap_second.status_code == 409

            tok = (await client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": d_occ["device_code"]})).json()["channel_token"]
            sb_hdr = {"Authorization": f"Bearer {tok}"}
            assert (await client.get("/api/v1/services/wechat-cs/channel/status", headers=sb_hdr)).status_code == 200

            await client.put(
                "/api/v1/services/wechat-cs/config",
                headers=hdr,
                json={"subscription_id": occ_sub_id, "bound_device_id": "phone-occ-2"},
            )
            assert (await client.get("/api/v1/services/wechat-cs/channel/status", headers=sb_hdr)).status_code == 401

            d_rebind = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            assert (
                await client.post(
                    "/api/v1/services/wechat-cs/superbots/consent/approve",
                    headers=hdr,
                    json={"user_code": d_rebind["user_code"], "subscription_id": occ_sub_id},
                )
            ).status_code == 200
            tok2 = (await client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": d_rebind["device_code"]})).json()["channel_token"]
            assert (await client.get("/api/v1/services/wechat-cs/channel/status", headers={"Authorization": f"Bearer {tok2}"})).status_code == 200

            await client.post(
                "/api/v1/services/wechat-cs/bind-account",
                headers=hdr,
                json={
                    "subscription_id": occ_sub_id,
                    "wechat_account_name": "更换后微信",
                    "wechat_id": "wx_changed",
                    "wechat_clone_slot": "clone",
                },
            )
            assert (await client.get("/api/v1/services/wechat-cs/channel/status", headers={"Authorization": f"Bearer {tok2}"})).status_code == 401

            d_exp_sub = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            assert (
                await client.post(
                    "/api/v1/services/wechat-cs/superbots/consent/approve",
                    headers=hdr,
                    json={"user_code": d_exp_sub["user_code"], "subscription_id": occ_sub_id},
                )
            ).status_code == 200
            tok3 = (await client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": d_exp_sub["device_code"]})).json()["channel_token"]
            async with app.state.db.session_factory() as session:
                await session.execute(
                    update(ServiceSubscription)
                    .where(ServiceSubscription.id == occ_sub_id)
                    .values(expires_at=utcnow() - timedelta(minutes=5))
                )
                await session.commit()
            assert (await client.get("/api/v1/services/wechat-cs/channel/status", headers={"Authorization": f"Bearer {tok3}"})).status_code == 403


@pytest.mark.asyncio
async def test_superbots_expiry_cleanup_precheck_ratelimit_and_sso_redirect(tmp_path: Path, isolated_pg_url: str):
    app = _make_app_for_backend("postgres", tmp_path, isolated_pg_url)
    async with app.router.lifespan_context(app):
        await _reset_pg_tables(app)
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://127.0.0.1") as client:
            hdr, _, _, sub, _ = await _setup_eligible_sub(app, client, "clean_user", "phone-clean-1")
            sub_id = sub["id"]

            d_exp = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            async with app.state.db.session_factory() as session:
                await session.execute(
                    update(WeChatCsDeviceAuthorization)
                    .where(WeChatCsDeviceAuthorization.user_code == d_exp["user_code"])
                    .values(expires_at=utcnow() - timedelta(seconds=10))
                )
                await session.commit()
            assert (await client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": d_exp["device_code"]})).json() == {"status": "expired"}

            d_stale_approve = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            assert (
                await client.post(
                    "/api/v1/services/wechat-cs/superbots/consent/approve",
                    headers=hdr,
                    json={"user_code": d_stale_approve["user_code"], "subscription_id": sub_id},
                )
            ).status_code == 200
            await client.put(
                "/api/v1/services/wechat-cs/config",
                headers=hdr,
                json={"subscription_id": sub_id, "external_reply_only": False},
            )
            poll_stale = await client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": d_stale_approve["device_code"]})
            assert poll_stale.json() == {"status": "expired"}

            async with app.state.db.session_factory() as session:
                await session.execute(
                    update(WeChatCsDeviceAuthorization)
                    .where(WeChatCsDeviceAuthorization.user_code == d_exp["user_code"])
                    .values(expires_at=utcnow() - timedelta(hours=30))
                )
                await cleanup_stale_superbots_records(session)
                await session.commit()
                gone = (
                    await session.execute(
                        select(WeChatCsDeviceAuthorization).where(WeChatCsDeviceAuthorization.user_code == d_exp["user_code"])
                    )
                ).scalar_one_or_none()
                assert gone is None

            for _ in range(18):
                r_ok = await client.post("/api/v1/services/wechat-cs/superbots/device", json={})
                assert r_ok.status_code == 200
            r_limited = await client.post("/api/v1/services/wechat-cs/superbots/device", json={})
            assert r_limited.status_code == 429
            assert "Retry-After" in r_limited.headers

            from app.api.v1 import auth_unihub
            from app.services.unihub_client import UniHubClient

            class _FakeUniHub(UniHubClient):
                @property
                def is_web_sso_configured(self) -> bool:
                    return True

                def build_web_login_url(self, *, state: str, intent: str = "login", ref: str = "") -> str:
                    return f"https://unihub.example/login?state={state}"

                async def exchange_web_code(self, *, code: str) -> dict:
                    return {"userId": "uh-sso-1", "registrationEmail": "sso@example.com"}

            app.state.unihub = _FakeUniHub()
            login_url_res = await client.get(
                "/api/v1/auth/unihub/login-url",
                params={"return_to": "/console?section=wechat_cs&superbots_code=ABCDEFGH"},
            )
            assert login_url_res.status_code == 200
            state = login_url_res.json()["state"]
            cb_res = await client.get(
                f"/api/v1/auth/unihub/callback?code=fake_code&state={state}",
                follow_redirects=False,
            )
            assert cb_res.status_code == 302
            loc = cb_res.headers["location"]
            assert "section=wechat_cs" in loc
            assert "superbots_code=ABCDEFGH" in loc
            assert "token=" in loc
            assert auth_unihub is not None
