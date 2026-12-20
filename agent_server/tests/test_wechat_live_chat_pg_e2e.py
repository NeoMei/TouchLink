from __future__ import annotations

import asyncio
from datetime import datetime, timedelta, timezone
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
    WeChatCsInboundEvent,
    WeChatCsOperatorCommand,
)
from app.main import create_app
from app.services.wechat_operator_relay import issue_relay_handle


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


def _node(
    text: str = "",
    desc: str = "",
    cls: str = "android.widget.TextView",
    bounds: list[int] | None = None,
    hint: str = "",
) -> dict[str, Any]:
    return {
        "cls": cls,
        "res": "",
        "text": text,
        "desc": desc,
        "hint": hint,
        "bounds": bounds or [100, 100, 400, 180],
        "flags": [],
    }


class _LiveProtocolWsPhone:
    def __init__(self, ws_url: str, device_id: str, token: str, capabilities: list[str]) -> None:
        self.ws_url = ws_url
        self.device_id = device_id
        self.token = token
        self.capabilities = capabilities
        self.ws = None
        self._task: asyncio.Task[None] | None = None
        self._pending_acks: dict[str, asyncio.Future[dict[str, Any]]] = {}
        self.stage = "home"
        self.search_queries: list[str] = []
        self.sent_records: list[tuple[str, str, str]] = []
        self.last_typed = ""
        self.active_chat_title = ""
        self.active_verified_stable_id = ""
        self.contacts: dict[str, tuple[str, str]] = {}
        self.logged_in_wechat_id = "wxid_cs_live"
        self.active_clone_slot = "primary"
        self.rpc_delay_sec = 0.0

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

    async def push_event(
        self,
        event_type: str,
        payload: dict[str, Any],
        req_id: str,
        *,
        method: str = "event.push",
    ) -> dict[str, Any]:
        return await self._call(method, {"type": event_type, "payload": payload}, req_id=req_id)

    async def send_event_no_wait(
        self,
        event_type: str,
        payload: dict[str, Any],
        req_id: str,
        *,
        method: str = "event.pushEventWithAck",
    ) -> asyncio.Future[dict[str, Any]]:
        fut: asyncio.Future[dict[str, Any]] = asyncio.get_running_loop().create_future()
        self._pending_acks[req_id] = fut
        await self.ws.send(
            json.dumps(
                {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "method": method,
                    "params": {"type": event_type, "payload": payload},
                }
            )
        )
        return fut

    async def _call(self, method: str, params: dict[str, Any], req_id: str | None = None) -> dict[str, Any]:
        rid = req_id or f"req_{len(self._pending_acks) + 1}_{method}"
        fut: asyncio.Future[dict[str, Any]] = asyncio.get_running_loop().create_future()
        self._pending_acks[rid] = fut
        await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "method": method, "params": params}))
        return await asyncio.wait_for(fut, timeout=15.0)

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
        rid = frame.get("id")
        method = frame.get("method")
        if self.rpc_delay_sec > 0:
            await asyncio.sleep(self.rpc_delay_sec)
        if method == "action.exec":
            params = frame.get("params") or {}
            act = params.get("action") or {}
            atype = act.get("type")
            if atype == "open_app":
                self.stage = "home"
                await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True}}))
            elif atype == "set_text":
                txt = str(act.get("text") or "")
                self.last_typed = txt
                if self.stage == "search":
                    self.search_queries.append(txt)
                    self.stage = "search_results"
                    self._pending_search_query = txt
                elif self.stage == "chat":
                    exp_stable = str(act.get("expected_stable_contact_id") or "")
                    if act.get("require_verified_stable_contact") and self.active_verified_stable_id != exp_stable:
                        await self.ws.send(
                            json.dumps(
                                {
                                    "jsonrpc": "2.0",
                                    "id": rid,
                                    "result": {"ok": False, "error_code": "STABLE_CONTACT_UNVERIFIED", "detail": "blocked"},
                                }
                            )
                        )
                        return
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
                    exp_stable = str(act.get("expected_stable_contact_id") or "")
                    if act.get("require_verified_stable_contact") and self.active_verified_stable_id != exp_stable:
                        await self.ws.send(
                            json.dumps(
                                {
                                    "jsonrpc": "2.0",
                                    "id": rid,
                                    "result": {"ok": False, "error_code": "STABLE_CONTACT_UNVERIFIED", "detail": "blocked"},
                                }
                            )
                        )
                        return
                    self.sent_records.append((self.active_chat_title, self.active_verified_stable_id, self.last_typed))
                    obs = self._obs(
                        [
                            _node(text="返回", desc="返回", bounds=[20, 40, 120, 110]),
                            _node(text=self.active_chat_title, bounds=[300, 40, 700, 110]),
                            _node(text=self.last_typed, bounds=[400, 600, 950, 700]),
                            _node(text="", hint="输入消息", cls="android.widget.EditText", bounds=[120, 880, 760, 960]),
                            _node(text="发送", cls="android.widget.Button", bounds=[800, 880, 960, 960]),
                        ]
                    )
                    await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True, "observation": obs}}))
                else:
                    await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True}}))
        elif method == "observe.snapshot":
            if self.stage == "home":
                nodes = [_node(text="微信", bounds=[60, 40, 260, 110]), _node(desc="搜索", bounds=[860, 40, 960, 110])]
            elif self.stage == "search":
                nodes = [_node(hint="搜索", cls="android.widget.EditText", bounds=[120, 60, 850, 130])]
            elif self.stage == "search_results":
                q = getattr(self, "_pending_search_query", "")
                if q in self.contacts:
                    cname, wxid = self.contacts[q]
                    nodes = [
                        _node(text="联系人", bounds=[60, 180, 300, 230]),
                        _node(text=cname, bounds=[140, 250, 760, 300]),
                        _node(text=f"微信号：{wxid}", bounds=[140, 305, 760, 345]),
                    ]
                else:
                    nodes = [_node(text="联系人", bounds=[60, 180, 300, 230])]
            else:
                nodes = [
                    _node(text="返回", desc="返回", bounds=[20, 40, 120, 110]),
                    _node(text=self.active_chat_title, bounds=[300, 40, 700, 110]),
                    _node(text="", hint="输入消息", cls="android.widget.EditText", bounds=[120, 880, 760, 960]),
                    _node(text="发送", cls="android.widget.Button", bounds=[800, 880, 960, 960]),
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
async def pg_live_env():
    pytest.importorskip("asyncpg")
    initdb_bin, pg_ctl_bin = _resolve_pg_bin_pair()
    if not initdb_bin or not pg_ctl_bin:
        pytest.skip("PostgreSQL binaries not configured (set TOUCHLINK_TEST_PG_BIN_DIR or add initdb/pg_ctl to PATH)")

    tmpdir = Path(tempfile.mkdtemp(prefix="tl-pg-live-"))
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
    config = uvicorn.Config(app, host="127.0.0.1", port=port, workers=1, log_level="warning")
    server = uvicorn.Server(config)
    srv_task = asyncio.create_task(server.serve())
    while not server.started:
        await asyncio.sleep(0.05)

    try:
        async with httpx.AsyncClient(base_url=f"http://127.0.0.1:{port}", timeout=20.0) as client:
            login = await client.post("/api/v1/auth/dev-login", json={"username": "live_pg_boss", "role": "user"})
            assert login.status_code == 200
            token = login.json()["access_token"]
            hdr = {"Authorization": f"Bearer {token}"}
            user_id = login.json()["user"]["id"]
            tenant_id = login.json()["user"]["tenant_id"]

            real_tok = "tok_pg_real_01"
            sim_tok = "tok_pg_sim_02"
            async with app.state.db.session_factory() as session:
                session.add(
                    Device(
                        id="dev-pg-real-01",
                        tenant_id=tenant_id,
                        pool_name="standard",
                        owner_user_id=user_id,
                        token_hash=hash_secret(real_tok),
                        device_type="phone",
                        status="offline",
                    )
                )
                session.add(
                    Device(
                        id="dev-pg-sim-02",
                        tenant_id=tenant_id,
                        pool_name="standard",
                        owner_user_id=user_id,
                        token_hash=hash_secret(sim_tok),
                        device_type="phone",
                        status="offline",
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
                    "bound_device_id": "dev-pg-real-01",
                    "wechat_account_name": "直播售后主号",
                    "wechat_id": "wxid_cs_live",
                    "wechat_clone_slot": "primary",
                    "mode": "hybrid",
                    "auto_reply_enabled": False,
                    "strict_stable_contact_outbound": True,
                },
            )

            yield {
                "app": app,
                "db": app.state.db,
                "ws_hub": app.state.ws_hub,
                "client": client,
                "ws_url": f"ws://127.0.0.1:{port}/ws/v1/device",
                "hdr": hdr,
                "mcp_hdr": {"Authorization": f"Bearer {mcp_token}"},
                "sub_id": sub_id,
                "real_tok": real_tok,
                "sim_tok": sim_tok,
            }
    finally:
        server.should_exit = True
        await srv_task
        settings.database_url = orig_db_url
        settings.bootstrap_demo_data = orig_boot
        settings.llm_api_key = orig_llm
        subprocess.run([pg_ctl_bin, "-D", str(pgdata), "stop", "-m", "immediate"], capture_output=True)
        shutil.rmtree(tmpdir, ignore_errors=True)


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


@pytest.mark.asyncio
async def test_wechat_login_state_and_contact_verification_lifecycle_pg(pg_live_env):
    c: httpx.AsyncClient = pg_live_env["client"]
    hdr = pg_live_env["hdr"]
    mcp_hdr = pg_live_env["mcp_hdr"]
    sub_id = pg_live_env["sub_id"]
    ws_hub = pg_live_env["ws_hub"]

    st_off = (await c.get("/api/v1/services/wechat-cs/channel/status", headers=mcp_hdr)).json()
    assert st_off["subscription"]["wechat_login_state"] == "unknown"
    assert st_off["account_snapshot"]["wechat_login_state"] == "unknown"
    assert st_off["binding_snapshot"]["bound_device_id"] == "dev-pg-real-01"
    assert st_off["device_snapshot"]["online"] is False

    phone = _LiveProtocolWsPhone(pg_live_env["ws_url"], "dev-pg-real-01", pg_live_env["real_tok"], _real_caps())
    await phone.connect()
    try:
        st_online_unverified = (await c.get("/api/v1/services/wechat-cs/channel/status", headers=mcp_hdr)).json()
        assert st_online_unverified["device_snapshot"]["online"] is True
        assert st_online_unverified["subscription"]["wechat_login_state"] == "unknown"

        ctv_ack = await phone.push_event(
            "WECHAT_CONTACT_VERIFIED",
            {
                "role": "customer",
                "clone_slot": "primary",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_live",
                "stable_contact_id": "wxid_cust_alpha",
                "stable_contact_id_verified": True,
                "contact_display_name": "陈小姐",
                "source_proof": "a11y_contact_profile",
                "identity_confidence": "verified_device",
                "dedupe_key": "ctv_alpha_1",
            },
            req_id="ctv_alpha_1",
        )
        res = ctv_ack["result"]
        assert res["ok"] is True
        assert res["subscription_id"] == sub_id
        assert res["binding_version"] >= 2
        ctv_id = res["contact_verification_id"]
        assert ctv_id.startswith("ctv_")

        st_logged = (await c.get("/api/v1/services/wechat-cs/channel/status", headers=mcp_hdr)).json()
        assert st_logged["subscription"]["wechat_login_state"] == "logged_in"
        assert st_logged["account_snapshot"]["wechat_login_state"] == "logged_in"
        assert st_logged["account_snapshot"]["verified_wechat_id"] == "wxid_cs_live"
        assert st_logged["account_snapshot"]["active_contact_verification_count"] == 1

        sess = ws_hub.get_session("dev-pg-real-01")
        assert sess is not None
        past = datetime.now(timezone.utc) - timedelta(seconds=5)
        sess.wechat_contact_verifications[ctv_id]["expires_at"] = past
        sess.wechat_login_verifications[sub_id]["expires_at"] = past

        st_expired = (await c.get("/api/v1/services/wechat-cs/channel/status", headers=mcp_hdr)).json()
        assert st_expired["subscription"]["wechat_login_state"] == "unknown"

        expired_live = await phone.push_event(
            "WECHAT_CHAT_LIVE",
            {
                "subscription_id": sub_id,
                "binding_version": res["binding_version"],
                "verified_wechat_id": "wxid_cs_live",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "stable_contact_id_verified": True,
                "identity_confidence": "verified_device",
                "stable_contact_id": "wxid_cust_alpha",
                "role": "customer",
                "observed_header_title": "陈小姐",
                "source_proof": "a11y_verified_live_chat",
                "source_msg_id": "live_exp_1",
                "content_text": "过期证据不应入队",
                "occurred_at": "2026-12-21T01:10:00Z",
                "direction": "inbound",
                "is_group": False,
                "dedupe_key": "live_exp_1",
                "contact_verification_id": ctv_id,
            },
            req_id="live_exp_req",
            method="event.pushEventWithAck",
        )
        assert expired_live["result"]["ok"] is False
        assert expired_live["result"]["accepted"] is False
        assert expired_live["result"]["error_code"] == "CONTACT_VERIFICATION_INVALID"
        assert "核验" in expired_live["result"]["error_detail"]

        re_ctv = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_live",
                    "stable_contact_id": "wxid_cust_alpha",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "陈小姐",
                    "source_proof": "a11y_contact_profile",
                    "dedupe_key": "ctv_alpha_2",
                },
                req_id="ctv_alpha_2",
            )
        )["result"]
        ctv_id_2 = re_ctv["contact_verification_id"]
        assert (await c.get("/api/v1/services/wechat-cs/channel/status", headers=mcp_hdr)).json()["subscription"]["wechat_login_state"] == "logged_in"
    finally:
        await phone.close()

    await asyncio.sleep(0.1)
    assert (await c.get("/api/v1/services/wechat-cs/channel/status", headers=mcp_hdr)).json()["subscription"]["wechat_login_state"] == "unknown"

    phone2 = _LiveProtocolWsPhone(pg_live_env["ws_url"], "dev-pg-real-01", pg_live_env["real_tok"], _real_caps())
    await phone2.connect()
    try:
        assert (await c.get("/api/v1/services/wechat-cs/channel/status", headers=mcp_hdr)).json()["subscription"]["wechat_login_state"] == "unknown"
        old_ctv_after_reconnect = await phone2.push_event(
            "WECHAT_CHAT_LIVE",
            {
                "subscription_id": sub_id,
                "binding_version": re_ctv["binding_version"],
                "verified_wechat_id": "wxid_cs_live",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "stable_contact_id_verified": True,
                "identity_confidence": "verified_device",
                "stable_contact_id": "wxid_cust_alpha",
                "role": "customer",
                "observed_header_title": "陈小姐",
                "source_proof": "a11y_verified_live_chat",
                "source_msg_id": "live_reconn_old_1",
                "content_text": "断线旧会话凭证不得使用",
                "occurred_at": "2026-12-21T01:11:00Z",
                "direction": "inbound",
                "is_group": False,
                "dedupe_key": "live_reconn_old_1",
                "contact_verification_id": ctv_id_2,
            },
            req_id="live_reconn_old",
            method="event.pushEventWithAck",
        )
        assert old_ctv_after_reconnect["result"]["ok"] is False
        assert old_ctv_after_reconnect["result"]["accepted"] is False
        assert old_ctv_after_reconnect["result"]["error_code"] == "CONTACT_VERIFICATION_INVALID"

        ctv3 = (
            await phone2.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_live",
                    "stable_contact_id": "wxid_cust_alpha",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "陈小姐",
                    "source_proof": "a11y_contact_profile",
                    "dedupe_key": "ctv_alpha_3",
                },
                req_id="ctv_alpha_3",
            )
        )["result"]
        assert (await c.get("/api/v1/services/wechat-cs/channel/status", headers=mcp_hdr)).json()["subscription"]["wechat_login_state"] == "logged_in"

        switch_ack = await phone2.push_event(
            "WECHAT_CHAT_LIVE",
            {
                "subscription_id": sub_id,
                "binding_version": ctv3["binding_version"],
                "verified_wechat_id": "wxid_other_switched",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "stable_contact_id_verified": True,
                "identity_confidence": "verified_device",
                "stable_contact_id": "wxid_cust_alpha",
                "role": "customer",
                "observed_header_title": "陈小姐",
                "source_proof": "a11y_verified_live_chat",
                "source_msg_id": "live_switch_1",
                "content_text": "换号后应重置登录态",
                "occurred_at": "2026-12-21T01:12:00Z",
                "direction": "inbound",
                "is_group": False,
                "dedupe_key": "live_switch_1",
                "contact_verification_id": ctv3["contact_verification_id"],
            },
            req_id="live_switch_req",
            method="event.pushEventWithAck",
        )
        assert switch_ack["result"]["ok"] is False
        assert switch_ack["result"]["error_code"] == "IN_APP_ACCOUNT_SWITCHED"
        assert (await c.get("/api/v1/services/wechat-cs/channel/status", headers=mcp_hdr)).json()["subscription"]["wechat_login_state"] == "unknown"

        await c.put("/api/v1/services/wechat-cs/config", headers=hdr, json={"subscription_id": sub_id, "wechat_id": "wxid_cs_live"})
    finally:
        await phone2.close()


@pytest.mark.asyncio
async def test_wechat_chat_live_strict_contract_draft_eligibility_and_dedupe_pg(pg_live_env):
    c: httpx.AsyncClient = pg_live_env["client"]
    mcp_hdr = pg_live_env["mcp_hdr"]
    sub_id = pg_live_env["sub_id"]
    db = pg_live_env["db"]

    http_spoof = await c.post(
        "/api/v1/services/wechat-cs/channel/events/ingest",
        headers=mcp_hdr,
        json={
            "subscription_id": sub_id,
            "customer_name": "李小姐",
            "source_msg_id": "http_live_spoof_1",
            "content_text": "HTTP不得注入实时实证",
            "meta": {"source_proof": "a11y_verified_live_chat"},
        },
    )
    assert http_spoof.status_code == 403

    sim_phone = _LiveProtocolWsPhone(
        pg_live_env["ws_url"],
        "dev-pg-sim-02",
        pg_live_env["sim_tok"],
        _real_caps() + ["simulated_test_device"],
    )
    await sim_phone.connect()
    try:
        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            sub.bound_device_id = "dev-pg-sim-02"
            await session.commit()
        sim_res = (
            await sim_phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": 2,
                    "verified_wechat_id": "wxid_cs_live",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_li_cust",
                    "role": "customer",
                    "observed_header_title": "李小姐",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "sim_live_1",
                    "content_text": "模拟设备不得发实时事件",
                    "occurred_at": "2026-12-21T01:15:00Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "sim_live_1",
                    "contact_verification_id": "ctv_forged",
                },
                req_id="sim_live_1",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert sim_res["ok"] is False
        assert sim_res["accepted"] is False
    finally:
        await sim_phone.close()
        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            sub.bound_device_id = "dev-pg-real-01"
            await session.commit()

    phone = _LiveProtocolWsPhone(pg_live_env["ws_url"], "dev-pg-real-01", pg_live_env["real_tok"], _real_caps())
    await phone.connect()
    try:
        ctv = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_live",
                    "stable_contact_id": "wxid_li_cust",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "李小姐",
                    "source_proof": "a11y_contact_profile",
                    "dedupe_key": "ctv_li_1",
                },
                req_id="ctv_li_1",
            )
        )["result"]
        assert ctv["ok"] is True
        ctv_id = ctv["contact_verification_id"]
        bv = ctv["binding_version"]

        await phone.push_event(
            "NOTIFICATION_RECEIVED",
            {
                "pkg": "com.tencent.mm",
                "title": "李小姐",
                "text": "普通通知降级",
                "clone_slot": "primary",
                "android_user_id": 0,
                "source_proof": "notification_listener_user_handle",
                "identity_confidence": "verified_device",
            },
            req_id="notif_li_1",
        )

        bad_cases = [
            ({"wechat_clone_slot": "clone", "android_user_id": 999}, "CLONE_SLOT_FORBIDDEN"),
            ({"is_group": True}, "GROUP_CHAT_FORBIDDEN"),
            ({"direction": "outbound"}, "INVALID_DIRECTION"),
            ({"binding_version": None}, "BINDING_VERSION_REQUIRED"),
            ({"binding_version": bv + 99}, "BINDING_VERSION_MISMATCH"),
            ({"observed_header_title": "冒名昵称"}, "CONTACT_VERIFICATION_MISMATCH"),
            ({"role": "operator"}, "CONTACT_VERIFICATION_MISMATCH"),
            ({"occurred_at": "2026-12-21T01:20:00"}, "INVALID_OCCURRED_AT"),
        ]
        base_payload = {
            "subscription_id": sub_id,
            "binding_version": bv,
            "verified_wechat_id": "wxid_cs_live",
            "wechat_clone_slot": "primary",
            "android_user_id": 0,
            "stable_contact_id_verified": True,
            "identity_confidence": "verified_device",
            "stable_contact_id": "wxid_li_cust",
            "role": "customer",
            "observed_header_title": "李小姐",
            "source_proof": "a11y_verified_live_chat",
            "source_msg_id": "live_li_bad",
            "content_text": "异常校验",
            "occurred_at": "2026-12-21T01:20:00Z",
            "direction": "inbound",
            "is_group": False,
            "dedupe_key": "live_li_bad",
            "contact_verification_id": ctv_id,
        }
        for idx, (patch, expected_code) in enumerate(bad_cases):
            cand = dict(base_payload)
            cand.update(patch)
            if cand["binding_version"] is None:
                cand.pop("binding_version")
            ack = (await phone.push_event("WECHAT_CHAT_LIVE", cand, req_id=f"bad_live_{idx}", method="event.pushEventWithAck"))["result"]
            assert ack["ok"] is False
            assert ack["accepted"] is False
            assert ack["error_code"] == expected_code
            assert ack["error_detail"]
            assert ack["recovery_hint"]

        valid_payload = {
            "subscription_id": sub_id,
            "binding_version": bv,
            "verified_wechat_id": "wxid_cs_live",
            "wechat_clone_slot": "primary",
            "android_user_id": 0,
            "stable_contact_id_verified": True,
            "identity_confidence": "verified_device",
            "stable_contact_id": "wxid_li_cust",
            "role": "customer",
            "observed_header_title": "李小姐",
            "source_proof": "a11y_verified_live_chat",
            "source_msg_id": "live_li_msg_1",
            "content_text": "你好，请问风衣今天能发顺丰吗？",
            "occurred_at": "2026-12-21T01:22:00+00:00",
            "direction": "inbound",
            "is_group": False,
            "dedupe_key": "dk_live_li_1",
            "contact_verification_id": ctv_id,
        }
        ack1 = (await phone.push_event("WECHAT_CHAT_LIVE", valid_payload, req_id="live_ok_1", method="event.pushEventWithAck"))["result"]
        assert ack1["ok"] is True
        assert ack1["accepted"] is True
        assert ack1["deduplicated"] is False
        assert ack1["customer_ref"] == "stable:wxid_li_cust"
        seq1 = ack1["seq"]

        ack2 = (await phone.push_event("WECHAT_CHAT_LIVE", valid_payload, req_id="live_ok_dup_dk", method="event.pushEventWithAck"))["result"]
        assert ack2["ok"] is True
        assert ack2["accepted"] is True
        assert ack2["deduplicated"] is True
        assert ack2["seq"] == seq1

        retry_diff_dk = dict(valid_payload)
        retry_diff_dk["dedupe_key"] = "dk_live_li_1_retry_missing_ack"
        ack3 = (await phone.push_event("WECHAT_CHAT_LIVE", retry_diff_dk, req_id="live_ok_dup_src", method="event.pushEventWithAck"))["result"]
        assert ack3["ok"] is True
        assert ack3["accepted"] is True
        assert ack3["deduplicated"] is True
        assert ack3["seq"] == seq1

        ev_list = (await c.get("/api/v1/services/wechat-cs/channel/events?cursor_seq=0", headers=mcp_hdr)).json()["events"]
        live_inbounds = [
            e
            for e in ev_list
            if e["event_type"] == "inbound_message" and e["source_msg_id"] == "live_li_msg_1"
        ]
        assert len(live_inbounds) == 1
        m = live_inbounds[0]["meta"]
        assert m["stable_contact_id_verified"] is True
        assert m["identity_confidence"] == "verified_device"
        assert m["stable_contact_id"] == "wxid_li_cust"
        assert m["customer_ref"] == "stable:wxid_li_cust"
        assert m["is_history"] is False
        assert m["history_backfill"] is False
        assert m["auto_reply_allowed"] is True
        assert m["live_chat"] is True
        assert m["source_proof"] == "a11y_verified_live_chat"
        assert m["binding_version"] == bv
        assert m["wechat_clone_slot"] == "primary"
    finally:
        await phone.close()


@pytest.mark.asyncio
async def test_duplicate_name_customers_isolated_by_stable_ref_pg(pg_live_env):
    c: httpx.AsyncClient = pg_live_env["client"]
    mcp_hdr = pg_live_env["mcp_hdr"]
    sub_id = pg_live_env["sub_id"]
    db = pg_live_env["db"]

    phone = _LiveProtocolWsPhone(pg_live_env["ws_url"], "dev-pg-real-01", pg_live_env["real_tok"], _real_caps())
    phone.contacts["wxid_zhangwei_a"] = ("张伟", "wxid_zhangwei_a")
    phone.contacts["wxid_zhangwei_b"] = ("张伟", "wxid_zhangwei_b")
    await phone.connect()
    try:
        ctv_a = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_live",
                    "stable_contact_id": "wxid_zhangwei_a",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "张伟",
                    "source_proof": "a11y_contact_profile",
                    "dedupe_key": "ctv_zw_a",
                },
                req_id="ctv_zw_a",
            )
        )["result"]
        ctv_b = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_live",
                    "stable_contact_id": "wxid_zhangwei_b",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "张伟",
                    "source_proof": "a11y_contact_profile",
                    "dedupe_key": "ctv_zw_b",
                },
                req_id="ctv_zw_b",
            )
        )["result"]
        assert ctv_a["ok"] is True and ctv_b["ok"] is True

        async with db.session_factory() as session:
            zw_rows = list(
                (
                    await session.execute(
                        select(WeChatCsCustomer).where(
                            WeChatCsCustomer.subscription_id == sub_id,
                            WeChatCsCustomer.customer_name == "张伟",
                        )
                    )
                ).scalars().all()
            )
        assert len(zw_rows) == 2
        assert {r.stable_contact_id for r in zw_rows} == {"wxid_zhangwei_a", "wxid_zhangwei_b"}

        live_a = (
            await phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": ctv_a["binding_version"],
                    "verified_wechat_id": "wxid_cs_live",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_zhangwei_a",
                    "role": "customer",
                    "observed_header_title": "张伟",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "zw_a_msg_1",
                    "content_text": "我是客户A，咨询A订单",
                    "occurred_at": "2026-12-21T01:25:00Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "zw_a_msg_1",
                    "contact_verification_id": ctv_a["contact_verification_id"],
                },
                req_id="live_zw_a",
                method="event.pushEventWithAck",
            )
        )["result"]
        live_b = (
            await phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": ctv_b["binding_version"],
                    "verified_wechat_id": "wxid_cs_live",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_zhangwei_b",
                    "role": "customer",
                    "observed_header_title": "张伟",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "zw_b_msg_1",
                    "content_text": "我是客户B，咨询B订单",
                    "occurred_at": "2026-12-21T01:25:10Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "zw_b_msg_1",
                    "contact_verification_id": ctv_b["contact_verification_id"],
                },
                req_id="live_zw_b",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert live_a["ok"] is True and live_b["ok"] is True
        assert live_a["customer_id"] != live_b["customer_id"]

        amb_send = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "send_zw_amb_1",
                    "customer_name": "张伟",
                    "reply_text": "同名无ref禁止发送",
                },
            )
        ).json()
        assert amb_send["ok"] is False
        assert amb_send["error_code"] == "AMBIGUOUS_CUSTOMER"
        assert phone.sent_records == []

        miss_ref = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "send_zw_miss_1",
                    "customer_ref": "stable:wxid_unknown_ref",
                    "customer_name": "张伟",
                    "reply_text": "未知ref禁止回退同名发送",
                },
            )
        ).json()
        assert miss_ref["ok"] is False
        assert miss_ref["error_code"] == "STABLE_CONTACT_UNVERIFIED"

        mismatch_name = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "send_zw_mismatch_1",
                    "customer_ref": "stable:wxid_zhangwei_a",
                    "customer_name": "李四",
                    "reply_text": "名称不符禁止发送",
                },
            )
        ).json()
        assert mismatch_name["ok"] is False
        assert mismatch_name["error_code"] == "CUSTOMER_TARGET_MISMATCH"
        assert phone.sent_records == []

        send_a = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "send_zw_a_1",
                    "customer_ref": "stable:wxid_zhangwei_a",
                    "reply_text": "给客户A的专属回复",
                },
            )
        ).json()
        assert send_a["ok"] is True
        assert send_a["outbound"]["status"] == "ui_displayed"

        send_b = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "send_zw_b_1",
                    "customer_ref": "stable:wxid_zhangwei_b",
                    "customer_name": "张伟",
                    "reply_text": "给客户B的专属回复",
                },
            )
        ).json()
        assert send_b["ok"] is True
        assert send_b["outbound"]["status"] == "ui_displayed"

        assert ("张伟", "wxid_zhangwei_a", "给客户A的专属回复") in phone.sent_records
        assert ("张伟", "wxid_zhangwei_b", "给客户B的专属回复") in phone.sent_records
        assert ("张伟", "wxid_zhangwei_b", "给客户A的专属回复") not in phone.sent_records
        assert ("张伟", "wxid_zhangwei_a", "给客户B的专属回复") not in phone.sent_records
    finally:
        await phone.close()


@pytest.mark.asyncio
async def test_wechat_chat_live_operator_commands_ordered_no_deadlock_pg(pg_live_env):
    c: httpx.AsyncClient = pg_live_env["client"]
    hdr = pg_live_env["hdr"]
    mcp_hdr = pg_live_env["mcp_hdr"]
    sub_id = pg_live_env["sub_id"]
    db = pg_live_env["db"]

    await c.put(
        "/api/v1/services/wechat-cs/operator-relay/config",
        headers=hdr,
        json={"subscription_id": sub_id, "enabled": True, "allow_simulated_identity": False},
    )

    phone = _LiveProtocolWsPhone(pg_live_env["ws_url"], "dev-pg-real-01", pg_live_env["real_tok"], _real_caps())
    phone.contacts["wxid_wang_mgr"] = ("王经理", "wxid_wang_mgr")
    phone.contacts["wxid_lin_vip"] = ("林女士", "wxid_lin_vip")
    await phone.connect()
    try:
        pair = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/pairings",
                headers=mcp_hdr,
                json={"subscription_id": sub_id, "expected_operator_display_name": "王经理"},
            )
        ).json()
        pairing_code = pair["pairing_code"]
        pairing_id = pair["pairing"]["id"]

        mgr_pair_ctv = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "manager",
                    "clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_live",
                    "stable_contact_id": "wxid_wang_mgr",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "王经理",
                    "pairing_code": pairing_code,
                    "source_proof": "a11y_contact_profile",
                    "dedupe_key": "ctv_mgr_pair_1",
                },
                req_id="ctv_mgr_pair_1",
            )
        )["result"]
        assert mgr_pair_ctv["ok"] is True

        tn = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/notices",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "kind": "binding_test_notice",
                    "text": "配对核验测试提醒，无客户数据",
                    "client_request_id": "tn_live_1",
                },
            )
        ).json()
        assert tn["ok"] is True

        conf = (
            await c.post(
                f"/api/v1/services/wechat-cs/operator-relay/pairings/{pairing_id}/confirm",
                headers=mcp_hdr,
                json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
            )
        ).json()
        assert conf["ok"] is True
        cur_bv = conf["binding_version"]

        cust_ctv = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_live",
                    "stable_contact_id": "wxid_lin_vip",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "林女士",
                    "source_proof": "a11y_contact_profile",
                    "dedupe_key": "ctv_lin_live_1",
                },
                req_id="ctv_lin_live_1",
            )
        )["result"]
        assert cust_ctv["ok"] is True
        assert cust_ctv["binding_version"] == cur_bv

        op_ctv = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "operator",
                    "clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_live",
                    "stable_contact_id": "wxid_wang_mgr",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "王经理",
                    "source_proof": "a11y_contact_profile",
                    "dedupe_key": "ctv_mgr_live_1",
                },
                req_id="ctv_mgr_live_1",
            )
        )["result"]
        assert op_ctv["ok"] is True
        assert op_ctv["binding_version"] == cur_bv

        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            await issue_relay_handle(
                session,
                sub=sub,
                customer_ref="stable:wxid_lin_vip",
                round_seq_hint=37,
            )
            await session.commit()

        phone.rpc_delay_sec = 0.05
        tk_ack = (
            await phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": cur_bv,
                    "verified_wechat_id": "wxid_cs_live",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_wang_mgr",
                    "role": "operator",
                    "observed_header_title": "王经理",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "op_live_tk_1",
                    "content_text": "接管 037",
                    "occurred_at": "2026-12-21T01:30:00Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "op_live_tk_1",
                    "contact_verification_id": op_ctv["contact_verification_id"],
                },
                req_id="op_live_tk_1",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert tk_ack["ok"] is True
        assert tk_ack["accepted"] is True
        assert tk_ack["command_kind"] == "takeover"

        cust_fut = await phone.send_event_no_wait(
            "WECHAT_CHAT_LIVE",
            {
                "subscription_id": sub_id,
                "binding_version": cur_bv,
                "verified_wechat_id": "wxid_cs_live",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "stable_contact_id_verified": True,
                "identity_confidence": "verified_device",
                "stable_contact_id": "wxid_lin_vip",
                "role": "customer",
                "observed_header_title": "林女士",
                "source_proof": "a11y_verified_live_chat",
                "source_msg_id": "lin_live_during_tk_1",
                "content_text": "请问顺丰单号是多少？",
                "occurred_at": "2026-12-21T01:30:05Z",
                "direction": "inbound",
                "is_group": False,
                "dedupe_key": "lin_live_during_tk_1",
                "contact_verification_id": cust_ctv["contact_verification_id"],
            },
            req_id="lin_live_during_tk_1",
        )
        rep_fut = await phone.send_event_no_wait(
            "WECHAT_CHAT_LIVE",
            {
                "subscription_id": sub_id,
                "binding_version": cur_bv,
                "verified_wechat_id": "wxid_cs_live",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "stable_contact_id_verified": True,
                "identity_confidence": "verified_device",
                "stable_contact_id": "wxid_wang_mgr",
                "role": "operator",
                "observed_header_title": "王经理",
                "source_proof": "a11y_verified_live_chat",
                "source_msg_id": "op_live_rep_1",
                "content_text": "回 037 SF1234567890，已加急发出。",
                "occurred_at": "2026-12-21T01:30:06Z",
                "direction": "inbound",
                "is_group": False,
                "dedupe_key": "op_live_rep_1",
                "contact_verification_id": op_ctv["contact_verification_id"],
            },
            req_id="op_live_rep_1",
        )
        rel_fut = await phone.send_event_no_wait(
            "WECHAT_CHAT_LIVE",
            {
                "subscription_id": sub_id,
                "binding_version": cur_bv,
                "verified_wechat_id": "wxid_cs_live",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "stable_contact_id_verified": True,
                "identity_confidence": "verified_device",
                "stable_contact_id": "wxid_wang_mgr",
                "role": "operator",
                "observed_header_title": "王经理",
                "source_proof": "a11y_verified_live_chat",
                "source_msg_id": "op_live_rel_1",
                "content_text": "交还 037",
                "occurred_at": "2026-12-21T01:30:07Z",
                "direction": "inbound",
                "is_group": False,
                "dedupe_key": "op_live_rel_1",
                "contact_verification_id": op_ctv["contact_verification_id"],
            },
            req_id="op_live_rel_1",
        )

        cust_ack, rep_ack, rel_ack = await asyncio.wait_for(
            asyncio.gather(cust_fut, rep_fut, rel_fut),
            timeout=30.0,
        )
        assert cust_ack["result"]["ok"] is True and cust_ack["result"]["accepted"] is True
        assert rep_ack["result"]["ok"] is True and rep_ack["result"]["accepted"] is True
        assert rel_ack["result"]["ok"] is True and rel_ack["result"]["accepted"] is True

        for _ in range(100):
            await asyncio.sleep(0.1)
            if any(rec[0] == "王经理" and "已交还客户" in rec[2] for rec in phone.sent_records):
                break

        assert any(rec[0] == "王经理" and rec[1] == "wxid_wang_mgr" and "已接管客户" in rec[2] for rec in phone.sent_records)
        assert any(rec[0] == "王经理" and rec[1] == "wxid_wang_mgr" and "请问顺丰单号是多少？" in rec[2] for rec in phone.sent_records)
        assert ("林女士", "wxid_lin_vip", "SF1234567890，已加急发出。") in phone.sent_records
        assert any(rec[0] == "王经理" and rec[1] == "wxid_wang_mgr" and "已交还客户" in rec[2] for rec in phone.sent_records)

        dup_rel_ack = (
            await phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": cur_bv,
                    "verified_wechat_id": "wxid_cs_live",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_wang_mgr",
                    "role": "operator",
                    "observed_header_title": "王经理",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "op_live_rel_1",
                    "content_text": "交还 037",
                    "occurred_at": "2026-12-21T01:30:07Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "op_live_rel_1",
                    "contact_verification_id": op_ctv["contact_verification_id"],
                },
                req_id="op_live_rel_dup",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert dup_rel_ack["ok"] is True
        assert dup_rel_ack["accepted"] is True
        assert dup_rel_ack["deduplicated"] is True

        async with db.session_factory() as session:
            mgr_cust = (
                await session.execute(
                    select(WeChatCsCustomer).where(
                        WeChatCsCustomer.subscription_id == sub_id,
                        WeChatCsCustomer.customer_name == "王经理",
                    )
                )
            ).scalar_one_or_none()
            assert mgr_cust is None
            mgr_inbounds = (
                await session.execute(
                    select(WeChatCsInboundEvent).where(
                        WeChatCsInboundEvent.subscription_id == sub_id,
                        WeChatCsInboundEvent.event_type == "inbound_message",
                        WeChatCsInboundEvent.customer_name == "王经理",
                    )
                )
            ).scalars().all()
            assert mgr_inbounds == []
            lin_row = (
                await session.execute(
                    select(WeChatCsCustomer).where(
                        WeChatCsCustomer.subscription_id == sub_id,
                        WeChatCsCustomer.stable_contact_id == "wxid_lin_vip",
                    )
                )
            ).scalar_one()
            assert lin_row.human_takeover is False
            op_cmds = (
                await session.execute(
                    select(WeChatCsOperatorCommand).where(
                        WeChatCsOperatorCommand.subscription_id == sub_id,
                        WeChatCsOperatorCommand.command_kind == "reply",
                    )
                )
            ).scalars().all()
            assert len(op_cmds) == 1
            assert op_cmds[0].status == "ui_displayed"

        after_rel = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "send_after_rel_1",
                    "customer_ref": "stable:wxid_lin_vip",
                    "reply_text": "交还后智能体恢复发送",
                },
            )
        ).json()
        assert after_rel["ok"] is True
        assert after_rel["outbound"]["status"] == "ui_displayed"
    finally:
        await phone.close()
