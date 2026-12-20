from __future__ import annotations

import asyncio
import os
import shutil
import socket
import subprocess
import sys
import tempfile
from pathlib import Path
from typing import Any

for _raw_path in os.environ.get("TOUCHLINK_TEST_EXTRA_PYTHONPATH", "").split(os.pathsep):
    _candidate = Path(_raw_path.strip()) if _raw_path.strip() else None
    if _candidate is not None and _candidate.exists() and str(_candidate) not in sys.path:
        sys.path.insert(0, str(_candidate))

import httpx
import pytest
import uvicorn
from sqlalchemy import select

from app.config import settings
from app.db.models import Device, WeChatCsCustomer, WeChatCsInboundEvent
from app.main import create_app
from app.services.wechat_cs_channel import record_device_notification_event


def _resolve_pg_bin_pair() -> tuple[str, str]:
    raw_dir = os.environ.get("TOUCHLINK_TEST_PG_BIN_DIR", "").strip()
    if raw_dir:
        base = Path(raw_dir)
        initdb_bin = base / "initdb"
        pg_ctl_bin = base / "pg_ctl"
        if initdb_bin.exists() and pg_ctl_bin.exists():
            return str(initdb_bin), str(pg_ctl_bin)
    initdb_path = shutil.which("initdb") or ""
    pg_ctl_path = shutil.which("pg_ctl") or ""
    return initdb_path, pg_ctl_path


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def _make_obs(
    pkg: str,
    nodes: list[dict[str, Any]],
    *,
    active_clone_slot: str = "primary",
    logged_in_wechat_id: str = "wxid_cs_a",
    logged_in_wechat_account_name: str = "北区售后",
) -> dict[str, Any]:
    return {
        "pkg": pkg,
        "activity": ".ui.LauncherUI",
        "screen_w": 1080,
        "screen_h": 2400,
        "node_count": len(nodes),
        "active_clone_slot": active_clone_slot,
        "logged_in_wechat_id": logged_in_wechat_id,
        "logged_in_wechat_account_name": logged_in_wechat_account_name,
        "nodes": nodes,
    }


def _node(text: str = "", desc: str = "", cls: str = "android.widget.TextView", bounds: list[int] | None = None, hint: str = "") -> dict[str, Any]:
    return {"cls": cls, "res": "", "text": text, "desc": desc, "hint": hint, "bounds": bounds or [100, 100, 400, 180], "flags": []}


class _DualWeChatSimulatedPhone:
    """Simulated Android phone hosting primary CS A (with clone B on the same phone as an ordinary contact)."""

    def __init__(
        self,
        hub,
        device_id: str,
        *,
        capabilities: list[str] | None = None,
        active_clone_slot: str = "primary",
        logged_in_wechat_id: str = "wxid_cs_a",
        logged_in_wechat_account_name: str = "北区售后",
        chat_title: str = "王经理",
    ) -> None:
        self.hub = hub
        self.device_id = device_id
        self.capabilities = capabilities or []
        self.active_clone_slot = active_clone_slot
        self.logged_in_wechat_id = logged_in_wechat_id
        self.logged_in_wechat_account_name = logged_in_wechat_account_name
        self.chat_title = chat_title
        self.tap_count = 0
        self.typed_texts: list[str] = []
        self.stage = "home"
        self.last_typed = ""
        self.chat_inputs: dict[str, str] = {}
        self.session = None

    async def attach(self):
        self.session = await self.hub.attach(self.device_id, self)
        self.hub.mark_registered(
            self.device_id,
            protocol_version="1.1",
            supported_methods=["action.exec", "observe.snapshot"],
            capabilities=self.capabilities,
        )
        return self.session

    async def detach(self):
        if self.session is not None:
            await self.hub.detach(self.device_id, self.session)

    async def send_json(self, payload: dict[str, Any]) -> None:
        req_id = payload.get("id")
        method = payload.get("method", "")
        params = payload.get("params") or {}
        if method == "action.exec":
            act = params.get("action") or {}
            atype = act.get("type")
            if atype == "open_app":
                self.stage = "home"
                self.hub.resolve_response(self.device_id, {"jsonrpc": "2.0", "id": req_id, "result": {"ok": True}})
                return
            if atype == "set_text":
                txt = str(act.get("text") or "")
                self.last_typed = txt
                if self.stage == "chat":
                    self.typed_texts.append(txt)
                    prev = "" if act.get("clear_first") else self.chat_inputs.get(self.chat_title, "")
                    self.chat_inputs[self.chat_title] = f"{prev}{txt}"
                elif self.stage == "search":
                    self.stage = "search_results"
                self.hub.resolve_response(self.device_id, {"jsonrpc": "2.0", "id": req_id, "result": {"ok": True}})
                return
            if atype == "tap":
                x, y = int(act.get("x") or 0), int(act.get("y") or 0)
                if self.stage == "home" and x >= 700 and y <= 200:
                    self.stage = "search"
                elif self.stage == "search_results":
                    self.stage = "chat"
                elif self.stage == "chat" and x >= 750 and y >= 850:
                    self.tap_count += 1
                    sent_txt = self.chat_inputs.pop(self.chat_title, "") or self.last_typed
                    obs = _make_obs(
                        "com.tencent.mm",
                        [
                            _node(text="返回", desc="返回", bounds=[20, 40, 120, 110]),
                            _node(text=self.chat_title, bounds=[300, 40, 700, 110]),
                            _node(text=sent_txt, bounds=[400, 600, 950, 700]),
                            _node(text="", hint="输入消息", cls="android.widget.EditText", bounds=[120, 880, 760, 960]),
                            _node(text="发送", cls="android.widget.Button", bounds=[800, 880, 960, 960]),
                        ],
                        active_clone_slot=self.active_clone_slot,
                        logged_in_wechat_id=self.logged_in_wechat_id,
                        logged_in_wechat_account_name=self.logged_in_wechat_account_name,
                    )
                    self.hub.resolve_response(self.device_id, {"jsonrpc": "2.0", "id": req_id, "result": {"ok": True, "observation": obs}})
                    return
                self.hub.resolve_response(self.device_id, {"jsonrpc": "2.0", "id": req_id, "result": {"ok": True}})
                return

        if method == "observe.snapshot":
            if self.stage == "home":
                nodes = [_node(text="微信", bounds=[60, 40, 260, 110]), _node(desc="搜索", bounds=[860, 40, 960, 110])]
            elif self.stage == "search":
                nodes = [_node(hint="搜索", cls="android.widget.EditText", bounds=[120, 60, 850, 130])]
            elif self.stage == "search_results":
                nodes = [_node(text="联系人", bounds=[60, 180, 300, 230]), _node(text=self.chat_title, bounds=[140, 260, 760, 330])]
            else:
                cur_input = self.chat_inputs.get(self.chat_title, "")
                nodes = [
                    _node(text="返回", desc="返回", bounds=[20, 40, 120, 110]),
                    _node(text=self.chat_title, bounds=[300, 40, 700, 110]),
                    _node(text=cur_input, hint="输入消息", cls="android.widget.EditText", bounds=[120, 880, 760, 960]),
                    _node(text="发送", cls="android.widget.Button", bounds=[800, 880, 960, 960]),
                ]
            obs = _make_obs(
                "com.tencent.mm",
                nodes,
                active_clone_slot=self.active_clone_slot,
                logged_in_wechat_id=self.logged_in_wechat_id,
                logged_in_wechat_account_name=self.logged_in_wechat_account_name,
            )
            self.hub.resolve_response(self.device_id, {"jsonrpc": "2.0", "id": req_id, "result": {"ok": True, "observation": obs}})
            return


@pytest.fixture
async def pg_relay_env():
    pytest.importorskip("asyncpg")
    initdb_bin, pg_ctl_bin = _resolve_pg_bin_pair()
    if not initdb_bin or not pg_ctl_bin:
        pytest.skip("PostgreSQL binaries not configured (set TOUCHLINK_TEST_PG_BIN_DIR or add initdb/pg_ctl to PATH)")
    tmpdir = Path(tempfile.mkdtemp(prefix="tl-pg-test-"))
    pgdata = tmpdir / "pgdata"
    pwfile = tmpdir / "pw.txt"
    pwfile.write_text("tl_test_pw\n", encoding="utf-8")
    pg_port = _free_port()

    subprocess.run(
        [
            initdb_bin,
            "-D",
            str(pgdata),
            "-U",
            "touchlink",
            f"--pwfile={pwfile}",
            "-A",
            "scram-sha-256",
            "-E",
            "UTF8",
        ],
        check=True,
        capture_output=True,
    )
    subprocess.run(
        [
            pg_ctl_bin,
            "-D",
            str(pgdata),
            "-o",
            f"-p {pg_port} -k {tmpdir}",
            "-l",
            str(tmpdir / "pg.log"),
            "start",
        ],
        check=True,
        capture_output=True,
    )

    orig_db_url = settings.database_url
    orig_boot = settings.bootstrap_demo_data
    orig_llm = settings.llm_api_key
    settings.database_url = f"postgresql+asyncpg://touchlink:tl_test_pw@127.0.0.1:{pg_port}/postgres"
    settings.bootstrap_demo_data = True
    settings.llm_api_key = ""

    app = create_app()
    port = _free_port()
    config = uvicorn.Config(app, host="127.0.0.1", port=port, log_level="warning")
    server = uvicorn.Server(config)
    srv_task = asyncio.create_task(server.serve())
    while not server.started:
        await asyncio.sleep(0.05)

    try:
        async with httpx.AsyncClient(base_url=f"http://127.0.0.1:{port}", timeout=15.0) as client:
            login = await client.post("/api/v1/auth/dev-login", json={"username": "boss_pg", "role": "user"})
            assert login.status_code == 200
            token = login.json()["access_token"]
            hdr = {"Authorization": f"Bearer {token}"}
            user_id = login.json()["user"]["id"]
            tenant_id = login.json()["user"]["tenant_id"]

            async with app.state.db.session_factory() as session:
                session.add(
                    Device(
                        id="dev-dual-01",
                        tenant_id=tenant_id,
                        pool_name="standard",
                        owner_user_id=user_id,
                        token_hash="h_dev_dual",
                        device_type="phone",
                        status="idle",
                        capabilities=[],
                    )
                )
                await session.commit()

            sub_r = await client.get("/api/v1/services/wechat-cs", headers=hdr)
            sub_id = sub_r.json()["subscription"]["id"]
            mcp_token = sub_r.json().get("new_mcp_token") or (
                await client.post("/api/v1/services/wechat-cs/mcp-token/rotate", headers=hdr, json={"subscription_id": sub_id})
            ).json()["new_mcp_token"]

            await client.put(
                "/api/v1/services/wechat-cs/config",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "bound_device_id": "dev-dual-01",
                    "wechat_account_name": "北区售后",
                    "wechat_id": "wxid_cs_a",
                    "wechat_clone_slot": "primary",
                    "external_reply_only": True,
                    "mode": "external_mcp",
                },
            )
            await client.put(
                "/api/v1/services/wechat-cs/operator-relay/config",
                headers=hdr,
                json={"subscription_id": sub_id, "enabled": True, "allow_simulated_identity": True},
            )

            yield {
                "app": app,
                "db": app.state.db,
                "ws_hub": app.state.ws_hub,
                "client": client,
                "hdr": hdr,
                "mcp_hdr": {"Authorization": f"Bearer {mcp_token}"},
                "sub_id": sub_id,
            }
    finally:
        server.should_exit = True
        await srv_task
        settings.database_url = orig_db_url
        settings.bootstrap_demo_data = orig_boot
        settings.llm_api_key = orig_llm
        subprocess.run([pg_ctl_bin, "-D", str(pgdata), "stop", "-m", "immediate"], capture_output=True)
        shutil.rmtree(tmpdir, ignore_errors=True)


@pytest.mark.asyncio
async def test_dual_wechat_clone_isolation_in_app_switch_and_pairing_gates_pg(pg_relay_env):
    c: httpx.AsyncClient = pg_relay_env["client"]
    hdr = pg_relay_env["hdr"]
    mcp_hdr = pg_relay_env["mcp_hdr"]
    sub_id = pg_relay_env["sub_id"]
    db = pg_relay_env["db"]
    hub = pg_relay_env["ws_hub"]

    # 1. Attach phone WITHOUT stable contact / clone isolation capabilities -> pairing MUST block and explain gap!
    weak_phone = _DualWeChatSimulatedPhone(hub, "dev-dual-01", capabilities=["dual_wechat_present"])
    await weak_phone.attach()
    try:
        pair_res = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/pairings",
            headers=mcp_hdr,
            json={"subscription_id": sub_id, "expected_operator_display_name": "王经理"},
        )
        assert pair_res.status_code == 201
        code = pair_res.json()["pairing_code"]
        assert pair_res.json()["device_verification_capability"]["ready_for_operator_binding_verification"] is False

        # Send pairing command while device lacks capability + self-reported verified_device -> MUST BLOCK and NEVER create customer row!
        weak_attempt = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/inbound",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "text": f"绑定 {code}",
                "sender_display_name": "王经理",
                "sender_wechat_id": "",
                "device_id": "dev-dual-01",
                "clone_slot": "primary",
                "source_msg_id": "pair_weak_1",
                "identity_confidence": "verified_device",
            },
        )
        assert weak_attempt.json()["ok"] is False
        assert weak_attempt.json()["error_code"] == "DEVICE_CAPABILITY_MISSING"
        assert weak_attempt.json()["pairing"]["status"] == "blocked_unverified"

        async with db.session_factory() as session:
            custs = (await session.execute(select(WeChatCsCustomer).where(WeChatCsCustomer.subscription_id == sub_id))).scalars().all()
            assert custs == []

        # Clone-side WeChat notification (manager B's system clone on same phone!) MUST NEVER enter A's queue!
        await record_device_notification_event(
            db,
            device_id="dev-dual-01",
            pkg="com.tencent.mm",
            title="分身好友",
            text="不能进入客服A",
            ts_ms=1766220001000,
            payload={"clone_slot": "clone", "android_user_id": 999, "is_clone": True},
            ws_hub=hub,
        )
        async with db.session_factory() as session:
            evs = (
                await session.execute(
                    select(WeChatCsInboundEvent).where(
                        WeChatCsInboundEvent.subscription_id == sub_id,
                        WeChatCsInboundEvent.event_type == "notification_hint",
                    )
                )
            ).scalars().all()
            assert evs == []
    finally:
        await weak_phone.detach()

    # 2. Attach capable isolated simulated phone -> full pairing + test notice + confirm -> bound!
    phone = _DualWeChatSimulatedPhone(
        hub,
        "dev-dual-01",
        capabilities=["dual_wechat_present", "wechat_clone_isolation", "wechat_in_app_account_check", "wechat_stable_contact_id", "simulated_test_device"],
    )
    async with db.session_factory() as session:
        d = await session.get(Device, "dev-dual-01")
        d.capabilities = phone.capabilities
        await session.commit()
    await phone.attach()
    try:
        p2 = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/pairings",
            headers=mcp_hdr,
            json={"subscription_id": sub_id, "expected_operator_display_name": "王经理"},
        )
        code2 = p2.json()["pairing_code"]
        pairing_id = p2.json()["pairing"]["id"]

        # Pairing from clone slot MUST fail
        clone_pair = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/inbound",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "text": f"绑定 {code2}",
                "sender_display_name": "王经理",
                "sender_wechat_id": "wxid_mgr_b",
                "device_id": "dev-dual-01",
                "clone_slot": "clone",
                "stable_contact_id": "wxid_mgr_b",
                "source_msg_id": "pair_clone_1",
                "identity_confidence": "simulated",
            },
        )
        assert clone_pair.json()["ok"] is False
        assert clone_pair.json()["error_code"] == "ACCOUNT_SLOT_MISMATCH"

        # Valid primary-slot pairing with stable_contact_id -> device_verified (still NOT bound until test notice + confirm!)
        ok_pair = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/inbound",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "text": f"绑定 {code2}",
                "sender_display_name": "王经理",
                "sender_wechat_id": "wxid_mgr_b",
                "device_id": "dev-dual-01",
                "clone_slot": "primary",
                "stable_contact_id": "wxid_mgr_b",
                "source_msg_id": "pair_ok_1",
                "identity_confidence": "simulated",
            },
        )
        assert ok_pair.json()["ok"] is True
        assert ok_pair.json()["pairing"]["status"] == "device_verified"

        # Confirm BEFORE test notice MUST fail
        premature = await c.post(
            f"/api/v1/services/wechat-cs/operator-relay/pairings/{pairing_id}/confirm",
            headers=mcp_hdr,
            json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
        )
        assert premature.status_code == 409

        # Restricted notice endpoint MUST reject custom recipient field!
        bad_notice = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/notices",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "kind": "binding_test_notice",
                "text": "测试",
                "client_request_id": "req_bad_1",
                "operator_wechat_id": "attacker_wxid",
            },
        )
        assert bad_notice.status_code == 422

        # Send customer-data-free test notice (idempotent across retries -> tap_count == 1)
        tn1 = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/notices",
            headers=mcp_hdr,
            json={"subscription_id": sub_id, "kind": "binding_test_notice", "text": "SuperBots 配对确认测试消息，无客户数据。", "client_request_id": "req_tn_1"},
        )
        assert tn1.status_code == 200
        assert tn1.json()["delivery_status"] == "ui_displayed"
        tn2 = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/notices",
            headers=mcp_hdr,
            json={"subscription_id": sub_id, "kind": "binding_test_notice", "text": "SuperBots 配对确认测试消息，无客户数据。", "client_request_id": "req_tn_1"},
        )
        assert tn2.json()["idempotent_replay"] is True
        assert phone.tap_count == 1

        # Confirm pairing -> now bound!
        conf = await c.post(
            f"/api/v1/services/wechat-cs/operator-relay/pairings/{pairing_id}/confirm",
            headers=mcp_hdr,
            json={"subscription_id": sub_id, "admin_confirmed_receipt": True, "allow_simulated_identity": True},
        )
        assert conf.status_code == 200
        assert conf.json()["operator_relay"]["binding_state"] == "bound"

        # 3. Verify in-app account switch blocks send!
        phone.chat_title = "客户C"
        phone.logged_in_wechat_id = "wxid_switched_other"
        in_app_blk = await c.post(
            "/api/v1/services/wechat-cs/channel/messages/send",
            headers=mcp_hdr,
            json={"client_request_id": "inapp_switch_1", "customer_name": "客户C", "reply_text": "应被应用内换号阻断"},
        )
        assert in_app_blk.json()["ok"] is False
        assert in_app_blk.json()["error_code"] == "IN_APP_ACCOUNT_SWITCHED"
        assert phone.tap_count == 1
    finally:
        await phone.detach()
