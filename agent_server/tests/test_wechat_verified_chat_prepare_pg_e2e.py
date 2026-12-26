from __future__ import annotations

import asyncio
from datetime import datetime, timedelta, timezone
import json
import logging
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
    WeChatCsOperatorMessage,
    WeChatCsOutboundMessage,
)
from app.gateway.ws_hub import DeviceWsHub, MAX_SUPERSEDED_CONTACT_VERIFICATIONS_PER_DEVICE
from app.main import create_app
from app.services.wechat_cs_channel import execute_idempotent_outbound_send
from app.services.wechat_operator_relay import issue_relay_handle, send_operator_receipt
from app.services.wechat_ui_locator import device_exec_lock
from app.services.wechat_verified_chat_prepare import (
    VERIFIED_CHAT_PREPARE_CAPABILITY,
    prepare_verified_private_chat,
    verify_hub_contact_credential,
    verify_prepared_chat_snapshot,
)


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


def _legacy_real_caps() -> list[str]:
    return [
        "intent",
        "a11y",
        "wechat_clone_isolation",
        "wechat_in_app_account_check",
        "wechat_stable_contact_id",
        "wechat_contact_profile_verify",
        "wechat_a11y_chat_backfill",
    ]


def _prepare_caps() -> list[str]:
    return [*_legacy_real_caps(), VERIFIED_CHAT_PREPARE_CAPABILITY]


class _SimulatedVerifiedChatWsPhone:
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
        self.action_exec_calls: list[dict[str, Any]] = []
        self.prepare_calls: list[dict[str, Any]] = []
        self.sent_records: list[tuple[str, str, str]] = []
        self.last_typed = ""
        self.chat_inputs: dict[tuple[str, str], str] = {}
        self.active_chat_title = ""
        self.active_verified_stable_id = ""
        self.active_role = ""
        self.contacts: dict[str, tuple[str, str]] = {}
        self.logged_in_wechat_id = "wxid_cs_prep"
        self.active_clone_slot = "primary"
        self.rpc_delay_sec = 0.0
        self.prepare_mode = "ok"
        self.prepare_error_code = "CONTACT_SWITCH_ABORTED"
        self.override_prepare_ctv_id = ""
        self.snapshot_override: dict[str, Any] | None = None
        self._prep_seq = 0
        self._pending_search_query = ""

    async def connect(self) -> dict[str, Any]:
        self.ws = await websockets.connect(
            f"{self.ws_url}?device_id={self.device_id}",
            additional_headers={"Authorization": f"Bearer {self.token}"},
        )
        self._task = asyncio.create_task(self._recv_loop())
        methods = ["action.exec", "observe.snapshot"]
        if VERIFIED_CHAT_PREPARE_CAPABILITY in self.capabilities:
            methods.append("wechat.preparePrivateChat")
        return await self._call(
            "device.register",
            {
                "device_id": self.device_id,
                "device_type": "phone",
                "model": "SimulatedVerifiedPhone",
                "android_api": 36,
                "capabilities": self.capabilities,
                "supported_methods": methods,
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
        assert self.ws is not None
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
        assert self.ws is not None
        await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "method": method, "params": params}))
        return await asyncio.wait_for(fut, timeout=15.0)

    def _obs(self, nodes: list[dict[str, Any]]) -> dict[str, Any]:
        base = {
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
        if self.active_role:
            base["role"] = self.active_role
        return base

    async def _handle_rpc(self, frame: dict[str, Any]) -> None:
        assert self.ws is not None
        rid = frame.get("id")
        method = frame.get("method")
        if self.rpc_delay_sec > 0:
            await asyncio.sleep(self.rpc_delay_sec)

        if method == "wechat.preparePrivateChat":
            params = dict(frame.get("params") or {})
            self.prepare_calls.append(params)
            if self.prepare_mode == "fail":
                await self.ws.send(
                    json.dumps(
                        {
                            "jsonrpc": "2.0",
                            "id": rid,
                            "result": {"ok": False, "error_code": self.prepare_error_code},
                        }
                    )
                )
                return
            if self.prepare_mode == "missing_ctv":
                await self.ws.send(
                    json.dumps(
                        {
                            "jsonrpc": "2.0",
                            "id": rid,
                            "result": {"ok": True, "contact_verification_id": ""},
                        }
                    )
                )
                return
            if self.prepare_mode == "return_override_ctv":
                await self.ws.send(
                    json.dumps(
                        {
                            "jsonrpc": "2.0",
                            "id": rid,
                            "result": {"ok": True, "contact_verification_id": self.override_prepare_ctv_id},
                        }
                    )
                )
                return
            if self.prepare_mode == "rpc_error":
                await self.ws.send(
                    json.dumps(
                        {
                            "jsonrpc": "2.0",
                            "id": rid,
                            "error": {"code": -32000, "message": "prepare failed"},
                        }
                    )
                )
                return

            self._prep_seq += 1
            ctv_role = str(params.get("role") or "")
            ctv_stable = str(params.get("stable_contact_id") or "")
            ctv_name = str(params.get("display_name") or "")
            if self.prepare_mode == "wrong_role_ctv":
                ctv_role = "customer" if ctv_role == "operator" else "operator"
                if ctv_stable in self.contacts:
                    pass
            ctv_ack = await self.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": ctv_role,
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": str(params.get("verified_wechat_id") or self.logged_in_wechat_id),
                    "stable_contact_id": ctv_stable,
                    "stable_contact_id_verified": True,
                    "contact_display_name": ctv_name,
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "identity_confidence": "verified_device",
                    "dedupe_key": f"prep_{self._prep_seq}_{ctv_role}_{ctv_stable}",
                },
                req_id=f"prep_ctv_{self._prep_seq}",
            )
            ctv_res = ctv_ack.get("result") or {}
            if not ctv_res.get("ok"):
                await self.ws.send(
                    json.dumps(
                        {
                            "jsonrpc": "2.0",
                            "id": rid,
                            "result": {
                                "ok": False,
                                "error_code": str(ctv_res.get("error_code") or "PREPARE_VERIFY_REJECTED"),
                            },
                        }
                    )
                )
                return
            self.active_chat_title = str(params.get("display_name") or "")
            self.active_verified_stable_id = str(params.get("stable_contact_id") or "")
            self.active_role = str(params.get("role") or "")
            self.stage = "chat"
            ctv_id_out = self.override_prepare_ctv_id or str(ctv_res.get("contact_verification_id") or "")
            await self.ws.send(
                json.dumps(
                    {
                        "jsonrpc": "2.0",
                        "id": rid,
                        "result": {"ok": True, "contact_verification_id": ctv_id_out},
                    }
                )
            )
            return

        if method == "action.exec":
            params = frame.get("params") or {}
            act = params.get("action") or {}
            self.action_exec_calls.append(dict(act))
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
                    chat_key = (self.active_chat_title, self.active_verified_stable_id)
                    sent_text = self.chat_inputs.pop(chat_key, "")
                    if sent_text:
                        self.sent_records.append((self.active_chat_title, self.active_verified_stable_id, sent_text))
                    obs_nodes = [
                        _node(text="返回", desc="返回", bounds=[20, 40, 120, 110]),
                        _node(text=self.active_chat_title, bounds=[300, 40, 700, 110]),
                    ]
                    if sent_text:
                        obs_nodes.append(_node(text=sent_text, bounds=[400, 600, 950, 700]))
                    obs_nodes.extend(
                        [
                            _node(text="", hint="输入消息", cls="android.widget.EditText", bounds=[120, 880, 760, 960]),
                            _node(text="发送", cls="android.widget.Button", bounds=[800, 880, 960, 960]),
                        ]
                    )
                    obs = self._obs(obs_nodes)
                    await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True, "observation": obs}}))
                else:
                    await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True}}))
        elif method == "observe.snapshot":
            if self.snapshot_override is not None:
                obs = dict(self.snapshot_override)
                await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True, "observation": obs}}))
                return
            if self.stage == "home":
                nodes = [_node(text="微信", bounds=[60, 40, 260, 110]), _node(desc="搜索", bounds=[860, 40, 960, 110])]
            elif self.stage == "search":
                nodes = [_node(hint="搜索", cls="android.widget.EditText", bounds=[120, 60, 850, 130])]
            elif self.stage == "search_results":
                q = self._pending_search_query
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
                cur_input = self.chat_inputs.get((self.active_chat_title, self.active_verified_stable_id), "")
                nodes = [
                    _node(text="返回", desc="返回", bounds=[20, 40, 120, 110]),
                    _node(text=self.active_chat_title, bounds=[300, 40, 700, 110]),
                    _node(text=cur_input, hint="输入消息", cls="android.widget.EditText", bounds=[120, 880, 760, 960]),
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
                if method in ("action.exec", "observe.snapshot", "wechat.preparePrivateChat"):
                    t = asyncio.create_task(self._handle_rpc(frame))
                    rpc_tasks.add(t)
                    t.add_done_callback(rpc_tasks.discard)
        finally:
            for t in list(rpc_tasks):
                t.cancel()


@pytest.fixture
async def pg_verified_prepare_env():
    pytest.importorskip("asyncpg")
    initdb_bin, pg_ctl_bin = _resolve_pg_bin_pair()
    if not initdb_bin or not pg_ctl_bin:
        pytest.skip("PostgreSQL binaries not configured (set TOUCHLINK_TEST_PG_BIN_DIR or add initdb/pg_ctl to PATH)")

    tmpdir = Path(tempfile.mkdtemp(prefix="tl-pg-prep-"))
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

    app = create_app(
        database_url=settings.database_url,
        redis_url="",
        bootstrap_demo=True,
        start_background_loops=False,
    )
    port = _free_port()
    config = uvicorn.Config(app, host="127.0.0.1", port=port, workers=1, log_level="warning")
    server = uvicorn.Server(config)
    srv_task = asyncio.create_task(server.serve())
    while not server.started:
        await asyncio.sleep(0.05)

    try:
        async with httpx.AsyncClient(base_url=f"http://127.0.0.1:{port}", timeout=20.0) as client:
            login = await client.post("/api/v1/auth/dev-login", json={"username": "prep_pg_boss", "role": "user"})
            assert login.status_code == 200
            token = login.json()["access_token"]
            hdr = {"Authorization": f"Bearer {token}"}
            user_id = login.json()["user"]["id"]
            tenant_id = login.json()["user"]["tenant_id"]

            prep_tok = "tok_pg_prep_01"
            old_tok = "tok_pg_old_02"
            async with app.state.db.session_factory() as session:
                session.add(
                    Device(
                        id="dev-pg-prep-01",
                        tenant_id=tenant_id,
                        pool_name="standard",
                        owner_user_id=user_id,
                        token_hash=hash_secret(prep_tok),
                        device_type="phone",
                        status="offline",
                    )
                )
                session.add(
                    Device(
                        id="dev-pg-old-02",
                        tenant_id=tenant_id,
                        pool_name="standard",
                        owner_user_id=user_id,
                        token_hash=hash_secret(old_tok),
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
                    "bound_device_id": "dev-pg-prep-01",
                    "wechat_account_name": "客服主号A",
                    "wechat_id": "wxid_cs_prep",
                    "wechat_clone_slot": "primary",
                    "mode": "hybrid",
                    "auto_reply_enabled": False,
                    "strict_stable_contact_outbound": True,
                },
            )
            await client.put(
                "/api/v1/services/wechat-cs/operator-relay/config",
                headers=hdr,
                json={"subscription_id": sub_id, "enabled": True, "allow_simulated_identity": False},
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
                "prep_tok": prep_tok,
                "old_tok": old_tok,
            }
    finally:
        server.should_exit = True
        await srv_task
        settings.database_url = orig_db_url
        settings.bootstrap_demo_data = orig_boot
        settings.llm_api_key = orig_llm
        subprocess.run([pg_ctl_bin, "-D", str(pgdata), "stop", "-m", "immediate"], capture_output=True)
        shutil.rmtree(tmpdir, ignore_errors=True)


async def _pair_and_confirm_operator(
    c: httpx.AsyncClient,
    mcp_hdr: dict[str, str],
    sub_id: str,
    phone: _SimulatedVerifiedChatWsPhone,
) -> tuple[int, str]:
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
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_prep",
                "stable_contact_id": "wxid_wang_mgr",
                "stable_contact_id_verified": True,
                "contact_display_name": "王经理",
                "pairing_code": pairing_code,
                "source_proof": "a11y_contact_profile",
                "capture_consent_mode": "a11y_visible",
                "dedupe_key": f"ctv_mgr_pair_{pairing_id}",
            },
            req_id=f"ctv_mgr_pair_{pairing_id}",
        )
    )["result"]
    assert mgr_pair_ctv["ok"] is True

    prep_calls_before = len(phone.prepare_calls)
    tn = (
        await c.post(
            "/api/v1/services/wechat-cs/operator-relay/notices",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "kind": "binding_test_notice",
                "text": "配对核验测试提醒，无客户数据",
                "client_request_id": f"tn_prep_{pairing_id}",
            },
        )
    ).json()
    assert tn["ok"] is True
    assert tn["delivery_status"] == "ui_displayed"
    assert len(phone.prepare_calls) == prep_calls_before

    conf = (
        await c.post(
            f"/api/v1/services/wechat-cs/operator-relay/pairings/{pairing_id}/confirm",
            headers=mcp_hdr,
            json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
        )
    ).json()
    assert conf["ok"] is True

    op_ctv = (
        await phone.push_event(
            "WECHAT_CONTACT_VERIFIED",
            {
                "role": "operator",
                "clone_slot": "primary",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_prep",
                "stable_contact_id": "wxid_wang_mgr",
                "stable_contact_id_verified": True,
                "contact_display_name": "王经理",
                "source_proof": "a11y_contact_profile",
                "capture_consent_mode": "a11y_visible",
                "dedupe_key": f"ctv_mgr_bound_{pairing_id}",
            },
            req_id=f"ctv_mgr_bound_{pairing_id}",
        )
    )["result"]
    assert op_ctv["ok"] is True
    return int(conf["binding_version"]), str(op_ctv["contact_verification_id"])


@pytest.mark.asyncio
async def test_verified_chat_prepare_role_switch_and_ws_order_pg(pg_verified_prepare_env, caplog):
    c: httpx.AsyncClient = pg_verified_prepare_env["client"]
    mcp_hdr = pg_verified_prepare_env["mcp_hdr"]
    sub_id = pg_verified_prepare_env["sub_id"]
    db = pg_verified_prepare_env["db"]
    ws_hub = pg_verified_prepare_env["ws_hub"]

    phone = _SimulatedVerifiedChatWsPhone(
        pg_verified_prepare_env["ws_url"],
        "dev-pg-prep-01",
        pg_verified_prepare_env["prep_tok"],
        _prepare_caps(),
    )
    phone.contacts["wxid_wang_mgr"] = ("王经理", "wxid_wang_mgr")
    phone.contacts["wxid_lin_cust"] = ("林女士", "wxid_lin_cust")
    phone.contacts["wxid_zhou_cust"] = ("周先生", "wxid_zhou_cust")

    caplog.set_level(logging.INFO)
    await phone.connect()
    try:
        cur_bv, op_ctv_id = await _pair_and_confirm_operator(c, mcp_hdr, sub_id, phone)

        cust_lin_ctv = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_prep",
                    "stable_contact_id": "wxid_lin_cust",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "林女士",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_lin_init",
                },
                req_id="ctv_lin_init",
            )
        )["result"]
        assert cust_lin_ctv["ok"] is True

        cust_zhou_ctv = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_prep",
                    "stable_contact_id": "wxid_zhou_cust",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "周先生",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_zhou_init",
                },
                req_id="ctv_zhou_init",
            )
        )["result"]
        assert cust_zhou_ctv["ok"] is True

        phone.search_queries.clear()
        phone.prepare_calls.clear()

        secret_body_a = "SECRET_CHAT_ALPHA_TOKEN_991 /var/private/secret_path.txt"
        send_a = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "customer_ref": "stable:wxid_lin_cust",
                    "reply_text": secret_body_a,
                    "client_request_id": "prep_send_a_1",
                    "expected_binding_version": cur_bv,
                },
            )
        ).json()
        assert send_a["ok"] is True
        assert send_a["outbound"]["status"] == "ui_displayed"
        assert send_a["outbound"]["verification"]["prepare_private_chat"] is True
        assert len(phone.prepare_calls) == 1
        assert phone.prepare_calls[0] == {
            "subscription_id": sub_id,
            "binding_version": cur_bv,
            "verified_wechat_id": "wxid_cs_prep",
            "stable_contact_id": "wxid_lin_cust",
            "display_name": "林女士",
            "role": "customer",
        }
        assert type(phone.prepare_calls[0]["binding_version"]) is int
        assert phone.search_queries == []

        send_b = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "customer_ref": "stable:wxid_zhou_cust",
                    "reply_text": "周先生您好，请查收报价。",
                    "client_request_id": "prep_send_b_1",
                    "expected_binding_version": cur_bv,
                },
            )
        ).json()
        assert send_b["ok"] is True
        assert send_b["outbound"]["status"] == "ui_displayed"
        assert len(phone.prepare_calls) == 2
        assert phone.prepare_calls[1]["stable_contact_id"] == "wxid_zhou_cust"
        assert phone.prepare_calls[1]["role"] == "customer"

        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            assert sub is not None
            await issue_relay_handle(
                session,
                sub=sub,
                customer_ref="stable:wxid_lin_cust",
                round_seq_hint=37,
            )
            await session.commit()

        phone.rpc_delay_sec = 0.03
        tk_ack = (
            await phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": cur_bv,
                    "verified_wechat_id": "wxid_cs_prep",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_wang_mgr",
                    "role": "operator",
                    "observed_header_title": "王经理",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "op_prep_tk_1",
                    "content_text": "接管 037",
                    "occurred_at": "2026-12-21T02:00:00Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "op_prep_tk_1",
                    "contact_verification_id": op_ctv_id,
                },
                req_id="op_prep_tk_1",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert tk_ack["ok"] is True and tk_ack["command_kind"] == "takeover"

        cust_fut = await phone.send_event_no_wait(
            "WECHAT_CHAT_LIVE",
            {
                "subscription_id": sub_id,
                "binding_version": cur_bv,
                "verified_wechat_id": "wxid_cs_prep",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "stable_contact_id_verified": True,
                "identity_confidence": "verified_device",
                "stable_contact_id": "wxid_lin_cust",
                "role": "customer",
                "observed_header_title": "林女士",
                "source_proof": "a11y_verified_live_chat",
                "source_msg_id": "lin_prep_in_1",
                "content_text": "SECRET_CUSTOMER_MSG_772",
                "occurred_at": "2026-12-21T02:00:05Z",
                "direction": "inbound",
                "is_group": False,
                "dedupe_key": "lin_prep_in_1",
                "contact_verification_id": cust_lin_ctv["contact_verification_id"],
            },
            req_id="lin_prep_in_1",
        )
        rep_fut = await phone.send_event_no_wait(
            "WECHAT_CHAT_LIVE",
            {
                "subscription_id": sub_id,
                "binding_version": cur_bv,
                "verified_wechat_id": "wxid_cs_prep",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "stable_contact_id_verified": True,
                "identity_confidence": "verified_device",
                "stable_contact_id": "wxid_wang_mgr",
                "role": "operator",
                "observed_header_title": "王经理",
                "source_proof": "a11y_verified_live_chat",
                "source_msg_id": "op_prep_rep_1",
                "content_text": "回 037 SECRET_OPERATOR_REPLY_883",
                "occurred_at": "2026-12-21T02:00:06Z",
                "direction": "inbound",
                "is_group": False,
                "dedupe_key": "op_prep_rep_1",
                "contact_verification_id": op_ctv_id,
            },
            req_id="op_prep_rep_1",
        )
        rel_fut = await phone.send_event_no_wait(
            "WECHAT_CHAT_LIVE",
            {
                "subscription_id": sub_id,
                "binding_version": cur_bv,
                "verified_wechat_id": "wxid_cs_prep",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "stable_contact_id_verified": True,
                "identity_confidence": "verified_device",
                "stable_contact_id": "wxid_wang_mgr",
                "role": "operator",
                "observed_header_title": "王经理",
                "source_proof": "a11y_verified_live_chat",
                "source_msg_id": "op_prep_rel_1",
                "content_text": "交还 037",
                "occurred_at": "2026-12-21T02:00:07Z",
                "direction": "inbound",
                "is_group": False,
                "dedupe_key": "op_prep_rel_1",
                "contact_verification_id": op_ctv_id,
            },
            req_id="op_prep_rel_1",
        )

        cust_ack, rep_ack, rel_ack = await asyncio.wait_for(
            asyncio.gather(cust_fut, rep_fut, rel_fut),
            timeout=30.0,
        )
        assert cust_ack["result"]["ok"] is True
        assert rep_ack["result"]["ok"] is True
        assert rel_ack["result"]["ok"] is True

        for _ in range(100):
            await asyncio.sleep(0.1)
            if any(rec[0] == "王经理" and "已交还客户" in rec[2] for rec in phone.sent_records):
                break

        assert ("林女士", "wxid_lin_cust", "SECRET_OPERATOR_REPLY_883") in phone.sent_records
        assert any(rec[0] == "王经理" and rec[1] == "wxid_wang_mgr" and "SECRET_CUSTOMER_MSG_772" in rec[2] for rec in phone.sent_records)
        assert any(rec[0] == "王经理" and rec[1] == "wxid_wang_mgr" and "已交还客户" in rec[2] for rec in phone.sent_records)
        assert phone.search_queries == []

        roles_sequence = [(p["role"], p["stable_contact_id"]) for p in phone.prepare_calls]
        assert ("customer", "wxid_lin_cust") in roles_sequence
        assert ("operator", "wxid_wang_mgr") in roles_sequence

        async with device_exec_lock.serial_hold("dev-pg-prep-01", "outer_reentrant_check"):
            ok_reent, err_reent, _, _ = await prepare_verified_private_chat(
                ws_hub,
                device_id="dev-pg-prep-01",
                subscription_id=sub_id,
                binding_version=cur_bv,
                verified_wechat_id="wxid_cs_prep",
                stable_contact_id="wxid_lin_cust",
                display_name="林女士",
                role="customer",
            )
            assert ok_reent is True and err_reent == ""

        assert "SECRET_CHAT_ALPHA_TOKEN_991" not in caplog.text
        assert "/var/private/secret_path.txt" not in caplog.text
        assert "SECRET_CUSTOMER_MSG_772" not in caplog.text
        assert "SECRET_OPERATOR_REPLY_883" not in caplog.text
        assert pg_verified_prepare_env["prep_tok"] not in caplog.text
    finally:
        await phone.close()


@pytest.mark.asyncio
async def test_verified_chat_prepare_window_mismatch_and_failures_no_input_no_fallback_pg(pg_verified_prepare_env):
    c: httpx.AsyncClient = pg_verified_prepare_env["client"]
    mcp_hdr = pg_verified_prepare_env["mcp_hdr"]
    sub_id = pg_verified_prepare_env["sub_id"]
    db = pg_verified_prepare_env["db"]
    ws_hub = pg_verified_prepare_env["ws_hub"]

    phone = _SimulatedVerifiedChatWsPhone(
        pg_verified_prepare_env["ws_url"],
        "dev-pg-prep-01",
        pg_verified_prepare_env["prep_tok"],
        _prepare_caps(),
    )
    phone.contacts["wxid_wang_mgr"] = ("王经理", "wxid_wang_mgr")
    phone.contacts["wxid_lin_cust"] = ("林女士", "wxid_lin_cust")

    await phone.connect()
    try:
        cur_bv, op_ctv_id = await _pair_and_confirm_operator(c, mcp_hdr, sub_id, phone)

        lin_ctv = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_prep",
                    "stable_contact_id": "wxid_lin_cust",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "林女士",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_lin_mismatch",
                },
                req_id="ctv_lin_mismatch",
            )
        )["result"]
        assert lin_ctv["ok"] is True

        zhou_ctv = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_prep",
                    "stable_contact_id": "wxid_zhou_cust",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "周先生",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_zhou_mismatch",
                },
                req_id="ctv_zhou_mismatch",
            )
        )["result"]
        assert zhou_ctv["ok"] is True

        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            assert sub is not None
            cust = (
                await session.execute(
                    select(WeChatCsCustomer).where(
                        WeChatCsCustomer.subscription_id == sub_id,
                        WeChatCsCustomer.stable_contact_id == "wxid_lin_cust",
                    )
                )
            ).scalar_one()

        cases = [
            (
                "title_mismatch",
                {
                    "pkg": "com.tencent.mm",
                    "active_clone_slot": "primary",
                    "logged_in_wechat_id": "wxid_cs_prep",
                    "stable_contact_id_verified": True,
                    "verified_stable_contact_id": "wxid_lin_cust",
                    "role": "customer",
                    "nodes": [
                        _node(text="返回", desc="返回", bounds=[20, 40, 120, 110]),
                        _node(text="冒牌客户", bounds=[300, 40, 700, 110]),
                        _node(text="", hint="输入消息", cls="android.widget.EditText", bounds=[120, 880, 760, 960]),
                        _node(text="发送", cls="android.widget.Button", bounds=[800, 880, 960, 960]),
                    ],
                },
                "TITLE_MISMATCH",
            ),
            (
                "stable_mismatch",
                {
                    "pkg": "com.tencent.mm",
                    "active_clone_slot": "primary",
                    "logged_in_wechat_id": "wxid_cs_prep",
                    "stable_contact_id_verified": True,
                    "verified_stable_contact_id": "wxid_wrong_person",
                    "role": "customer",
                    "nodes": [
                        _node(text="返回", desc="返回", bounds=[20, 40, 120, 110]),
                        _node(text="林女士", bounds=[300, 40, 700, 110]),
                        _node(text="", hint="输入消息", cls="android.widget.EditText", bounds=[120, 880, 760, 960]),
                        _node(text="发送", cls="android.widget.Button", bounds=[800, 880, 960, 960]),
                    ],
                },
                "STABLE_CONTACT_MISMATCH",
            ),
            (
                "role_mismatch",
                {
                    "pkg": "com.tencent.mm",
                    "active_clone_slot": "primary",
                    "logged_in_wechat_id": "wxid_cs_prep",
                    "stable_contact_id_verified": True,
                    "verified_stable_contact_id": "wxid_lin_cust",
                    "role": "operator",
                    "nodes": [
                        _node(text="返回", desc="返回", bounds=[20, 40, 120, 110]),
                        _node(text="林女士", bounds=[300, 40, 700, 110]),
                        _node(text="", hint="输入消息", cls="android.widget.EditText", bounds=[120, 880, 760, 960]),
                        _node(text="发送", cls="android.widget.Button", bounds=[800, 880, 960, 960]),
                    ],
                },
                "CONTACT_ROLE_MISMATCH",
            ),
            (
                "clone_slot_mismatch",
                {
                    "pkg": "com.tencent.mm",
                    "active_clone_slot": "clone",
                    "logged_in_wechat_id": "wxid_cs_prep",
                    "stable_contact_id_verified": True,
                    "verified_stable_contact_id": "wxid_lin_cust",
                    "role": "customer",
                    "nodes": [
                        _node(text="返回", desc="返回", bounds=[20, 40, 120, 110]),
                        _node(text="林女士", bounds=[300, 40, 700, 110]),
                    ],
                },
                "CLONE_SLOT_MISMATCH",
            ),
        ]

        for idx, (label, snap, exp_err) in enumerate(cases):
            async with db.session_factory() as session:
                c_row = await session.get(WeChatCsCustomer, cust.id)
                assert c_row is not None
                c_row.human_takeover = False
                await session.commit()

            phone.search_queries.clear()
            phone.action_exec_calls.clear()
            phone.prepare_calls.clear()
            phone.prepare_mode = "ok"
            phone.snapshot_override = snap

            res = await execute_idempotent_outbound_send(
                db,
                ws_hub,
                sub=sub,
                customer_name="林女士",
                customer_ref="stable:wxid_lin_cust",
                reply_text=f"blocked_{label}",
                client_request_id=f"req_mismatch_{idx}",
                expected_binding_version=cur_bv,
            )
            assert res["ok"] is False
            assert res["error_code"] == exp_err
            assert res["outbound"]["status"] == "failed"
            assert len(phone.prepare_calls) == 1
            assert phone.action_exec_calls == []
            assert phone.search_queries == []

        phone.snapshot_override = None
        fresh_op_ctv = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "operator",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_prep",
                    "stable_contact_id": "wxid_wang_mgr",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "王经理",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_op_wrong_role_check",
                },
                req_id="ctv_op_wrong_role_check",
            )
        )["result"]
        assert fresh_op_ctv["ok"] is True
        phone.action_exec_calls.clear()
        phone.prepare_calls.clear()
        phone.prepare_mode = "return_override_ctv"
        phone.override_prepare_ctv_id = str(fresh_op_ctv["contact_verification_id"])
        async with db.session_factory() as session:
            c_row = await session.get(WeChatCsCustomer, cust.id)
            assert c_row is not None
            c_row.human_takeover = False
            await session.commit()

        wrong_hub_role = await execute_idempotent_outbound_send(
            db,
            ws_hub,
            sub=sub,
            customer_name="林女士",
            customer_ref="stable:wxid_lin_cust",
            reply_text="blocked_hub_role",
            client_request_id="req_wrong_hub_role",
            expected_binding_version=cur_bv,
        )
        assert wrong_hub_role["ok"] is False
        assert wrong_hub_role["error_code"] == "CONTACT_ROLE_MISMATCH"
        assert len(phone.prepare_calls) == 1
        assert phone.action_exec_calls == []
        assert phone.search_queries == []

        fresh_zhou_ctv = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_prep",
                    "stable_contact_id": "wxid_zhou_cust",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "周先生",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_zhou_wrong_stable_check",
                },
                req_id="ctv_zhou_wrong_stable_check",
            )
        )["result"]
        assert fresh_zhou_ctv["ok"] is True
        phone.action_exec_calls.clear()
        phone.prepare_calls.clear()
        phone.override_prepare_ctv_id = str(fresh_zhou_ctv["contact_verification_id"])
        wrong_hub_stable = await execute_idempotent_outbound_send(
            db,
            ws_hub,
            sub=sub,
            customer_name="林女士",
            customer_ref="stable:wxid_lin_cust",
            reply_text="blocked_hub_stable",
            client_request_id="req_wrong_hub_stable",
            expected_binding_version=cur_bv,
        )
        assert wrong_hub_stable["ok"] is False
        assert wrong_hub_stable["error_code"] == "STABLE_CONTACT_MISMATCH"
        assert len(phone.prepare_calls) == 1
        assert phone.action_exec_calls == []
        assert phone.search_queries == []

        phone.action_exec_calls.clear()
        phone.prepare_calls.clear()
        phone.prepare_mode = "rpc_error"
        phone.override_prepare_ctv_id = ""
        rpc_err_res = await execute_idempotent_outbound_send(
            db,
            ws_hub,
            sub=sub,
            customer_name="林女士",
            customer_ref="stable:wxid_lin_cust",
            reply_text="blocked_rpc_err",
            client_request_id="req_prepare_rpc_err",
            expected_binding_version=cur_bv,
        )
        assert rpc_err_res["ok"] is False
        assert rpc_err_res["error_code"] == "DEVICE_RPC_ERROR"
        assert len(phone.prepare_calls) == 1
        assert phone.action_exec_calls == []
        assert phone.search_queries == []

        phone.action_exec_calls.clear()
        phone.prepare_calls.clear()
        phone.prepare_mode = "missing_ctv"
        missing_ctv_res = await execute_idempotent_outbound_send(
            db,
            ws_hub,
            sub=sub,
            customer_name="林女士",
            customer_ref="stable:wxid_lin_cust",
            reply_text="blocked_missing_ctv",
            client_request_id="req_prepare_missing_ctv",
            expected_binding_version=cur_bv,
        )
        assert missing_ctv_res["ok"] is False
        assert missing_ctv_res["error_code"] == "CONTACT_VERIFICATION_REQUIRED"
        assert len(phone.prepare_calls) == 1
        assert phone.action_exec_calls == []
        assert phone.search_queries == []

        phone.action_exec_calls.clear()
        phone.prepare_calls.clear()
        phone.prepare_mode = "fail"
        phone.prepare_error_code = "CONTACT_SWITCH_ABORTED"
        fail_res = await execute_idempotent_outbound_send(
            db,
            ws_hub,
            sub=sub,
            customer_name="林女士",
            customer_ref="stable:wxid_lin_cust",
            reply_text="blocked_prepare_fail",
            client_request_id="req_prepare_fail",
            expected_binding_version=cur_bv,
        )
        assert fail_res["ok"] is False
        assert fail_res["error_code"] == "CONTACT_SWITCH_ABORTED"
        assert len(phone.prepare_calls) == 1
        assert phone.action_exec_calls == []
        assert phone.search_queries == []

        phone.action_exec_calls.clear()
        phone.prepare_calls.clear()
        phone.prepare_mode = "ok"
        phone.snapshot_override = {
            "pkg": "com.tencent.mm",
            "active_clone_slot": "primary",
            "logged_in_wechat_id": "wxid_cs_prep",
            "stable_contact_id_verified": True,
            "verified_stable_contact_id": "wxid_wang_mgr",
            "role": "customer",
            "nodes": [
                _node(text="返回", desc="返回", bounds=[20, 40, 120, 110]),
                _node(text="王经理", bounds=[300, 40, 700, 110]),
            ],
        }
        op_rcpt_mismatch = await send_operator_receipt(
            db,
            ws_hub,
            sub=sub,
            operator_id="op_wxid_wang_mgr",
            handle_code="037",
            text="不应发出的经理回执",
            deliver_to_device=True,
            receipt_source_msg_id="rcpt_role_mismatch_1",
            expected_binding_version=cur_bv,
            expected_device_id="dev-pg-prep-01",
        )
        assert op_rcpt_mismatch["delivery_status"] == "failed"
        assert op_rcpt_mismatch["error_code"] == "CONTACT_ROLE_MISMATCH"
        assert len(phone.prepare_calls) == 1
        assert phone.action_exec_calls == []
        assert phone.search_queries == []

        phone.action_exec_calls.clear()
        phone.prepare_calls.clear()
        phone.prepare_mode = "ok"
        phone.snapshot_override = {
            "pkg": "com.tencent.mm",
            "active_clone_slot": "primary",
            "logged_in_wechat_id": "wxid_other_cs_account",
            "stable_contact_id_verified": True,
            "verified_stable_contact_id": "wxid_lin_cust",
            "role": "customer",
            "nodes": [
                _node(text="返回", desc="返回", bounds=[20, 40, 120, 110]),
                _node(text="林女士", bounds=[300, 40, 700, 110]),
            ],
        }
        acct_switch_res = await execute_idempotent_outbound_send(
            db,
            ws_hub,
            sub=sub,
            customer_name="林女士",
            customer_ref="stable:wxid_lin_cust",
            reply_text="blocked_acct_switch",
            client_request_id="req_prepare_acct_switch",
            expected_binding_version=cur_bv,
        )
        assert acct_switch_res["ok"] is False
        assert acct_switch_res["error_code"] == "IN_APP_ACCOUNT_SWITCHED"
        assert len(phone.prepare_calls) == 1
        assert phone.action_exec_calls == []
        assert phone.search_queries == []

        phone.snapshot_override = None
        phone.override_prepare_ctv_id = ""
        sess = ws_hub.get_session("dev-pg-prep-01")
        assert sess is not None
        op_ctv_for_exp = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "operator",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_prep",
                    "stable_contact_id": "wxid_wang_mgr",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "王经理",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_op_exp_check",
                },
                req_id="ctv_op_exp_check",
            )
        )["result"]
        expired_ctv_id = op_ctv_for_exp["contact_verification_id"]
        sess.wechat_contact_verifications[expired_ctv_id]["expires_at"] = datetime.now(timezone.utc) - timedelta(seconds=5)
        phone.prepare_mode = "return_override_ctv"
        phone.override_prepare_ctv_id = expired_ctv_id
        phone.action_exec_calls.clear()
        phone.prepare_calls.clear()
        exp_res = await send_operator_receipt(
            db,
            ws_hub,
            sub=sub,
            operator_id="op_wxid_wang_mgr",
            handle_code="037",
            text="过期凭证回执",
            deliver_to_device=True,
            receipt_source_msg_id="rcpt_exp_ctv_1",
            expected_binding_version=cur_bv,
            expected_device_id="dev-pg-prep-01",
        )
        assert exp_res["delivery_status"] == "failed"
        assert exp_res["error_code"] == "CONTACT_VERIFICATION_INVALID"
        assert phone.action_exec_calls == []
        assert phone.search_queries == []
    finally:
        await phone.close()


@pytest.mark.asyncio
async def test_legacy_device_and_unverified_isolation_pg(pg_verified_prepare_env):
    c: httpx.AsyncClient = pg_verified_prepare_env["client"]
    hdr = pg_verified_prepare_env["hdr"]
    mcp_hdr = pg_verified_prepare_env["mcp_hdr"]
    sub_id = pg_verified_prepare_env["sub_id"]
    db = pg_verified_prepare_env["db"]
    ws_hub = pg_verified_prepare_env["ws_hub"]

    cfg_up = await c.put(
        "/api/v1/services/wechat-cs/config",
        headers=hdr,
        json={
            "subscription_id": sub_id,
            "bound_device_id": "dev-pg-old-02",
            "wechat_account_name": "客服主号旧机",
            "wechat_id": "wxid_cs_prep",
            "wechat_clone_slot": "primary",
            "mode": "hybrid",
            "auto_reply_enabled": False,
            "strict_stable_contact_outbound": True,
        },
    )
    assert cfg_up.status_code == 200

    old_phone = _SimulatedVerifiedChatWsPhone(
        pg_verified_prepare_env["ws_url"],
        "dev-pg-old-02",
        pg_verified_prepare_env["old_tok"],
        _legacy_real_caps(),
    )
    old_phone.contacts["wxid_wang_mgr"] = ("王经理", "wxid_wang_mgr")
    old_phone.contacts["wxid_zhao_cust"] = ("赵女士", "wxid_zhao_cust")
    await old_phone.connect()
    try:
        unpaired_op_ctv = (
            await old_phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "operator",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_prep",
                    "stable_contact_id": "wxid_wang_mgr",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "王经理",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_unpaired_op",
                },
                req_id="ctv_unpaired_op",
            )
        )["result"]
        assert unpaired_op_ctv["ok"] is False
        assert unpaired_op_ctv["error_code"] == "PAIRING_CODE_MISSING"

        cur_bv, _ = await _pair_and_confirm_operator(c, mcp_hdr, sub_id, old_phone)

        zhao_ctv = (
            await old_phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_prep",
                    "stable_contact_id": "wxid_zhao_cust",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "赵女士",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_zhao_old",
                },
                req_id="ctv_zhao_old",
            )
        )["result"]
        assert zhao_ctv["ok"] is True

        old_phone.search_queries.clear()
        old_phone.prepare_calls.clear()
        legacy_send = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "customer_ref": "stable:wxid_zhao_cust",
                    "reply_text": "旧设备兼容发送成功",
                    "client_request_id": "legacy_old_send_1",
                    "expected_binding_version": cur_bv,
                },
            )
        ).json()
        assert legacy_send["ok"] is True
        assert legacy_send["outbound"]["status"] == "ui_displayed"
        assert "prepare_private_chat" not in legacy_send["outbound"]["verification"]
        assert old_phone.prepare_calls == []
        assert "wxid_zhao_cust" in old_phone.search_queries

        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            assert sub is not None

        old_phone.search_queries.clear()
        old_phone.prepare_calls.clear()
        legacy_rcpt = await send_operator_receipt(
            db,
            ws_hub,
            sub=sub,
            operator_id="op_wxid_wang_mgr",
            handle_code="001",
            text="旧设备经理回执",
            deliver_to_device=True,
            receipt_source_msg_id="legacy_rcpt_1",
            expected_binding_version=cur_bv,
            expected_device_id="dev-pg-old-02",
        )
        assert legacy_rcpt["delivery_status"] == "ui_displayed"
        assert old_phone.prepare_calls == []
        assert "wxid_wang_mgr" in old_phone.search_queries

        unverified_send = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "customer_name": "仅通知未核验姓名",
                    "reply_text": "绝不能凭名字发出",
                    "client_request_id": "unverified_name_send_1",
                    "expected_binding_version": cur_bv,
                },
            )
        ).json()
        assert unverified_send["ok"] is False
        assert unverified_send["error_code"] == "STABLE_CONTACT_UNVERIFIED"
    finally:
        await old_phone.close()


class _DummyWs:
    async def close(self, code: int = 1000, reason: str = "") -> None:
        return None


@pytest.mark.asyncio
async def test_prepare_clears_stale_verifications_scoped_to_session_and_binding():
    hub = DeviceWsHub()
    dev_id = "dev-unit-clear-01"
    await hub.attach(dev_id, _DummyWs())
    hub.mark_registered(dev_id, capabilities=[VERIFIED_CHAT_PREPARE_CAPABILITY])

    def _seed_verifications() -> tuple[str, str, str]:
        rec_a = hub.record_wechat_contact_verification(
            dev_id,
            subscription_id="sub_1",
            binding_version=1,
            verified_wechat_id="wxid_main",
            wechat_clone_slot="primary",
            stable_contact_id="wxid_cust_a",
            contact_display_name="客户A",
            live_role="customer",
            source_proof="a11y_contact_profile",
            dedupe_key="seed_a",
        )
        rec_b = hub.record_wechat_contact_verification(
            dev_id,
            subscription_id="sub_1",
            binding_version=1,
            verified_wechat_id="wxid_main",
            wechat_clone_slot="primary",
            stable_contact_id="wxid_cust_b",
            contact_display_name="客户B",
            live_role="customer",
            source_proof="a11y_contact_profile",
            dedupe_key="seed_b",
        )
        rec_other = hub.record_wechat_contact_verification(
            dev_id,
            subscription_id="sub_2",
            binding_version=1,
            verified_wechat_id="wxid_other_sub",
            wechat_clone_slot="primary",
            stable_contact_id="wxid_cust_other",
            contact_display_name="客户Other",
            live_role="customer",
            source_proof="a11y_contact_profile",
            dedupe_key="seed_other",
        )
        assert rec_a is not None and rec_b is not None and rec_other is not None
        return rec_a["contact_verification_id"], rec_b["contact_verification_id"], rec_other["contact_verification_id"]

    ctv_a, ctv_b, _ = _seed_verifications()
    rpc_plan: dict[str, Any] = {}

    async def _fake_call_rpc(device_id: str, method: str, params: dict[str, Any] | None = None, timeout: float = 35.0, *, session=None):
        if method == "observe.snapshot":
            assert params and params["purpose"] == "verified_send_chat"
            assert params["include_tree"] is True and params["include_screenshot"] is False
        handler = rpc_plan[method]
        res = handler(params or {}, session)
        if asyncio.iscoroutine(res):
            return await res
        return res

    hub.call_rpc = _fake_call_rpc

    rpc_plan["wechat.preparePrivateChat"] = lambda _p, _s: {"ok": False, "error_code": "TITLE_MISMATCH"}
    ok, code, _, _ = await prepare_verified_private_chat(
        hub,
        device_id=dev_id,
        subscription_id="sub_1",
        binding_version=1,
        verified_wechat_id="wxid_main",
        stable_contact_id="wxid_cust_a",
        display_name="客户A",
        role="customer",
    )
    assert ok is False and code == "TITLE_MISMATCH"
    assert hub.get_wechat_login_verification(dev_id, "sub_1", binding_version=1, wechat_id="wxid_main") is not None
    assert hub.get_wechat_contact_verification(dev_id, ctv_b) is not None

    rpc_plan["wechat.preparePrivateChat"] = lambda _p, _s: {"ok": True, "contact_verification_id": ctv_b}
    ok, code, _, _ = await prepare_verified_private_chat(
        hub,
        device_id=dev_id,
        subscription_id="sub_1",
        binding_version=1,
        verified_wechat_id="wxid_main",
        stable_contact_id="wxid_cust_a",
        display_name="客户A",
        role="customer",
    )
    assert ok is False and code == "STABLE_CONTACT_MISMATCH"
    assert hub.get_wechat_login_verification(dev_id, "sub_1", binding_version=1, wechat_id="wxid_main") is not None
    assert hub.get_wechat_contact_verification(dev_id, ctv_b) is not None

    rpc_plan["wechat.preparePrivateChat"] = lambda _p, _s: {"ok": True, "contact_verification_id": ctv_a}
    rpc_plan["observe.snapshot"] = lambda _p, _s: {
        "observation": {
            "pkg": "com.tencent.mm",
            "active_clone_slot": "primary",
            "logged_in_wechat_id": "wxid_main",
            "stable_contact_id_verified": True,
            "verified_stable_contact_id": "wxid_cust_a",
            "role": "customer",
            "nodes": [_node(text="错误标题", bounds=[300, 40, 700, 110])],
        }
    }
    ok, code, _, _ = await prepare_verified_private_chat(
        hub,
        device_id=dev_id,
        subscription_id="sub_1",
        binding_version=1,
        verified_wechat_id="wxid_main",
        stable_contact_id="wxid_cust_a",
        display_name="客户A",
        role="customer",
    )
    assert ok is False and code == "TITLE_MISMATCH"
    assert hub.get_wechat_login_verification(dev_id, "sub_1", binding_version=1, wechat_id="wxid_main") is not None
    assert hub.get_wechat_contact_verification(dev_id, ctv_b) is not None
    assert hub.get_wechat_contact_verification(dev_id, ctv_a) is None

    for reject_code in ("IN_APP_ACCOUNT_SWITCHED", "CLONE_SLOT_MISMATCH", "WECHAT_LOGGED_OUT"):
        _seed_verifications()
        rpc_plan["wechat.preparePrivateChat"] = lambda _p, _s, c=reject_code: {"ok": False, "error_code": c}
        ok, code, _, _ = await prepare_verified_private_chat(
            hub,
            device_id=dev_id,
            subscription_id="sub_1",
            binding_version=1,
            verified_wechat_id="wxid_main",
            stable_contact_id="wxid_cust_a",
            display_name="客户A",
            role="customer",
        )
        assert ok is False and code == reject_code
        assert hub.get_wechat_login_verification(dev_id, "sub_1", binding_version=1, wechat_id="wxid_main") is None
        assert hub.count_active_contact_verifications(dev_id, "sub_1", binding_version=1, wechat_id="wxid_main") == 0
        assert hub.get_wechat_login_verification(dev_id, "sub_2", binding_version=1, wechat_id="wxid_other_sub") is not None

    for snap_payload, exp_code in (
        (
            {
                "pkg": "com.tencent.mm",
                "logged_in_wechat_id": "wxid_main",
                "stable_contact_id_verified": True,
                "verified_stable_contact_id": "wxid_cust_a",
                "role": "customer",
                "nodes": [_node(text="客户A", bounds=[300, 40, 700, 110])],
            },
            "ACCOUNT_SLOT_MISSING",
        ),
        (
            {
                "pkg": "com.tencent.mm",
                "active_clone_slot": "primary",
                "logged_in_wechat_id": "",
                "stable_contact_id_verified": True,
                "verified_stable_contact_id": "wxid_cust_a",
                "role": "customer",
                "nodes": [_node(text="客户A", bounds=[300, 40, 700, 110])],
            },
            "WECHAT_PRIMARY_UNVERIFIED",
        ),
    ):
        ctv_a, _, _ = _seed_verifications()
        rpc_plan["wechat.preparePrivateChat"] = lambda _p, _s, cid=ctv_a: {"ok": True, "contact_verification_id": cid}
        rpc_plan["observe.snapshot"] = lambda _p, _s, snap=snap_payload: {"observation": snap}
        ok, code, _, _ = await prepare_verified_private_chat(
            hub,
            device_id=dev_id,
            subscription_id="sub_1",
            binding_version=1,
            verified_wechat_id="wxid_main",
            stable_contact_id="wxid_cust_a",
            display_name="客户A",
            role="customer",
        )
        assert ok is False and code == exp_code
        assert hub.get_wechat_login_verification(dev_id, "sub_1", binding_version=1, wechat_id="wxid_main") is None
        assert hub.count_active_contact_verifications(dev_id, "sub_1", binding_version=1, wechat_id="wxid_main") == 0
        assert hub.get_wechat_login_verification(dev_id, "sub_2", binding_version=1, wechat_id="wxid_other_sub") is not None

    old_sess = hub.get_session(dev_id)
    assert old_sess is not None
    old_ws_id = old_sess.ws_session_id
    new_ctv_holder: dict[str, str] = {}

    async def _reconnect_during_prepare(_params: dict[str, Any], _session) -> dict[str, Any]:
        await hub.attach(dev_id, _DummyWs())
        hub.mark_registered(dev_id, capabilities=[VERIFIED_CHAT_PREPARE_CAPABILITY])
        new_ctv_a, _, _ = _seed_verifications()
        new_ctv_holder["id"] = new_ctv_a
        return {"ok": False, "error_code": "IN_APP_ACCOUNT_SWITCHED"}

    rpc_plan["wechat.preparePrivateChat"] = _reconnect_during_prepare
    ok, code, _, _ = await prepare_verified_private_chat(
        hub,
        device_id=dev_id,
        subscription_id="sub_1",
        binding_version=1,
        verified_wechat_id="wxid_main",
        stable_contact_id="wxid_cust_a",
        display_name="客户A",
        role="customer",
    )
    assert ok is False and code == "IN_APP_ACCOUNT_SWITCHED"
    assert hub.get_wechat_login_verification(dev_id, "sub_1", binding_version=1, wechat_id="wxid_main") is not None
    assert hub.get_wechat_contact_verification(dev_id, new_ctv_holder["id"]) is not None

    snap_ok, snap_code, _ = verify_prepared_chat_snapshot(
        {
            "pkg": "com.tencent.mm",
            "active_clone_slot": "primary",
            "logged_in_wechat_id": "wxid_switched",
            "stable_contact_id_verified": True,
            "verified_stable_contact_id": "wxid_cust_a",
            "role": "customer",
            "nodes": [_node(text="客户A", bounds=[300, 40, 700, 110])],
        },
        ws_hub=hub,
        device_id=dev_id,
        subscription_id="sub_1",
        binding_version=1,
        verified_wechat_id="wxid_main",
        expected_wechat_account_name="",
        stable_contact_id="wxid_cust_a",
        display_name="客户A",
        role="customer",
        contact_verification_id=new_ctv_holder["id"],
        expected_ws_session_id=old_ws_id,
        expected_session=old_sess,
    )
    assert snap_ok is False and snap_code == "IN_APP_ACCOUNT_SWITCHED"
    assert hub.get_wechat_login_verification(dev_id, "sub_1", binding_version=1, wechat_id="wxid_main") is not None
    assert hub.get_wechat_contact_verification(dev_id, new_ctv_holder["id"]) is not None


@pytest.mark.asyncio
async def test_superseded_contact_verification_keeps_original_ttl_bounds_and_scope(monkeypatch):
    import app.services.wechat_verified_chat_prepare as prepare_mod

    real_dt = datetime
    clock = {"now": real_dt(2026, 12, 21, 0, 0, 0, tzinfo=timezone.utc)}

    class _ControlledDateTimeMeta(type):
        def __instancecheck__(cls, instance):
            return isinstance(instance, real_dt)

        def __getattr__(cls, name):
            return getattr(real_dt, name)

    class _ControlledDateTime(metaclass=_ControlledDateTimeMeta):
        def __new__(cls, *args, **kwargs):
            return real_dt(*args, **kwargs)

        @staticmethod
        def now(tz=None):
            return clock["now"] if tz is None else clock["now"].astimezone(tz)

    monkeypatch.setattr(prepare_mod, "datetime", _ControlledDateTime)
    hub = DeviceWsHub(now_fn=lambda: clock["now"])
    dev_id = "dev-unit-superseded-01"
    sess = await hub.attach(dev_id, _DummyWs())
    hub.mark_registered(dev_id, capabilities=[VERIFIED_CHAT_PREPARE_CAPABILITY])

    def _rec(
        *,
        sub_id: str = "sub_1",
        bv: int = 1,
        wxid: str = "wxid_main",
        slot: str = "primary",
        contact_id: str = "wxid_cust_a",
        display_name: str = "客户A",
        live_role: str = "customer",
        proof: str = "a11y_contact_profile",
        dedupe: str = "",
        ttl_sec: int = 60,
        reuse_on_same_dedupe: bool = False,
    ) -> dict[str, Any]:
        res = hub.record_wechat_contact_verification(
            dev_id,
            subscription_id=sub_id,
            binding_version=bv,
            verified_wechat_id=wxid,
            wechat_clone_slot=slot,
            stable_contact_id=contact_id,
            contact_display_name=display_name,
            live_role=live_role,
            source_proof=proof,
            dedupe_key=dedupe,
            ttl_sec=ttl_sec,
            reuse_on_same_dedupe=reuse_on_same_dedupe,
        )
        assert res is not None
        return res

    r1 = _rec(dedupe="k1", ttl_sec=60)
    c1 = r1["contact_verification_id"]
    exp1 = r1["expires_at"]
    assert exp1 == clock["now"] + timedelta(seconds=60)

    clock["now"] += timedelta(seconds=40)
    r2 = _rec(dedupe="k2", ttl_sec=60)
    c2 = r2["contact_verification_id"]
    exp2 = r2["expires_at"]
    assert exp2 == clock["now"] + timedelta(seconds=60)

    assert hub.get_wechat_contact_verification(dev_id, c1) is None
    strict_sup_ok, strict_sup_code, _, _ = verify_hub_contact_credential(
        hub,
        device_id=dev_id,
        expected_ws_session_id=sess.ws_session_id,
        contact_verification_id=c1,
        subscription_id="sub_1",
        binding_version=1,
        verified_wechat_id="wxid_main",
        stable_contact_id="wxid_cust_a",
        display_name="客户A",
        role="customer",
    )
    assert strict_sup_ok is False and strict_sup_code == "CONTACT_VERIFICATION_INVALID"

    strict_cur_ok, strict_cur_code, _, _ = verify_hub_contact_credential(
        hub,
        device_id=dev_id,
        expected_ws_session_id=sess.ws_session_id,
        contact_verification_id=c2,
        subscription_id="sub_1",
        binding_version=1,
        verified_wechat_id="wxid_main",
        stable_contact_id="wxid_cust_a",
        display_name="客户A",
        role="customer",
    )
    assert strict_cur_ok is True and strict_cur_code == ""

    sup1 = hub.get_wechat_contact_verification(dev_id, c1, allow_superseded=True)
    assert sup1 is not None and sup1["expires_at"] == exp1

    clock["now"] += timedelta(seconds=15)
    r3 = _rec(dedupe="k3", ttl_sec=60)
    c3 = r3["contact_verification_id"]
    exp3 = r3["expires_at"]

    _rec(dedupe="k3", ttl_sec=60, reuse_on_same_dedupe=True)
    sup1_still = hub.get_wechat_contact_verification(dev_id, c1, allow_superseded=True)
    assert sup1_still is not None and sup1_still["expires_at"] == exp1

    clock["now"] = exp1
    assert hub.get_wechat_contact_verification(dev_id, c1, allow_superseded=True) is None
    assert c1 not in sess.superseded_contact_verifications
    sup2 = hub.get_wechat_contact_verification(dev_id, c2, allow_superseded=True)
    assert sup2 is not None and sup2["expires_at"] == exp2

    clock["now"] = exp2 - timedelta(seconds=10)
    r4 = _rec(dedupe="k4", ttl_sec=60)
    c4 = r4["contact_verification_id"]
    clock["now"] = exp2
    assert hub.get_wechat_contact_verification(dev_id, c2, allow_superseded=True) is None
    sup3 = hub.get_wechat_contact_verification(dev_id, c3, allow_superseded=True)
    assert sup3 is not None and sup3["expires_at"] == exp3
    clock["now"] = exp3
    assert hub.get_wechat_contact_verification(dev_id, c3, allow_superseded=True) is None
    assert hub.get_wechat_contact_verification(dev_id, c4) is not None

    exp4 = r4["expires_at"]
    clock["now"] = exp4 - timedelta(seconds=1)
    before_exp_ok, before_exp_code, _, _ = verify_hub_contact_credential(
        hub,
        device_id=dev_id,
        expected_ws_session_id=sess.ws_session_id,
        contact_verification_id=c4,
        subscription_id="sub_1",
        binding_version=1,
        verified_wechat_id="wxid_main",
        stable_contact_id="wxid_cust_a",
        display_name="客户A",
        role="customer",
    )
    assert before_exp_ok is True and before_exp_code == ""

    clock["now"] = exp4
    exp_ok, exp_code, _, _ = verify_hub_contact_credential(
        hub,
        device_id=dev_id,
        expected_ws_session_id=sess.ws_session_id,
        contact_verification_id=c4,
        subscription_id="sub_1",
        binding_version=1,
        verified_wechat_id="wxid_main",
        stable_contact_id="wxid_cust_a",
        display_name="客户A",
        role="customer",
    )
    assert exp_ok is False and exp_code == "CONTACT_VERIFICATION_INVALID"
    assert hub.get_wechat_contact_verification(dev_id, c4) is None

    renew_after_exp = _rec(dedupe="k4", ttl_sec=60, reuse_on_same_dedupe=True)
    assert renew_after_exp["contact_verification_id"] != c4
    assert hub.get_wechat_contact_verification(dev_id, c4, allow_superseded=True) is None

    n1 = _rec(contact_id="wxid_cust_rename", display_name="原名", dedupe="n1")["contact_verification_id"]
    n2 = _rec(contact_id="wxid_cust_rename", display_name="原名", dedupe="n2")["contact_verification_id"]
    assert hub.get_wechat_contact_verification(dev_id, n1, allow_superseded=True) is not None
    n3 = _rec(contact_id="wxid_cust_rename", display_name="新名", dedupe="n3")["contact_verification_id"]
    assert hub.get_wechat_contact_verification(dev_id, n1, allow_superseded=True) is None
    assert hub.get_wechat_contact_verification(dev_id, n2, allow_superseded=True) is None
    _rec(contact_id="wxid_cust_rename", display_name="原名", dedupe="n4")
    assert hub.get_wechat_contact_verification(dev_id, n1, allow_superseded=True) is None
    assert hub.get_wechat_contact_verification(dev_id, n3, allow_superseded=True) is None

    s1 = _rec(contact_id="wxid_cust_switch", display_name="换号客", dedupe="s1")["contact_verification_id"]
    s2 = _rec(contact_id="wxid_cust_switch", display_name="换号客", dedupe="s2")["contact_verification_id"]
    assert hub.get_wechat_contact_verification(dev_id, s1, allow_superseded=True) is not None
    _rec(contact_id="wxid_cust_switch", display_name="换号客", wxid="wxid_switched", dedupe="s3")
    assert hub.get_wechat_contact_verification(dev_id, s1, allow_superseded=True) is None
    assert hub.get_wechat_contact_verification(dev_id, s2, allow_superseded=True) is None

    op1 = _rec(contact_id="wxid_op", display_name="王经理", live_role="operator", dedupe="op1")["contact_verification_id"]
    op2 = _rec(contact_id="wxid_op", display_name="王经理", live_role="operator", dedupe="op2")["contact_verification_id"]
    sub2_c1 = _rec(sub_id="sub_2", wxid="wxid_other_sub", contact_id="wxid_other_c", display_name="他号客", dedupe="o1")["contact_verification_id"]
    sub2_c2 = _rec(sub_id="sub_2", wxid="wxid_other_sub", contact_id="wxid_other_c", display_name="他号客", dedupe="o2")["contact_verification_id"]

    hub.clear_wechat_verifications(dev_id, subscription_id="sub_1", live_role="operator")
    assert hub.get_wechat_contact_verification(dev_id, op1, allow_superseded=True) is None
    assert hub.get_wechat_contact_verification(dev_id, op2) is None
    assert hub.get_wechat_contact_verification(dev_id, sub2_c1, allow_superseded=True) is not None
    assert hub.get_wechat_contact_verification(dev_id, sub2_c2) is not None

    hub.clear_wechat_verifications(dev_id, subscription_id="sub_2")
    assert hub.get_wechat_contact_verification(dev_id, sub2_c1, allow_superseded=True) is None
    assert hub.get_wechat_contact_verification(dev_id, sub2_c2) is None

    chain_ids: list[str] = []
    chain_exps: list[datetime] = []
    for idx in range(MAX_SUPERSEDED_CONTACT_VERIFICATIONS_PER_DEVICE + 6):
        clock["now"] += timedelta(seconds=1)
        rec = _rec(contact_id="wxid_cust_cap", display_name="高频客", dedupe=f"cap_{idx}", ttl_sec=500)
        chain_ids.append(rec["contact_verification_id"])
        chain_exps.append(rec["expires_at"])

    assert len(sess.superseded_contact_verifications) == MAX_SUPERSEDED_CONTACT_VERIFICATIONS_PER_DEVICE
    for evicted_cid in chain_ids[:5]:
        assert hub.get_wechat_contact_verification(dev_id, evicted_cid, allow_superseded=True) is None
    kept_first = hub.get_wechat_contact_verification(dev_id, chain_ids[5], allow_superseded=True)
    assert kept_first is not None and kept_first["expires_at"] == chain_exps[5]
    assert hub.get_wechat_contact_verification(dev_id, chain_ids[-2], allow_superseded=True) is not None
    assert hub.get_wechat_contact_verification(dev_id, chain_ids[-1]) is not None

    x1 = _rec(contact_id="wxid_cust_inv", display_name="失效客", dedupe="x1")["contact_verification_id"]
    x2 = _rec(contact_id="wxid_cust_inv", display_name="失效客", dedupe="x2")["contact_verification_id"]
    assert hub.get_wechat_contact_verification(dev_id, x1, allow_superseded=True) is not None
    hub.invalidate_wechat_contact_verification(dev_id, x2)
    assert hub.get_wechat_contact_verification(dev_id, x1, allow_superseded=True) is None
    assert hub.get_wechat_contact_verification(dev_id, x2) is None

    await hub.detach(dev_id, sess)
    assert hub.get_wechat_contact_verification(dev_id, chain_ids[-2], allow_superseded=True) is None
    assert hub.get_wechat_contact_verification(dev_id, chain_ids[-1]) is None

    # Same authenticated device reconnecting preserves permanent/unexpired verifications across WS reconnects.
    sess2 = await hub.attach(dev_id, _DummyWs(), auth_token_hash="tok_hash_1")
    hub.mark_registered(dev_id, capabilities=[VERIFIED_CHAT_PREPARE_CAPABILITY])
    assert hub.get_wechat_contact_verification(dev_id, chain_ids[-1]) is not None
    r_pre1 = hub.record_wechat_contact_verification(
        dev_id,
        subscription_id="sub_1",
        binding_version=1,
        verified_wechat_id="wxid_main",
        wechat_clone_slot="primary",
        stable_contact_id="wxid_cust_reconn",
        contact_display_name="重连客",
        live_role="customer",
        source_proof="a11y_contact_profile",
        dedupe_key="rc1",
    )
    assert r_pre1 is not None and r_pre1["expires_at"] is None
    r_pre1_id = r_pre1["contact_verification_id"]
    r_pre2 = hub.record_wechat_contact_verification(
        dev_id,
        subscription_id="sub_1",
        binding_version=1,
        verified_wechat_id="wxid_main",
        wechat_clone_slot="primary",
        stable_contact_id="wxid_cust_reconn",
        contact_display_name="重连客",
        live_role="customer",
        source_proof="a11y_contact_profile",
        dedupe_key="rc2",
    )
    assert r_pre2 is not None and r_pre2["expires_at"] is None
    r_pre2_id = r_pre2["contact_verification_id"]
    assert hub.get_wechat_contact_verification(dev_id, r_pre1_id, allow_superseded=True) is not None

    # Advance simulated clock by 7 days: default permanent verifications must NOT expire!
    clock["now"] += timedelta(days=7)
    sess3 = await hub.attach(dev_id, _DummyWs(), auth_token_hash="tok_hash_1")
    hub.mark_registered(dev_id, capabilities=[VERIFIED_CHAT_PREPARE_CAPABILITY])
    assert hub.get_wechat_contact_verification(dev_id, r_pre1_id, allow_superseded=True) is not None
    assert hub.get_wechat_contact_verification(dev_id, r_pre2_id) is not None
    perm_ok, perm_code, _, _ = verify_hub_contact_credential(
        hub,
        device_id=dev_id,
        expected_ws_session_id=sess3.ws_session_id,
        contact_verification_id=r_pre2_id,
        subscription_id="sub_1",
        binding_version=1,
        verified_wechat_id="wxid_main",
        stable_contact_id="wxid_cust_reconn",
        display_name="重连客",
        role="customer",
    )
    assert perm_ok is True and perm_code == ""

    # Token rotation / credential change MUST immediately wipe prior verifications.
    sess4 = await hub.attach(dev_id, _DummyWs(), auth_token_hash="tok_hash_rotated_2")
    hub.mark_registered(dev_id, capabilities=[VERIFIED_CHAT_PREPARE_CAPABILITY])
    assert hub.get_wechat_contact_verification(dev_id, r_pre1_id, allow_superseded=True) is None
    assert hub.get_wechat_contact_verification(dev_id, r_pre2_id) is None
    await hub.detach(dev_id, sess4)
