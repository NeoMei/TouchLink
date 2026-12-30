from __future__ import annotations

import asyncio
from datetime import timedelta
import json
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
import itertools
import pytest
import uvicorn
import websockets
from sqlalchemy import select

from app.config import settings
from app.core.security import hash_secret
from app.db.models import (
    Device,
    ServiceSubscription,
    WeChatCsCustomer,
    WeChatCsOperatorCommand,
    WeChatCsOperatorMessage,
    WeChatCsOperatorPairing,
    WeChatCsOutboundMessage,
    WeChatCsRelaySession,
    utcnow,
)
from app.main import create_app
from app.services.wechat_cs_channel import execute_idempotent_outbound_send
from app.services.wechat_operator_relay import (
    find_active_relay_handle_for_customer,
    issue_relay_handle,
    send_operator_receipt,
)
from app.services.wechat_ui_locator import device_exec_lock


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
        "wechat_local_ocr_backfill",
    ]


class _GuardSimPhone:
    def __init__(self, ws_url: str, device_id: str, token: str, capabilities: list[str]) -> None:
        self.ws_url = ws_url
        self.device_id = device_id
        self.token = token
        self.capabilities = capabilities
        self.ws = None
        self._task: asyncio.Task[None] | None = None
        self._pending_acks: dict[str, asyncio.Future[dict[str, Any]]] = {}
        self.received_rpcs: list[dict[str, Any]] = []
        self.open_app_count = 0
        self.stage = "home"
        self.logged_in_wechat_id = "wxid_cs_guard"
        self.active_clone_slot = "primary"
        self.active_chat_title = ""
        self.active_verified_stable_id = ""
        self.contacts: dict[str, tuple[str, str]] = {}
        self.last_typed = ""
        self.chat_inputs: dict[tuple[str, str], str] = {}
        self.sent_records: list[tuple[str, str, str]] = []
        self.on_set_text_hook = None
        self.on_open_app_hook = None
        self.on_tap_send_hook = None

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
                "model": "OnePlus PJD110",
                "android_api": 36,
                "capabilities": self.capabilities,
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
        await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "method": method, "params": params}))
        return await asyncio.wait_for(fut, timeout=15.0)

    async def push_event(self, event_type: str, payload: dict[str, Any], req_id: str, *, method: str = "event.push") -> dict[str, Any]:
        return await self._call(method, {"type": event_type, "payload": payload}, req_id=req_id)

    def _obs(self, nodes: list[dict[str, Any]]) -> dict[str, Any]:
        return {
            "pkg": "com.tencent.mm",
            "activity": ".ui.LauncherUI",
            "screen_w": 1080,
            "screen_h": 2400,
            "node_count": len(nodes),
            "active_clone_slot": self.active_clone_slot,
            "logged_in_wechat_id": self.logged_in_wechat_id,
            "stable_contact_id_verified": bool(self.active_verified_stable_id),
            "verified_stable_contact_id": self.active_verified_stable_id,
            "nodes": nodes,
        }

    async def _handle_rpc(self, frame: dict[str, Any]) -> None:
        self.received_rpcs.append(frame)
        rid = frame.get("id")
        method = frame.get("method")
        if method == "action.exec":
            act = (frame.get("params") or {}).get("action") or {}
            atype = act.get("type")
            if atype == "open_app":
                self.open_app_count += 1
                if self.on_open_app_hook is not None:
                    res = self.on_open_app_hook(frame)
                    if asyncio.iscoroutine(res):
                        await res
                self.stage = "home"
                await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True}}))
            elif atype == "set_text":
                txt = str(act.get("text") or "")
                self.last_typed = txt
                if self.stage == "search":
                    self.stage = "search_results"
                    self._pending_search_query = txt
                elif self.stage == "chat":
                    chat_key = (self.active_chat_title, self.active_verified_stable_id)
                    prev = "" if act.get("clear_first") else self.chat_inputs.get(chat_key, "")
                    self.chat_inputs[chat_key] = f"{prev}{txt}"
                    if self.on_set_text_hook is not None:
                        res = self.on_set_text_hook(frame, self)
                        if asyncio.iscoroutine(res):
                            await res
                await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True}}))
            elif atype == "tap":
                x, y = int(act.get("x") or 0), int(act.get("y") or 0)
                if self.stage == "home" and x >= 700 and y <= 200:
                    self.stage = "search"
                    await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True}}))
                elif self.stage == "search_results":
                    q = getattr(self, "_pending_search_query", "")
                    if q in self.contacts:
                        self.active_chat_title, self.active_verified_stable_id = self.contacts[q]
                    self.stage = "chat"
                    await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True}}))
                elif self.stage == "chat" and x >= 750 and y >= 850:
                    if self.on_tap_send_hook is not None:
                        res = self.on_tap_send_hook(frame, self)
                        if asyncio.iscoroutine(res):
                            await res
                    chat_key = (self.active_chat_title, self.active_verified_stable_id)
                    sent_text = self.chat_inputs.pop(chat_key, "") or self.last_typed
                    self.sent_records.append((self.active_chat_title, self.active_verified_stable_id, sent_text))
                    obs = self._obs(
                        [
                            {"cls": "android.widget.TextView", "text": "返回", "desc": "返回", "bounds": [20, 40, 120, 110]},
                            {"cls": "android.widget.TextView", "text": self.active_chat_title, "bounds": [300, 40, 700, 110]},
                            {"cls": "android.widget.TextView", "text": sent_text, "bounds": [400, 600, 950, 700]},
                            {"cls": "android.widget.EditText", "text": "", "hint": "输入消息", "bounds": [120, 880, 760, 960]},
                            {"cls": "android.widget.Button", "text": "发送", "bounds": [800, 880, 960, 960]},
                        ]
                    )
                    await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True, "observation": obs}}))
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
                q = getattr(self, "_pending_search_query", "")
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


_TEST_DEV_SEQ = itertools.count(1)


@pytest.fixture
async def pg_guard_env():
    pytest.importorskip("asyncpg")
    initdb_bin, pg_ctl_bin = _resolve_pg_bin_pair()
    if not initdb_bin or not pg_ctl_bin:
        pytest.skip("PostgreSQL binaries not configured")

    tmpdir = Path(tempfile.mkdtemp(prefix="tl-pg-guard-"))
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
    orig_env = settings.app_env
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
            login = await client.post("/api/v1/auth/dev-login", json={"username": "guard_pg_owner", "role": "admin"})
            login_body = login.json()
            hdr = {"Authorization": f"Bearer {login_body['access_token']}"}
            ws0 = (await client.get("/api/v1/services/wechat-cs", headers=hdr)).json()
            sub_id = ws0["subscription"]["id"]
            user_id = login_body["user"]["id"]
            dev_id = f"dev-pg-guard-{next(_TEST_DEV_SEQ):02d}"
            real_tok = f"devtok_pg_guard_{dev_id}"
            async with app.state.db.session_factory() as session:
                session.add(
                    Device(
                        id=dev_id,
                        pool_name="standard",
                        device_type="phone",
                        owner_user_id=user_id,
                        token_hash=hash_secret(real_tok),
                        capabilities=_real_caps(),
                        status="offline",
                    )
                )
                await session.commit()
            await client.put(
                "/api/v1/services/wechat-cs/config",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "mode": "external_mcp",
                    "external_reply_only": True,
                    "auto_reply_enabled": False,
                    "bound_device_id": dev_id,
                    "wechat_account_name": "PG守卫客服主号",
                    "wechat_id": "wxid_cs_guard",
                    "wechat_clone_slot": "primary",
                },
            )
            mcp_tok = (
                await client.post(f"/api/v1/services/wechat-cs/mcp-token/rotate?subscription_id={sub_id}", headers=hdr)
            ).json()["mcp_token"]

            dev_res = await client.post("/api/v1/services/wechat-cs/superbots/device", json={})
            assert dev_res.status_code == 200
            device_code = dev_res.json()["device_code"]
            user_code = dev_res.json()["user_code"]
            approve = await client.post(
                "/api/v1/services/wechat-cs/superbots/consent/approve",
                headers=hdr,
                json={"user_code": user_code, "subscription_id": sub_id},
            )
            assert approve.status_code == 200
            poll = await client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": device_code})
            assert poll.status_code == 200
            sb_tok = poll.json()["channel_token"]
            assert sb_tok.startswith("tl_sb_")

            yield {
                "app": app,
                "db": app.state.db,
                "ws_hub": app.state.ws_hub,
                "client": client,
                "hdr": hdr,
                "mcp_hdr": {"Authorization": f"Bearer {mcp_tok}"},
                "sb_hdr": {"Authorization": f"Bearer {sb_tok}"},
                "sub_id": sub_id,
                "user_id": user_id,
                "dev_id": dev_id,
                "ws_url": ws_url,
                "real_tok": real_tok,
            }
    finally:
        settings.app_env = orig_env
        server.should_exit = True
        await srv_task
        settings.database_url = orig_db_url
        settings.bootstrap_demo_data = orig_boot
        settings.llm_api_key = orig_llm
        subprocess.run([pg_ctl_bin, "-D", str(pgdata), "stop", "-m", "immediate"], capture_output=True)
        shutil.rmtree(tmpdir, ignore_errors=True)


async def _bind_verified_manager_and_customer(
    env: dict[str, Any],
    phone: _GuardSimPhone,
) -> tuple[int, str, str]:
    c: httpx.AsyncClient = env["client"]
    hdr = env["hdr"]
    sub_id = env["sub_id"]
    await c.put(
        "/api/v1/services/wechat-cs/operator-relay/config",
        headers=hdr,
        json={"subscription_id": sub_id, "enabled": True, "allow_simulated_identity": False},
    )
    pair = (
        await c.post(
            "/api/v1/services/wechat-cs/operator-relay/pairings",
            headers=hdr,
            json={"subscription_id": sub_id, "expected_operator_display_name": "王经理"},
        )
    ).json()
    p_code = pair["pairing_code"]
    p_id = pair["pairing"]["id"]
    mgr_ctv = (
        await phone.push_event(
            "WECHAT_CONTACT_VERIFIED",
            {
                "role": "manager",
                "clone_slot": "primary",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_guard",
                "stable_contact_id": "wxid_wang_mgr",
                "stable_contact_id_verified": True,
                "contact_display_name": "王经理",
                "pairing_code": p_code,
                "source_proof": "a11y_contact_profile",
                "capture_consent_mode": "a11y_visible",
                "dedupe_key": f"ctv_mgr_{p_id}",
            },
            req_id=f"ctv_mgr_{p_id}",
        )
    )["result"]
    assert mgr_ctv["ok"] is True

    tn = (
        await c.post(
            "/api/v1/services/wechat-cs/operator-relay/notices",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "kind": "binding_test_notice",
                "text": "配对测试提醒",
                "client_request_id": f"tn_{p_id}",
            },
        )
    ).json()
    assert tn["ok"] is True

    conf = (
        await c.post(
            f"/api/v1/services/wechat-cs/operator-relay/pairings/{p_id}/confirm",
            headers=hdr,
            json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
        )
    ).json()
    assert conf["ok"] is True
    cur_bv = int(conf["binding_version"])

    mgr_live_ctv = (
        await phone.push_event(
            "WECHAT_CONTACT_VERIFIED",
            {
                "role": "manager",
                "clone_slot": "primary",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_guard",
                "stable_contact_id": "wxid_wang_mgr",
                "stable_contact_id_verified": True,
                "contact_display_name": "王经理",
                "source_proof": "a11y_contact_profile",
                "capture_consent_mode": "a11y_visible",
                "dedupe_key": f"ctv_mgr_live_{p_id}",
            },
            req_id=f"ctv_mgr_live_{p_id}",
        )
    )["result"]
    assert mgr_live_ctv["ok"] is True

    cust_ctv = (
        await phone.push_event(
            "WECHAT_CONTACT_VERIFIED",
            {
                "role": "customer",
                "clone_slot": "primary",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_guard",
                "stable_contact_id": "wxid_cust_lin",
                "stable_contact_id_verified": True,
                "contact_display_name": "林女士",
                "source_proof": "a11y_contact_profile",
                "capture_consent_mode": "a11y_visible",
                "dedupe_key": f"ctv_cust_{p_id}",
            },
            req_id=f"ctv_cust_{p_id}",
        )
    )["result"]
    assert cust_ctv["ok"] is True
    return cur_bv, mgr_live_ctv["contact_verification_id"], cust_ctv["contact_verification_id"]


@pytest.mark.asyncio
async def test_channel_auth_explicit_receipt_and_prod_device_ownership_pg(pg_guard_env):
    c: httpx.AsyncClient = pg_guard_env["client"]
    hdr = pg_guard_env["hdr"]
    mcp_hdr = pg_guard_env["mcp_hdr"]
    sb_hdr = pg_guard_env["sb_hdr"]
    sub_id = pg_guard_env["sub_id"]
    user_id = pg_guard_env["user_id"]
    dev_id = pg_guard_env["dev_id"]
    db = pg_guard_env["db"]

    for auth_hdr in (sb_hdr, mcp_hdr, hdr):
        get_cfg = await c.get(f"/api/v1/services/wechat-cs/operator-relay/config?subscription_id={sub_id}", headers=auth_hdr)
        assert get_cfg.status_code == 200

    for bad_hdr in (sb_hdr, mcp_hdr):
        put_cfg = await c.put(
            "/api/v1/services/wechat-cs/operator-relay/config",
            headers=bad_hdr,
            json={"subscription_id": sub_id, "enabled": True},
        )
        assert put_cfg.status_code == 403

    en_cfg = await c.put(
        "/api/v1/services/wechat-cs/operator-relay/config",
        headers=hdr,
        json={"subscription_id": sub_id, "enabled": True, "allow_simulated_identity": False},
    )
    assert en_cfg.status_code == 200

    sb_ingest = await c.post(
        "/api/v1/services/wechat-cs/channel/events/ingest",
        headers=sb_hdr,
        json={"subscription_id": sub_id, "customer_name": "伪造客户", "content_text": "hi"},
    )
    assert sb_ingest.status_code == 403

    sb_op_in = await c.post(
        "/api/v1/services/wechat-cs/operator-relay/inbound",
        headers=sb_hdr,
        json={"subscription_id": sub_id, "text": "接管 001", "source_msg_id": "sb_in_blk_1"},
    )
    assert sb_op_in.status_code == 403

    phone = _GuardSimPhone(pg_guard_env["ws_url"], dev_id, pg_guard_env["real_tok"], _real_caps())
    phone.contacts["wxid_wang_mgr"] = ("王经理", "wxid_wang_mgr")
    await phone.connect()
    try:
        pair = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/pairings",
                headers=hdr,
                json={"subscription_id": sub_id, "expected_operator_display_name": "王经理"},
            )
        ).json()
        p_id = pair["pairing"]["id"]
        ctv = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "manager",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_guard",
                    "stable_contact_id": "wxid_wang_mgr",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "王经理",
                    "pairing_code": pair["pairing_code"],
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_auth_guard_1",
                },
                req_id="ctv_auth_guard_1",
            )
        )["result"]
        assert ctv["ok"] is True

        tn = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/notices",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "kind": "binding_test_notice",
                    "text": "权限与确认校验提醒",
                    "client_request_id": "tn_auth_guard_1",
                },
            )
        ).json()
        assert tn["ok"] is True

        sb_conf = await c.post(
            f"/api/v1/services/wechat-cs/operator-relay/pairings/{p_id}/confirm",
            headers=sb_hdr,
            json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
        )
        assert sb_conf.status_code == 403

        omit_conf = await c.post(
            f"/api/v1/services/wechat-cs/operator-relay/pairings/{p_id}/confirm",
            headers=hdr,
            json={"subscription_id": sub_id},
        )
        assert omit_conf.status_code == 409
        assert "TEST_NOTICE_NOT_CONFIRMED" in omit_conf.text

        false_conf = await c.post(
            f"/api/v1/services/wechat-cs/operator-relay/pairings/{p_id}/confirm",
            headers=hdr,
            json={"subscription_id": sub_id, "admin_confirmed_receipt": False},
        )
        assert false_conf.status_code == 409
        assert "TEST_NOTICE_NOT_CONFIRMED" in false_conf.text

        str_conf = await c.post(
            f"/api/v1/services/wechat-cs/operator-relay/pairings/{p_id}/confirm",
            headers=hdr,
            json={"subscription_id": sub_id, "admin_confirmed_receipt": "true"},
        )
        assert str_conf.status_code == 422

        settings.app_env = "prod"
        try:
            async with db.session_factory() as session:
                sub = await session.get(ServiceSubscription, sub_id)
                assert sub is not None
                sub.bound_device_id = "dev-missing-prod"
                await session.commit()

            miss_conf = await c.post(
                f"/api/v1/services/wechat-cs/operator-relay/pairings/{p_id}/confirm",
                headers=hdr,
                json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
            )
            assert miss_conf.status_code == 409
            assert "DEVICE_NOT_FOUND" in miss_conf.text

            async with db.session_factory() as session:
                sub = await session.get(ServiceSubscription, sub_id)
                dev = await session.get(Device, dev_id)
                assert sub is not None and dev is not None
                sub.bound_device_id = dev_id
                dev.owner_user_id = None
                dev.tenant_id = None
                await session.commit()

            unowned_conf = await c.post(
                f"/api/v1/services/wechat-cs/operator-relay/pairings/{p_id}/confirm",
                headers=hdr,
                json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
            )
            assert unowned_conf.status_code == 409
            assert "DEVICE_OWNERSHIP_MISMATCH" in unowned_conf.text

            async with db.session_factory() as session:
                dev = await session.get(Device, dev_id)
                assert dev is not None
                dev.owner_user_id = "other_user_id"
                await session.commit()

            other_conf = await c.post(
                f"/api/v1/services/wechat-cs/operator-relay/pairings/{p_id}/confirm",
                headers=hdr,
                json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
            )
            assert other_conf.status_code == 409
            assert "DEVICE_OWNERSHIP_MISMATCH" in other_conf.text

            async with db.session_factory() as session:
                dev = await session.get(Device, dev_id)
                assert dev is not None
                dev.owner_user_id = user_id
                await session.commit()

            ok_conf = await c.post(
                f"/api/v1/services/wechat-cs/operator-relay/pairings/{p_id}/confirm",
                headers=hdr,
                json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
            )
            assert ok_conf.status_code == 200
            assert ok_conf.json()["operator_relay"]["binding_state"] == "bound"
        finally:
            settings.app_env = "dev"
    finally:
        await phone.close()


@pytest.mark.asyncio
async def test_active_takeover_queries_and_pre_send_exclude_expired_stale_without_autorelease_pg(pg_guard_env):
    c: httpx.AsyncClient = pg_guard_env["client"]
    hdr = pg_guard_env["hdr"]
    sb_hdr = pg_guard_env["sb_hdr"]
    sub_id = pg_guard_env["sub_id"]
    dev_id = pg_guard_env["dev_id"]
    db = pg_guard_env["db"]

    phone = _GuardSimPhone(pg_guard_env["ws_url"], dev_id, pg_guard_env["real_tok"], _real_caps())
    phone.contacts["wxid_wang_mgr"] = ("王经理", "wxid_wang_mgr")
    phone.contacts["wxid_cust_lin"] = ("林女士", "wxid_cust_lin")
    await phone.connect()
    try:
        cur_bv, mgr_ctv_id, cust_ctv_id = await _bind_verified_manager_and_customer(pg_guard_env, phone)

        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            assert sub is not None
            h1 = await issue_relay_handle(session, sub=sub, customer_ref="stable:wxid_cust_lin", round_seq_hint=1)
            await session.commit()
            h1_id = h1.id
            cust_id = h1.customer_id

        tk1 = (
            await phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": cur_bv,
                    "verified_wechat_id": "wxid_cs_guard",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_wang_mgr",
                    "role": "operator",
                    "observed_header_title": "王经理",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "op_tk_001",
                    "content_text": "接管 001",
                    "occurred_at": "2026-12-21T02:10:00Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "op_tk_001",
                    "contact_verification_id": mgr_ctv_id,
                },
                req_id="op_tk_001",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert tk1["ok"] is True

        for _ in range(80):
            await asyncio.sleep(0.05)
            if any("已接管客户" in r[2] for r in phone.sent_records):
                break
        assert any("已接管客户" in r[2] for r in phone.sent_records)

        list_ok = await c.get(
            f"/api/v1/services/wechat-cs/operator-relay/handles?subscription_id={sub_id}&status=active_takeover",
            headers=sb_hdr,
        )
        assert list_ok.status_code == 200
        assert [x["id"] for x in list_ok.json()["items"]] == [h1_id]

        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            assert sub is not None
            found_ok = await find_active_relay_handle_for_customer(session, sub=sub, customer_id=cust_id)
            assert found_ok is not None and found_ok.id == h1_id

            h1_row = await session.get(WeChatCsRelaySession, h1_id)
            assert h1_row is not None
            h1_row.expires_at = utcnow() - timedelta(minutes=2)
            await session.commit()

        list_exp = await c.get(
            f"/api/v1/services/wechat-cs/operator-relay/handles?subscription_id={sub_id}&status=active_takeover",
            headers=sb_hdr,
        )
        assert list_exp.status_code == 200
        assert list_exp.json()["items"] == []

        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            cust = await session.get(WeChatCsCustomer, cust_id)
            assert sub is not None and cust is not None
            assert await find_active_relay_handle_for_customer(session, sub=sub, customer_id=cust_id) is None
            assert cust.human_takeover is True

        sent_before_cust_in = len(phone.sent_records)
        cust_msg = (
            await phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": cur_bv,
                    "verified_wechat_id": "wxid_cs_guard",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_cust_lin",
                    "role": "customer",
                    "observed_header_title": "林女士",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "cust_in_after_exp",
                    "content_text": "过期句柄不应转发消息",
                    "occurred_at": "2026-12-21T02:10:05Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "cust_in_after_exp",
                    "contact_verification_id": cust_ctv_id,
                },
                req_id="cust_in_after_exp",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert cust_msg["ok"] is True
        await asyncio.sleep(0.2)
        assert len(phone.sent_records) == sent_before_cust_in

        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            assert sub is not None
            h2 = await issue_relay_handle(session, sub=sub, customer_ref="stable:wxid_cust_lin", round_seq_hint=2)
            await session.commit()
            h2_id = h2.id

        tk2 = (
            await phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": cur_bv,
                    "verified_wechat_id": "wxid_cs_guard",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_wang_mgr",
                    "role": "operator",
                    "observed_header_title": "王经理",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "op_tk_002",
                    "content_text": "接管 002",
                    "occurred_at": "2026-12-21T02:10:10Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "op_tk_002",
                    "contact_verification_id": mgr_ctv_id,
                },
                req_id="op_tk_002",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert tk2["ok"] is True

        for _ in range(80):
            await asyncio.sleep(0.05)
            if any("002" in r[2] and "已接管客户" in r[2] for r in phone.sent_records):
                break

        async def _expire_h2_after_set_text(_frame: dict[str, Any], sim_phone: _GuardSimPhone) -> None:
            if sim_phone.active_chat_title == "林女士":
                async with db.session_factory() as session:
                    row2 = await session.get(WeChatCsRelaySession, h2_id)
                    if row2 is not None:
                        row2.expires_at = utcnow() - timedelta(seconds=10)
                        await session.commit()

        phone.on_set_text_hook = _expire_h2_after_set_text
        rep2 = (
            await phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": cur_bv,
                    "verified_wechat_id": "wxid_cs_guard",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_wang_mgr",
                    "role": "operator",
                    "observed_header_title": "王经理",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "op_rep_002_exp",
                    "content_text": "回 002 击前过期不得发出",
                    "occurred_at": "2026-12-21T02:10:15Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "op_rep_002_exp",
                    "contact_verification_id": mgr_ctv_id,
                },
                req_id="op_rep_002_exp",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert rep2["ok"] is True

        cmd2 = None
        out2 = None
        for _ in range(80):
            await asyncio.sleep(0.05)
            async with db.session_factory() as session:
                cmd2 = (
                    await session.execute(
                        select(WeChatCsOperatorCommand).where(
                            WeChatCsOperatorCommand.subscription_id == sub_id,
                            WeChatCsOperatorCommand.source_msg_id == "op_rep_002_exp",
                        )
                    )
                ).scalar_one_or_none()
                out2 = (
                    await session.execute(
                        select(WeChatCsOutboundMessage).where(
                            WeChatCsOutboundMessage.subscription_id == sub_id,
                            WeChatCsOutboundMessage.reply_text == "击前过期不得发出",
                        )
                    )
                ).scalar_one_or_none()
            if cmd2 is not None and out2 is not None and out2.status != "accepted":
                break
        phone.on_set_text_hook = None

        assert all("击前过期不得发出" not in r[2] for r in phone.sent_records)
        assert out2 is not None
        assert out2.status == "cancelled_stale"
        assert out2.error_code == "STALE_HANDLE"
        assert cmd2 is not None
        assert cmd2.status == "stale"

        async with db.session_factory() as session:
            row2_after = await session.get(WeChatCsRelaySession, h2_id)
            cust_after = await session.get(WeChatCsCustomer, cust_id)
            sub = await session.get(ServiceSubscription, sub_id)
            assert row2_after is not None and row2_after.status == "expired"
            assert cust_after is not None and cust_after.human_takeover is True
            assert sub is not None
            h3 = await issue_relay_handle(session, sub=sub, customer_ref="stable:wxid_cust_lin", round_seq_hint=3)
            await session.commit()
            h3_id = h3.id

        tk3 = (
            await phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": cur_bv,
                    "verified_wechat_id": "wxid_cs_guard",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_wang_mgr",
                    "role": "operator",
                    "observed_header_title": "王经理",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "op_tk_003",
                    "content_text": "接管 003",
                    "occurred_at": "2026-12-21T02:10:20Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "op_tk_003",
                    "contact_verification_id": mgr_ctv_id,
                },
                req_id="op_tk_003",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert tk3["ok"] is True

        for _ in range(80):
            await asyncio.sleep(0.05)
            if any("003" in r[2] and "已接管客户" in r[2] for r in phone.sent_records):
                break

        async with db.session_factory() as session:
            sub_now = await session.get(ServiceSubscription, sub_id)
            cust_now = await session.get(WeChatCsCustomer, cust_id)
            assert sub_now is not None and cust_now is not None
            relay_auth = {
                "operator_id": "op_wxid_wang_mgr",
                "handle_code": "003",
                "identity_confidence": "verified_device",
                "stable_contact_id": "wxid_wang_mgr",
                "stable_contact_id_verified": True,
                "binding_version": int(sub_now.binding_version or 1),
                "relay_binding_version": int((sub_now.channel_config_json or {})["operator_relay"]["relay_binding_version"]),
                "takeover_version": int(cust_now.takeover_version or 0),
            }

        open_before_hold = phone.open_app_count
        async with device_exec_lock.serial_hold(dev_id, "test:hold_send"):
            send_task = asyncio.create_task(
                execute_idempotent_outbound_send(
                    db,
                    pg_guard_env["ws_hub"],
                    sub=sub_now,
                    customer_name="林女士",
                    customer_id=cust_id,
                    stable_contact_id="wxid_cust_lin",
                    reply_text="排队期间句柄失效不得打开会话",
                    client_request_id="req_queued_stale_003",
                    actor="human_operator_relay",
                    expected_binding_version=int(sub_now.binding_version or 1),
                    expected_takeover_version=int(cust_now.takeover_version or 0),
                    relay_authorization=relay_auth,
                )
            )
            await asyncio.sleep(0.1)
            async with db.session_factory() as session:
                h3_row = await session.get(WeChatCsRelaySession, h3_id)
                assert h3_row is not None
                h3_row.status = "invalidated_binding"
                await session.commit()
        send_res = await send_task
        assert send_res["ok"] is False
        assert send_res["error_code"] == "STALE_HANDLE"
        assert phone.open_app_count == open_before_hold
        async with db.session_factory() as session:
            cust_final = await session.get(WeChatCsCustomer, cust_id)
            assert cust_final is not None and cust_final.human_takeover is True
    finally:
        await phone.close()


@pytest.mark.asyncio
async def test_operator_receipt_guard_post_serial_hold_cancel_unknown_and_normal_release_pg(pg_guard_env):
    c: httpx.AsyncClient = pg_guard_env["client"]
    hdr = pg_guard_env["hdr"]
    sub_id = pg_guard_env["sub_id"]
    dev_id = pg_guard_env["dev_id"]
    db = pg_guard_env["db"]
    ws_hub = pg_guard_env["ws_hub"]

    phone = _GuardSimPhone(pg_guard_env["ws_url"], dev_id, pg_guard_env["real_tok"], _real_caps())
    phone.contacts["wxid_wang_mgr"] = ("王经理", "wxid_wang_mgr")
    phone.contacts["wxid_cust_lin"] = ("林女士", "wxid_cust_lin")
    await phone.connect()
    try:
        cur_bv, mgr_ctv_id, _ = await _bind_verified_manager_and_customer(pg_guard_env, phone)
        cfg_now = (
            await c.get(f"/api/v1/services/wechat-cs/operator-relay/config?subscription_id={sub_id}", headers=hdr)
        ).json()
        op_id = cfg_now["operator_relay"]["operator_id"]
        rv_now = int(cfg_now["relay_binding_version"])

        async with db.session_factory() as session:
            sub_now = await session.get(ServiceSubscription, sub_id)
            assert sub_now is not None

        open_before_rcpt_hold = phone.open_app_count
        async with device_exec_lock.serial_hold(dev_id, "test:rcpt_revoke_hold"):
            rcpt_task = asyncio.create_task(
                send_operator_receipt(
                    db,
                    ws_hub,
                    sub=sub_now,
                    operator_id=op_id,
                    handle_code="010",
                    text="排队期间关闭开关不得打开会话",
                    deliver_to_device=True,
                    receipt_source_msg_id="rcpt_hold_revoke_1",
                    expected_binding_version=cur_bv,
                    expected_relay_binding_version=rv_now,
                    expected_device_id=dev_id,
                )
            )
            await asyncio.sleep(0.1)
            dis_res = await c.put(
                "/api/v1/services/wechat-cs/operator-relay/config",
                headers=hdr,
                json={"subscription_id": sub_id, "enabled": False},
            )
            assert dis_res.status_code == 200
        rcpt_res = await rcpt_task
        assert rcpt_res["delivery_status"] == "failed"
        assert rcpt_res["error_code"] in ("OPERATOR_RELAY_DISABLED", "RELAY_BINDING_MISMATCH")
        assert phone.open_app_count == open_before_rcpt_hold

        await c.put(
            "/api/v1/services/wechat-cs/operator-relay/config",
            headers=hdr,
            json={"subscription_id": sub_id, "enabled": True, "allow_simulated_identity": False},
        )
        pair_hold = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/pairings",
                headers=hdr,
                json={"subscription_id": sub_id, "expected_operator_display_name": "王经理"},
            )
        ).json()
        p_hold_id = pair_hold["pairing"]["id"]
        ctv_hold = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "manager",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_guard",
                    "stable_contact_id": "wxid_wang_mgr",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "王经理",
                    "pairing_code": pair_hold["pairing_code"],
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_pair_hold_1",
                },
                req_id="ctv_pair_hold_1",
            )
        )["result"]
        assert ctv_hold["ok"] is True

        open_before_notice_hold = phone.open_app_count
        async with device_exec_lock.serial_hold(dev_id, "test:notice_expire_hold"):
            notice_task = asyncio.create_task(
                c.post(
                    "/api/v1/services/wechat-cs/operator-relay/notices",
                    headers=hdr,
                    json={
                        "subscription_id": sub_id,
                        "kind": "binding_test_notice",
                        "text": "排队期间配对失效不得发送",
                        "client_request_id": "tn_hold_exp_1",
                    },
                )
            )
            await asyncio.sleep(0.1)
            async with db.session_factory() as session:
                p_row = await session.get(WeChatCsOperatorPairing, p_hold_id)
                assert p_row is not None
                p_row.expires_at = utcnow() - timedelta(minutes=2)
                await session.commit()
        notice_resp = (await notice_task).json()
        assert notice_resp["ok"] is False
        assert notice_resp["delivery_status"] == "failed"
        assert notice_resp["error_code"] == "PAIRING_EXPIRED"
        assert phone.open_app_count == open_before_notice_hold

        cur_bv, mgr_ctv_id, cust_ctv_id = await _bind_verified_manager_and_customer(pg_guard_env, phone)
        cfg_ok = (
            await c.get(f"/api/v1/services/wechat-cs/operator-relay/config?subscription_id={sub_id}", headers=hdr)
        ).json()
        op_id = cfg_ok["operator_relay"]["operator_id"]
        rv_ok = int(cfg_ok["relay_binding_version"])

        async with db.session_factory() as session:
            sub_now = await session.get(ServiceSubscription, sub_id)
            assert sub_now is not None
            h10 = await issue_relay_handle(session, sub=sub_now, customer_ref="stable:wxid_cust_lin", round_seq_hint=10)
            await session.commit()
            h10_id = h10.id
            cust_id = h10.customer_id

        open_entered = asyncio.Event()
        async def _wait_open(_frame):
            open_entered.set()
            await asyncio.sleep(5.0)
        phone.on_open_app_hook = _wait_open
        pre_cancel_task = asyncio.create_task(
            send_operator_receipt(
                db,
                ws_hub,
                sub=sub_now,
                operator_id=op_id,
                handle_code="010",
                text="击前取消测试",
                deliver_to_device=True,
                receipt_source_msg_id="rcpt_cancel_pretap_1",
                expected_binding_version=cur_bv,
                expected_relay_binding_version=rv_ok,
                expected_device_id=dev_id,
            )
        )
        await asyncio.wait_for(open_entered.wait(), timeout=5.0)
        pre_cancel_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await pre_cancel_task
        phone.on_open_app_hook = None

        async with db.session_factory() as session:
            m_pre = (
                await session.execute(
                    select(WeChatCsOperatorMessage).where(
                        WeChatCsOperatorMessage.subscription_id == sub_id,
                        WeChatCsOperatorMessage.source_msg_id == "rcpt_cancel_pretap_1",
                    )
                )
            ).scalar_one_or_none()
            assert m_pre is not None
            assert m_pre.delivery_status == "failed"
            assert m_pre.meta_json.get("error_code") == "WS_DISCONNECTED"

        tap_entered = asyncio.Event()
        async def _wait_tap(_frame, _sim):
            tap_entered.set()
            await asyncio.sleep(5.0)
        phone.on_tap_send_hook = _wait_tap
        post_cancel_task = asyncio.create_task(
            send_operator_receipt(
                db,
                ws_hub,
                sub=sub_now,
                operator_id=op_id,
                handle_code="010",
                text="击后取消未知状态测试",
                deliver_to_device=True,
                receipt_source_msg_id="rcpt_cancel_posttap_1",
                expected_binding_version=cur_bv,
                expected_relay_binding_version=rv_ok,
                expected_device_id=dev_id,
            )
        )
        await asyncio.wait_for(tap_entered.wait(), timeout=5.0)
        post_cancel_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await post_cancel_task
        phone.on_tap_send_hook = None

        async with db.session_factory() as session:
            m_unk = (
                await session.execute(
                    select(WeChatCsOperatorMessage).where(
                        WeChatCsOperatorMessage.subscription_id == sub_id,
                        WeChatCsOperatorMessage.source_msg_id == "rcpt_cancel_posttap_1",
                    )
                )
            ).scalar_one_or_none()
            assert m_unk is not None
            assert m_unk.delivery_status == "unknown"
            assert m_unk.meta_json.get("error_code") == "OP_RECEIPT_SEND_UNKNOWN"

        open_before_replay = phone.open_app_count
        replay_unk = await send_operator_receipt(
            db,
            ws_hub,
            sub=sub_now,
            operator_id=op_id,
            handle_code="010",
            text="击后取消未知状态测试",
            deliver_to_device=True,
            receipt_source_msg_id="rcpt_cancel_posttap_1",
            expected_binding_version=cur_bv,
            expected_relay_binding_version=rv_ok,
            expected_device_id=dev_id,
        )
        assert replay_unk["idempotent_replay"] is True
        assert replay_unk["delivery_status"] == "unknown"
        assert phone.open_app_count == open_before_replay

        tk10 = (
            await phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": cur_bv,
                    "verified_wechat_id": "wxid_cs_guard",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_wang_mgr",
                    "role": "operator",
                    "observed_header_title": "王经理",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "op_tk_010",
                    "content_text": "接管 010",
                    "occurred_at": "2026-12-21T02:11:00Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "op_tk_010",
                    "contact_verification_id": mgr_ctv_id,
                },
                req_id="op_tk_010",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert tk10["ok"] is True

        for _ in range(80):
            await asyncio.sleep(0.05)
            if any("010" in r[2] and "已接管客户" in r[2] for r in phone.sent_records):
                break

        rel10 = (
            await phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": cur_bv,
                    "verified_wechat_id": "wxid_cs_guard",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_wang_mgr",
                    "role": "operator",
                    "observed_header_title": "王经理",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "op_rel_010",
                    "content_text": "交还 010",
                    "occurred_at": "2026-12-21T02:11:05Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "op_rel_010",
                    "contact_verification_id": mgr_ctv_id,
                },
                req_id="op_rel_010",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert rel10["ok"] is True

        for _ in range(80):
            await asyncio.sleep(0.05)
            if any("010" in r[2] and "已交还客户" in r[2] for r in phone.sent_records):
                break
        assert any("010" in r[2] and "已交还客户" in r[2] for r in phone.sent_records)

        async with db.session_factory() as session:
            h10_after = await session.get(WeChatCsRelaySession, h10_id)
            cust_after = await session.get(WeChatCsCustomer, cust_id)
            assert h10_after is not None and h10_after.status == "released"
            assert cust_after is not None and cust_after.human_takeover is False

        cfg_after = (
            await c.get(f"/api/v1/services/wechat-cs/operator-relay/config?subscription_id={sub_id}", headers=hdr)
        ).json()
        assert cfg_after["operator_relay"]["binding_state"] == "bound"
        assert cfg_after["operator_relay"]["identity_confidence"] == "verified_device"
        assert cfg_after["operator_relay"]["stable_contact_id_verified"] is True
        assert ws_hub.get_wechat_contact_verification(dev_id, mgr_ctv_id) is not None
        assert ws_hub.get_wechat_contact_verification(dev_id, cust_ctv_id) is not None
    finally:
        await phone.close()


@pytest.mark.asyncio
async def test_forward_recovery_across_workers_pg(pg_guard_env):
    """Use a separate disconnected hub, real subscription locks and a local WS recipient."""
    from app.db.models import WeChatCsInboundEvent
    from app.gateway.ws_hub import DeviceWsHub
    from app.services.wechat_operator_relay import retry_customer_forward

    env = pg_guard_env
    db, sub_id = env["db"], env["sub_id"]
    phone = _GuardSimPhone(env["ws_url"], env["dev_id"], env["real_tok"], _real_caps())
    phone.contacts["wxid_wang_mgr"] = ("王经理", "wxid_wang_mgr")
    phone.contacts["wxid_cust_lin"] = ("林女士", "wxid_cust_lin")
    await phone.connect()
    try:
        bv, _, _ = await _bind_verified_manager_and_customer(env, phone)
        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            handle = await issue_relay_handle(session, sub=sub, customer_ref="stable:wxid_cust_lin", round_seq_hint=1)
            cust = await session.get(WeChatCsCustomer, handle.customer_id)
            cust.human_takeover = True
            cust.assigned_owner = f"human:{handle.operator_id}"
            handle.status = "active_takeover"
            handle.takeover_version = cust.takeover_version = 9
            event = WeChatCsInboundEvent(
                subscription_id=sub_id, user_id=sub.user_id, seq=999, event_type="inbound_message",
                customer_id=cust.id, customer_name=cust.customer_name, binding_version=bv,
                content_text="断线期间新的追问", meta_json={
                    "forward_status": "pending", "forward_handle": handle.handle_code,
                    "forward_relay_version": handle.relay_binding_version, "takeover_version": 9,
                    "forward_retry_at": int(utcnow().timestamp()) + 600,
                },
            )
            session.add(event)
            await session.commit()
            source = f"fwd:{sub_id}:{handle.handle_code}:999"
            event_id = event.id
        query = select(WeChatCsOperatorMessage).where(WeChatCsOperatorMessage.source_msg_id == source)
        offline = DeviceWsHub()
        await retry_customer_forward(db, offline, event_id)
        async with db.session_factory() as session:
            row = (await session.scalars(query)).one()
            assert row.delivery_status == "failed"
            row_id = row.id
            # Another server has reserved the same failed row and has not yet received a tap ACK.
            row.delivery_status = "pending_delivery"
            row.meta_json = {"reserved_at": int(utcnow().timestamp())}
            await session.commit()
        await retry_customer_forward(db, offline, event_id)
        async with db.session_factory() as session:
            assert (await session.get(WeChatCsInboundEvent, event_id)).meta_json["forward_status"] == "pending"
            row = (await session.scalars(query)).one()
            assert row.id == row_id and row.delivery_status == "pending_delivery"
            # The reserving worker reports a pre-tap failure.
            row.delivery_status = "failed"
            await session.commit()

        before = len(phone.sent_records)
        await asyncio.gather(*(retry_customer_forward(db, env["ws_hub"], event_id) for _ in range(3)))
        assert len(phone.sent_records) == before + 1
        assert phone.sent_records[-1][1] == "wxid_wang_mgr"
        assert "断线期间新的追问" in phone.sent_records[-1][2]
        async with db.session_factory() as session:
            row = (await session.scalars(query)).one()
            assert row.id == row_id and row.delivery_status == "ui_displayed"
            assert (await session.get(WeChatCsInboundEvent, event_id)).meta_json["forward_status"] == "ui_displayed"
    finally:
        await phone.close()
