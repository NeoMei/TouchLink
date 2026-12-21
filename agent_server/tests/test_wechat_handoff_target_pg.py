from __future__ import annotations

import asyncio
from datetime import datetime, timedelta, timezone
import json
import os
import shutil
import socket
import subprocess
import tempfile
from pathlib import Path
from typing import Any

import httpx
import pytest
import uvicorn
import websockets
from sqlalchemy import select, update

from app.config import settings
from app.core.security import hash_secret
from app.db.models import (
    Device,
    ServiceSubscription,
    WeChatCsCustomer,
    WeChatCsRelaySession,
    utcnow,
)
from app.main import create_app


def _resolve_pg_bin_pair() -> tuple[str, str]:
    raw_dir = os.environ.get("TOUCHLINK_TEST_PG_BIN_DIR", "").strip()
    if raw_dir:
        base = Path(raw_dir)
        initdb_bin = base / "initdb"
        pg_ctl_bin = base / "pg_ctl"
        if initdb_bin.exists() and pg_ctl_bin.exists():
            return str(initdb_bin), str(pg_ctl_bin)
    return shutil.which("initdb") or "", shutil.which("pg_ctl") or ""


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def _real_caps() -> list[str]:
    return [
        "intent",
        "a11y",
        "wechat_clone_isolation",
        "wechat_in_app_account_check",
        "wechat_stable_contact_id",
        "wechat_contact_profile_verify",
        "wechat_a11y_chat_backfill",
    ]


class _HandoffSimPhone:
    def __init__(self, ws_url: str, device_id: str, token: str, *, logged_in_wechat_id: str = "wxid_cs_handoff") -> None:
        self.ws_url = ws_url
        self.device_id = device_id
        self.token = token
        self.logged_in_wechat_id = logged_in_wechat_id
        self.ws = None
        self._task: asyncio.Task[None] | None = None
        self._pending_acks: dict[str, asyncio.Future[dict[str, Any]]] = {}
        self.stage = "home"
        self.active_chat_title = ""
        self.active_verified_stable_id = ""
        self.contacts: dict[str, tuple[str, str]] = {}
        self._pending_search_query = ""
        self.chat_inputs: dict[tuple[str, str], str] = {}

    async def connect(self) -> dict[str, Any]:
        self.ws = await websockets.connect(
            f"{self.ws_url}?device_id={self.device_id}",
            additional_headers={"Authorization": f"Bearer {self.token}"},
        )
        self._task = asyncio.create_task(self._recv_loop())
        return await self._call(
            "device.register",
            {
                "device_id": self.device_id,
                "device_type": "phone",
                "model": "SimPhone",
                "android_api": 36,
                "capabilities": _real_caps(),
                "supported_methods": ["action.exec", "observe.snapshot"],
            },
        )

    async def close(self) -> None:
        if self._task is not None:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
                pass
        if self.ws is not None:
            await self.ws.close()

    async def _call(self, method: str, params: dict[str, Any], req_id: str | None = None) -> dict[str, Any]:
        rid = req_id or f"req_{len(self._pending_acks) + 1}_{method}"
        fut: asyncio.Future[dict[str, Any]] = asyncio.get_running_loop().create_future()
        self._pending_acks[rid] = fut
        assert self.ws is not None
        await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "method": method, "params": params}))
        return await asyncio.wait_for(fut, timeout=15.0)

    async def push_event(self, event_type: str, payload: dict[str, Any], req_id: str) -> dict[str, Any]:
        return await self._call("event.push", {"type": event_type, "payload": payload}, req_id=req_id)

    def _obs(self, nodes: list[dict[str, Any]]) -> dict[str, Any]:
        return {
            "pkg": "com.tencent.mm",
            "activity": ".ui.LauncherUI",
            "screen_w": 1080,
            "screen_h": 2400,
            "node_count": len(nodes),
            "active_clone_slot": "primary",
            "logged_in_wechat_id": self.logged_in_wechat_id,
            "stable_contact_id_verified": bool(self.active_verified_stable_id),
            "verified_stable_contact_id": self.active_verified_stable_id,
            "nodes": nodes,
        }

    async def _handle_rpc(self, frame: dict[str, Any]) -> None:
        assert self.ws is not None
        rid = frame.get("id")
        method = frame.get("method")
        if method == "action.exec":
            act = (frame.get("params") or {}).get("action") or {}
            atype = act.get("type")
            if atype == "open_app":
                self.stage = "home"
                await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True}}))
            elif atype == "set_text":
                txt = str(act.get("text") or "")
                if self.stage == "search":
                    self.stage = "search_results"
                    self._pending_search_query = txt
                elif self.stage == "chat":
                    chat_key = (self.active_chat_title, self.active_verified_stable_id)
                    prev = "" if act.get("clear_first") else self.chat_inputs.get(chat_key, "")
                    self.chat_inputs[chat_key] = f"{prev}{txt}"
                await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True}}))
            elif atype == "tap":
                x, y = int(act.get("x") or 0), int(act.get("y") or 0)
                if self.stage == "home" and x >= 700 and y <= 200:
                    self.stage = "search"
                    await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True}}))
                elif self.stage == "search_results":
                    q = self._pending_search_query
                    if q in self.contacts:
                        self.active_chat_title, self.active_verified_stable_id = self.contacts[q]
                    self.stage = "chat"
                    await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True}}))
                elif self.stage == "chat" and x >= 750 and y >= 850:
                    chat_key = (self.active_chat_title, self.active_verified_stable_id)
                    sent_text = self.chat_inputs.pop(chat_key, "")
                    obs_nodes = [
                        {"cls": "android.widget.TextView", "text": "返回", "desc": "返回", "bounds": [20, 40, 120, 110]},
                        {"cls": "android.widget.TextView", "text": self.active_chat_title, "bounds": [300, 40, 700, 110]},
                    ]
                    if sent_text:
                        obs_nodes.append({"cls": "android.widget.TextView", "text": sent_text, "bounds": [400, 600, 950, 700]})
                    obs_nodes.extend(
                        [
                            {"cls": "android.widget.EditText", "text": "", "hint": "输入消息", "bounds": [120, 880, 760, 960]},
                            {"cls": "android.widget.Button", "text": "发送", "bounds": [800, 880, 960, 960]},
                        ]
                    )
                    await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True, "observation": self._obs(obs_nodes)}}))
                else:
                    await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True}}))
        elif method == "observe.snapshot":
            if self.stage == "home":
                nodes = [
                    {"cls": "android.widget.TextView", "text": "搜索", "desc": "搜索", "bounds": [860, 40, 960, 110]},
                    {"cls": "android.widget.TextView", "text": "微信", "bounds": [50, 920, 200, 980]},
                    {"cls": "android.widget.TextView", "text": "通讯录", "bounds": [300, 920, 450, 980]},
                ]
            elif self.stage == "search":
                nodes = [{"cls": "android.widget.EditText", "hint": "搜索", "text": "", "bounds": [120, 60, 850, 130]}]
            elif self.stage == "search_results":
                q = self._pending_search_query
                if q in self.contacts:
                    cname, wxid = self.contacts[q]
                    nodes = [
                        {"cls": "android.widget.TextView", "text": "联系人", "bounds": [60, 180, 300, 230]},
                        {"cls": "android.widget.TextView", "text": cname, "bounds": [140, 250, 760, 300]},
                        {"cls": "android.widget.TextView", "text": f"微信号：{wxid}", "bounds": [140, 305, 760, 345]},
                    ]
                else:
                    nodes = [{"cls": "android.widget.TextView", "text": "联系人", "bounds": [60, 180, 300, 230]}]
            else:
                cur_input = self.chat_inputs.get((self.active_chat_title, self.active_verified_stable_id), "")
                nodes = [
                    {"cls": "android.widget.TextView", "text": "返回", "desc": "返回", "bounds": [20, 40, 120, 110]},
                    {"cls": "android.widget.TextView", "text": self.active_chat_title, "bounds": [300, 40, 700, 110]},
                    {"cls": "android.widget.EditText", "text": cur_input, "hint": "输入消息", "bounds": [120, 880, 760, 960]},
                    {"cls": "android.widget.Button", "text": "发送", "bounds": [800, 880, 960, 960]},
                ]
            await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True, "observation": self._obs(nodes)}}))

    async def _recv_loop(self) -> None:
        assert self.ws is not None
        rpc_tasks: set[asyncio.Task[None]] = set()
        try:
            async for raw in self.ws:
                frame = json.loads(raw)
                rid = frame.get("id")
                method = frame.get("method")
                if not method and rid and rid in self._pending_acks:
                    fut = self._pending_acks.pop(rid)
                    if not fut.done():
                        fut.set_result(frame)
                    continue
                if method in ("action.exec", "observe.snapshot"):
                    t = asyncio.create_task(self._handle_rpc(frame))
                    rpc_tasks.add(t)
                    t.add_done_callback(rpc_tasks.discard)
        finally:
            for t in list(rpc_tasks):
                t.cancel()


@pytest.fixture
async def pg_handoff_env():
    pytest.importorskip("asyncpg")
    initdb_bin, pg_ctl_bin = _resolve_pg_bin_pair()
    if not initdb_bin or not pg_ctl_bin:
        pytest.skip("PostgreSQL binaries not configured")

    tmpdir = Path(tempfile.mkdtemp(prefix="tl-pg-handoff-"))
    pgdata = tmpdir / "pgdata"
    pwfile = tmpdir / "pw.txt"
    pwfile.write_text("tl_test_pw\n", encoding="utf-8")
    pg_port = _free_port()

    subprocess.run(
        [initdb_bin, "-D", str(pgdata), "-U", "touchlink", f"--pwfile={pwfile}", "-A", "scram-sha-256", "-E", "UTF8"],
        check=True,
        capture_output=True,
    )
    subprocess.run(
        [pg_ctl_bin, "-D", str(pgdata), "-o", f"-p {pg_port} -k {tmpdir}", "-l", str(tmpdir / "pg.log"), "start"],
        check=True,
        capture_output=True,
    )

    orig_db_url = settings.database_url
    orig_boot = settings.bootstrap_demo_data
    orig_llm = settings.llm_api_key
    db_url = f"postgresql+asyncpg://touchlink:tl_test_pw@127.0.0.1:{pg_port}/postgres"
    app = create_app(
        database_url=db_url,
        redis_url="",
        bootstrap_demo=True,
        start_background_loops=False,
    )
    port = _free_port()
    config = uvicorn.Config(app, host="127.0.0.1", port=port, log_level="warning")
    server = uvicorn.Server(config)
    srv_task = asyncio.create_task(server.serve())

    try:
        for _ in range(100):
            if server.started:
                break
            await asyncio.sleep(0.05)
        assert server.started

        base_url = f"http://127.0.0.1:{port}"
        ws_url = f"ws://127.0.0.1:{port}/ws/v1/device"
        async with httpx.AsyncClient(base_url=base_url, timeout=15.0) as client:
            login = await client.post("/api/v1/auth/dev-login", json={"username": "handoff_pg_ops", "role": "admin"})
            hdr = {"Authorization": f"Bearer {login.json()['access_token']}"}
            user_id = login.json()["user"]["id"]
            tenant_id = login.json()["user"]["tenant_id"]
            ws0 = (await client.get("/api/v1/services/wechat-cs", headers=hdr)).json()
            sub_id = ws0["subscription"]["id"]
            tok_old = "devtok_handoff_old_01"
            tok_new = "devtok_handoff_new_02"
            async with app.state.db.session_factory() as session:
                session.add_all(
                    [
                        Device(
                            id="dev-ho-old-01",
                            owner_user_id=user_id,
                            tenant_id=tenant_id,
                            device_type="phone",
                            token_hash=hash_secret(tok_old),
                            model_name="OldPhone",
                            status="idle",
                            capabilities=_real_caps(),
                        ),
                        Device(
                            id="dev-ho-new-02",
                            owner_user_id=user_id,
                            tenant_id=tenant_id,
                            device_type="phone",
                            token_hash=hash_secret(tok_new),
                            model_name="NewPhone",
                            status="idle",
                            capabilities=_real_caps(),
                        ),
                    ]
                )
                sub_row = await session.get(ServiceSubscription, sub_id)
                assert sub_row is not None
                sub_row.status = "active"
                sub_row.expires_at = utcnow() + timedelta(days=30)
                sub_row.mode = "hybrid"
                sub_row.external_reply_only = True
                sub_row.bound_device_id = "dev-ho-old-01"
                sub_row.wechat_account_name = "转交客服主号"
                sub_row.wechat_id = "wxid_cs_handoff"
                sub_row.wechat_clone_slot = "primary"
                await session.commit()

            rot = await client.post(
                f"/api/v1/services/wechat-cs/mcp-token/rotate?subscription_id={sub_id}",
                headers=hdr,
            )
            mcp_hdr = {"Authorization": f"Bearer {rot.json()['mcp_token']}"}
            yield {
                "app": app,
                "db": app.state.db,
                "client": client,
                "hdr": hdr,
                "mcp_hdr": mcp_hdr,
                "sub_id": sub_id,
                "user_id": user_id,
                "ws_url": ws_url,
                "tok_old": tok_old,
                "tok_new": tok_new,
            }
    finally:
        server.should_exit = True
        await srv_task
        settings.database_url = orig_db_url
        settings.bootstrap_demo_data = orig_boot
        settings.llm_api_key = orig_llm
        subprocess.run([pg_ctl_bin, "-D", str(pgdata), "-m", "immediate", "stop"], check=False, capture_output=True)
        shutil.rmtree(tmpdir, ignore_errors=True)


async def _bind_operator_and_verify_login(
    c: httpx.AsyncClient,
    hdr: dict[str, str],
    mcp_hdr: dict[str, str],
    sub_id: str,
    phone: _HandoffSimPhone,
    *,
    operator_wxid: str,
    operator_name: str = "王经理",
    dedupe_suffix: str,
) -> tuple[int, int]:
    phone.contacts[operator_wxid] = (operator_name, operator_wxid)
    login_ev = (
        await phone.push_event(
            "WECHAT_ACCOUNT_VERIFIED",
            {
                "wechat_id": "wxid_cs_handoff",
                "wechat_account_name": "转交客服主号",
                "clone_slot": "primary",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "source_proof": "a11y_self_profile",
            },
            req_id=f"login_{dedupe_suffix}",
        )
    )["result"]
    assert login_ev["ok"] is True

    pair = (
        await c.post(
            "/api/v1/services/wechat-cs/operator-relay/pairings",
            headers=mcp_hdr,
            json={"subscription_id": sub_id, "expected_operator_display_name": operator_name},
        )
    ).json()
    p_id = pair["pairing"]["id"]
    p_code = pair["pairing_code"]

    op_ctv = (
        await phone.push_event(
            "WECHAT_CONTACT_VERIFIED",
            {
                "role": "operator",
                "clone_slot": "primary",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_handoff",
                "stable_contact_id": operator_wxid,
                "stable_contact_id_verified": True,
                "contact_display_name": operator_name,
                "pairing_code": p_code,
                "source_proof": "a11y_contact_profile",
                "capture_consent_mode": "a11y_visible",
                "dedupe_key": f"ctv_op_{dedupe_suffix}",
            },
            req_id=f"ctv_op_{dedupe_suffix}",
        )
    )["result"]
    assert op_ctv["ok"] is True

    tn = await c.post(
        "/api/v1/services/wechat-cs/operator-relay/notices",
        headers=mcp_hdr,
        json={
            "subscription_id": sub_id,
            "kind": "binding_test_notice",
            "text": f"配对通知_{dedupe_suffix}",
            "client_request_id": f"tn_{dedupe_suffix}",
        },
    )
    assert tn.status_code == 200
    assert tn.json()["delivery_status"] == "ui_displayed"
    conf = await c.post(
        f"/api/v1/services/wechat-cs/operator-relay/pairings/{p_id}/confirm",
        headers=mcp_hdr,
        json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
    )
    assert conf.status_code == 200
    cfg_body = conf.json()
    return int(cfg_body["binding_version"]), int(cfg_body["relay_binding_version"])


async def _verify_customer(
    phone: _HandoffSimPhone,
    *,
    name: str,
    stable_id: str,
    dedupe: str,
) -> dict[str, Any]:
    res = (
        await phone.push_event(
            "WECHAT_CONTACT_VERIFIED",
            {
                "role": "customer",
                "clone_slot": "primary",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_handoff",
                "stable_contact_id": stable_id,
                "stable_contact_id_verified": True,
                "contact_display_name": name,
                "source_proof": "a11y_contact_profile",
                "capture_consent_mode": "a11y_visible",
                "dedupe_key": dedupe,
            },
            req_id=dedupe,
        )
    )["result"]
    assert res["ok"] is True
    return res


@pytest.mark.asyncio
async def test_handoff_issue_same_name_rebind_idempotency_and_legacy_compat_pg(pg_handoff_env):
    c: httpx.AsyncClient = pg_handoff_env["client"]
    hdr = pg_handoff_env["hdr"]
    mcp_hdr = pg_handoff_env["mcp_hdr"]
    sub_id = pg_handoff_env["sub_id"]
    db = pg_handoff_env["db"]

    await c.put(
        "/api/v1/services/wechat-cs/operator-relay/config",
        headers=hdr,
        json={"subscription_id": sub_id, "enabled": True, "allow_simulated_identity": False},
    )

    phone1 = _HandoffSimPhone(pg_handoff_env["ws_url"], "dev-ho-old-01", pg_handoff_env["tok_old"])
    await phone1.connect()
    try:
        bv1, rbv1 = await _bind_operator_and_verify_login(
            c,
            hdr,
            mcp_hdr,
            sub_id,
            phone1,
            operator_wxid="wxid_mgr_v1",
            dedupe_suffix="v1",
        )
        await _verify_customer(phone1, name="张伟", stable_id="wxid_zw_alpha", dedupe="ctv_zw_a_v1")
        await _verify_customer(phone1, name="张伟", stable_id="wxid_zw_beta", dedupe="ctv_zw_b_v1")

        # Insert an unverified customer record (and a legacy unique-name customer)
        async with db.session_factory() as session:
            session.add(
                WeChatCsCustomer(
                    subscription_id=sub_id,
                    user_id=pg_handoff_env["user_id"],
                    customer_name="未核实客户甲",
                    customer_key="wxid:wxid_unverified_a",
                    stable_contact_id="wxid_unverified_a",
                    stable_contact_verified=False,
                    stable_contact_binding_version=0,
                    is_group=False,
                )
            )
            await session.commit()

        # 1. Conflicting stable_contact_id vs customer_ref -> 409, no mutation
        r_mismatch = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_zw_alpha",
                "stable_contact_id": "wxid_zw_beta",
                "pause_customer": True,
                "expected_binding_version": bv1,
                "expected_device_id": "dev-ho-old-01",
                "expected_relay_binding_version": rbv1,
            },
        )
        assert r_mismatch.status_code == 409
        assert "CUSTOMER_REF_MISMATCH" in r_mismatch.text

        # 2. Invalid non-stable customer_ref -> 409
        r_bad_ref = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=hdr,
            json={"subscription_id": sub_id, "customer_ref": "name:张伟"},
        )
        assert r_bad_ref.status_code == 409
        assert "INVALID_CUSTOMER_REF" in r_bad_ref.text

        # 3. Unverified stable_contact_id / unknown stable ref must NOT fall back to nickname or create phantom
        r_unverified_existing = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "customer_name": "未核实客户甲",
                "customer_ref": "stable:wxid_unverified_a",
                "pause_customer": True,
            },
        )
        assert r_unverified_existing.status_code == 409
        assert "CUSTOMER_IDENTITY_UNVERIFIED" in r_unverified_existing.text

        r_unverified_missing = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "customer_name": "张伟",
                "customer_ref": "stable:wxid_unknown_999",
                "pause_customer": True,
            },
        )
        assert r_unverified_missing.status_code == 409
        assert "CUSTOMER_IDENTITY_UNVERIFIED" in r_unverified_missing.text

        # 4. Same-name lookup without stable ref -> 409 AMBIGUOUS_CUSTOMER
        r_amb = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=hdr,
            json={"subscription_id": sub_id, "customer_name": "张伟", "pause_customer": True},
        )
        assert r_amb.status_code == 409
        assert "AMBIGUOUS_CUSTOMER" in r_amb.text

        # 5. Verified stable ref + mismatched customer_name -> 409
        r_wrong_name = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "customer_name": "冒名李四",
                "customer_ref": "stable:wxid_zw_alpha",
                "pause_customer": True,
            },
        )
        assert r_wrong_name.status_code == 409
        assert "CUSTOMER_TARGET_MISMATCH" in r_wrong_name.text

        # 6. Issue precisely for verified 张伟 #1 (wxid_zw_alpha) with matching stable_contact_id + customer_ref + expected_*
        r_alpha = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "customer_name": "张伟",
                "customer_ref": "stable:wxid_zw_alpha",
                "stable_contact_id": "wxid_zw_alpha",
                "client_request_id": "req_alpha_1",
                "pause_customer": True,
                "expected_binding_version": bv1,
                "expected_device_id": "dev-ho-old-01",
                "expected_relay_binding_version": rbv1,
            },
        )
        assert r_alpha.status_code == 201, r_alpha.text
        h_alpha = r_alpha.json()["handle"]
        assert h_alpha["customer_name"] == "张伟"
        assert h_alpha["bound_device_id"] == "dev-ho-old-01"
        assert h_alpha["stable_contact_id"] == "wxid_zw_alpha"
        assert h_alpha["stable_contact_verified"] is True
        assert h_alpha["stable_contact_binding_version"] == bv1
        assert h_alpha["customer_ref"] == "stable:wxid_zw_alpha"
        assert h_alpha["binding_version"] == bv1
        assert h_alpha["relay_binding_version"] == rbv1

        # Verify 张伟 #2 (wxid_zw_beta) and 未核实客户甲 were NOT mutated
        async with db.session_factory() as session:
            beta_row = (
                await session.execute(
                    select(WeChatCsCustomer).where(
                        WeChatCsCustomer.subscription_id == sub_id,
                        WeChatCsCustomer.stable_contact_id == "wxid_zw_beta",
                    )
                )
            ).scalar_one()
            unv_row = (
                await session.execute(
                    select(WeChatCsCustomer).where(
                        WeChatCsCustomer.subscription_id == sub_id,
                        WeChatCsCustomer.stable_contact_id == "wxid_unverified_a",
                    )
                )
            ).scalar_one()
            assert beta_row.human_takeover is False
            assert unv_row.human_takeover is False

        # 7. Idempotent retry with same client_request_id and same customer -> returns same handle
        r_alpha_idem = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_zw_alpha",
                "client_request_id": "req_alpha_1",
                "expected_binding_version": bv1,
                "expected_device_id": "dev-ho-old-01",
                "expected_relay_binding_version": rbv1,
            },
        )
        assert r_alpha_idem.status_code == 201
        assert r_alpha_idem.json()["handle"]["id"] == h_alpha["id"]
        assert r_alpha_idem.json()["handle"]["handle_code"] == h_alpha["handle_code"]

        # 8. Reusing client_request_id for another customer (same-name wxid_zw_beta or new name) -> 409
        r_reuse_beta = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_zw_beta",
                "client_request_id": "req_alpha_1",
                "pause_customer": True,
            },
        )
        assert r_reuse_beta.status_code == 409
        assert "IDEMPOTENCY_CONFLICT" in r_reuse_beta.text

        r_reuse_other = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "customer_name": "不存在的新客户",
                "client_request_id": "req_alpha_1",
            },
        )
        assert r_reuse_other.status_code == 409
        assert "IDEMPOTENCY_CONFLICT" in r_reuse_other.text

        # Ensure "不存在的新客户" was NOT created in DB
        async with db.session_factory() as session:
            ghost = (
                await session.execute(
                    select(WeChatCsCustomer).where(
                        WeChatCsCustomer.subscription_id == sub_id,
                        WeChatCsCustomer.customer_name == "不存在的新客户",
                    )
                )
            ).scalar_one_or_none()
            assert ghost is None

        # 9. Released or expired handle cannot be returned as valid idempotent hit
        r_beta = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_zw_beta",
                "client_request_id": "req_beta_release",
                "pause_customer": True,
            },
        )
        assert r_beta.status_code == 201
        h_beta = r_beta.json()["handle"]

        async with db.session_factory() as session:
            await session.execute(
                update(WeChatCsRelaySession)
                .where(WeChatCsRelaySession.id == h_beta["id"])
                .values(status="released", closed_at=utcnow())
            )
            await session.commit()

        r_beta_after_release = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_zw_beta",
                "client_request_id": "req_beta_release",
            },
        )
        assert r_beta_after_release.status_code == 409
        assert "STALE_IDEMPOTENCY_HANDLE" in r_beta_after_release.text

        # Expired handle (even if status is still pending_takeover in DB) -> 409
        r_exp = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_zw_beta",
                "client_request_id": "req_beta_expired",
            },
        )
        assert r_exp.status_code == 201
        h_exp = r_exp.json()["handle"]
        async with db.session_factory() as session:
            await session.execute(
                update(WeChatCsRelaySession)
                .where(WeChatCsRelaySession.id == h_exp["id"])
                .values(expires_at=datetime.now(timezone.utc) - timedelta(seconds=10))
            )
            await session.commit()

        r_exp_retry = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_zw_beta",
                "client_request_id": "req_beta_expired",
            },
        )
        assert r_exp_retry.status_code == 409
        assert "STALE_IDEMPOTENCY_HANDLE" in r_exp_retry.text

        # 10. Legacy client (omits expected_*) works for unique nickname and never echoes unverified fields
        r_legacy = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=hdr,
            json={"subscription_id": sub_id, "customer_name": "旧版单名客户"},
        )
        assert r_legacy.status_code == 201
        h_legacy = r_legacy.json()["handle"]
        assert h_legacy["customer_name"] == "旧版单名客户"
        assert h_legacy["bound_device_id"] == "dev-ho-old-01"
        assert h_legacy["stable_contact_verified"] is False
        assert h_legacy["stable_contact_id"] == ""
        assert h_legacy["customer_ref"] == ""
    finally:
        await phone1.close()

    # 11. Rebind device (binding_version bumps v1 -> v2, relay_binding_version bumps)
    await c.put(
        "/api/v1/services/wechat-cs/config",
        headers=hdr,
        json={
            "subscription_id": sub_id,
            "bound_device_id": "dev-ho-new-02",
            "wechat_account_name": "转交客服主号",
            "wechat_id": "wxid_cs_handoff",
            "wechat_clone_slot": "primary",
        },
    )

    phone2 = _HandoffSimPhone(pg_handoff_env["ws_url"], "dev-ho-new-02", pg_handoff_env["tok_new"])
    await phone2.connect()
    try:
        bv2, rbv2 = await _bind_operator_and_verify_login(
            c,
            hdr,
            mcp_hdr,
            sub_id,
            phone2,
            operator_wxid="wxid_mgr_v2",
            dedupe_suffix="v2",
        )
        assert bv2 > bv1
        assert rbv2 > rbv1

        # Stale expected_binding_version / expected_device_id / expected_relay_binding_version -> 409, no mutation
        r_stale_bv = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "customer_name": "旧版单名客户",
                "expected_binding_version": bv1,
                "pause_customer": True,
            },
        )
        assert r_stale_bv.status_code == 409
        assert "BINDING_VERSION_MISMATCH" in r_stale_bv.text

        r_stale_dev = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "customer_name": "旧版单名客户",
                "expected_binding_version": bv2,
                "expected_device_id": "dev-ho-old-01",
                "pause_customer": True,
            },
        )
        assert r_stale_dev.status_code == 409
        assert "DEVICE_MISMATCH" in r_stale_dev.text

        r_stale_rbv = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "customer_name": "旧版单名客户",
                "expected_binding_version": bv2,
                "expected_device_id": "dev-ho-new-02",
                "expected_relay_binding_version": rbv1,
                "pause_customer": True,
            },
        )
        assert r_stale_rbv.status_code == 409
        assert "RELAY_BINDING_MISMATCH" in r_stale_rbv.text

        async with db.session_factory() as session:
            leg_cust = (
                await session.execute(
                    select(WeChatCsCustomer).where(
                        WeChatCsCustomer.subscription_id == sub_id,
                        WeChatCsCustomer.customer_name == "旧版单名客户",
                    )
                )
            ).scalar_one()
            assert leg_cust.human_takeover is False

        # Old client_request_id from v1 cannot hit invalidated v1 handle on v2
        r_stale_idem = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_zw_alpha",
                "client_request_id": "req_alpha_1",
            },
        )
        assert r_stale_idem.status_code == 409
        assert "STALE_IDEMPOTENCY_HANDLE" in r_stale_idem.text

        # Customer verified only at v1 cannot be issued by stable: on v2 until re-verified at v2
        r_old_cust_ver = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_zw_alpha",
                "expected_binding_version": bv2,
                "expected_device_id": "dev-ho-new-02",
                "expected_relay_binding_version": rbv2,
            },
        )
        assert r_old_cust_ver.status_code == 409
        assert "CUSTOMER_BINDING_VERSION_MISMATCH" in r_old_cust_ver.text

        # Re-verify wxid_zw_alpha on dev-ho-new-02 at v2 -> issuing succeeds with new bound_device_id
        await _verify_customer(phone2, name="张伟", stable_id="wxid_zw_alpha", dedupe="ctv_zw_a_v2")
        r_v2_ok = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_zw_alpha",
                "client_request_id": "req_alpha_v2",
                "pause_customer": True,
                "expected_binding_version": bv2,
                "expected_device_id": "dev-ho-new-02",
                "expected_relay_binding_version": rbv2,
            },
        )
        assert r_v2_ok.status_code == 201, r_v2_ok.text
        h_v2 = r_v2_ok.json()["handle"]
        assert h_v2["bound_device_id"] == "dev-ho-new-02"
        assert h_v2["stable_contact_id"] == "wxid_zw_alpha"
        assert h_v2["stable_contact_verified"] is True
        assert h_v2["stable_contact_binding_version"] == bv2
        assert h_v2["customer_ref"] == "stable:wxid_zw_alpha"
        assert h_v2["binding_version"] == bv2
        assert h_v2["relay_binding_version"] == rbv2
    finally:
        await phone2.close()
