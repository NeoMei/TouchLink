from __future__ import annotations

import asyncio
from datetime import datetime, timedelta, timezone
import json
import logging
import socket
import tempfile
import time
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
    WeChatCsInboundEvent,
    WeChatCsOutboundMessage,
)
from app.main import create_app
from app.services.wechat_ui_locator import device_exec_lock
from app.services.wechat_verified_chat_prepare import (
    FOLLOW_WAKE_FRESHNESS_MS,
    FOLLOW_WAKE_MAX_PENDING,
    FOLLOW_WAKE_MAX_PER_WINDOW,
    VERIFIED_CHAT_FOLLOW_CAPABILITY,
    VERIFIED_CHAT_PREPARE_CAPABILITY,
)


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def _node(text: str = "", desc: str = "", cls: str = "android.widget.TextView", bounds: list[int] | None = None, hint: str = "") -> dict[str, Any]:
    return {
        "cls": cls,
        "res": "",
        "text": text,
        "desc": desc,
        "hint": hint,
        "bounds": bounds or [100, 100, 400, 180],
        "flags": [],
    }


def _follow_caps() -> list[str]:
    return [
        "intent",
        "a11y",
        "wechat_clone_isolation",
        "wechat_in_app_account_check",
        "wechat_stable_contact_id",
        "wechat_contact_profile_verify",
        "wechat_a11y_chat_backfill",
        VERIFIED_CHAT_PREPARE_CAPABILITY,
        VERIFIED_CHAT_FOLLOW_CAPABILITY,
    ]


class _FollowSimPhone:
    def __init__(self, ws_url: str, device_id: str, token: str, capabilities: list[str]) -> None:
        self.ws_url = ws_url
        self.device_id = device_id
        self.token = token
        self.capabilities = capabilities
        self.ws = None
        self._task: asyncio.Task[None] | None = None
        self._pending_acks: dict[str, asyncio.Future[dict[str, Any]]] = {}
        self.prepare_calls: list[dict[str, Any]] = []
        self.action_exec_calls: list[dict[str, Any]] = []
        self.search_queries: list[str] = []
        self.sent_records: list[tuple[str, str, str]] = []
        self.contacts: dict[str, tuple[str, str]] = {}
        self.logged_in_wechat_id = "wxid_cs_follow"
        self.active_chat_title = ""
        self.active_verified_stable_id = ""
        self.active_role = ""
        self.stage = "home"
        self._pending_search_query = ""
        self.prepare_mode = "ok"
        self.prepare_error_code = "NO_CONTINUOUS_BASELINE"
        self.prepare_delay_sec = 0.0
        self._prep_seq = 0
        self._chat_inputs: dict[tuple[str, str], str] = {}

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
                "model": "SimFollowPhone",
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

    async def push_event(self, event_type: str, payload: dict[str, Any], req_id: str, *, method: str = "event.push") -> dict[str, Any]:
        return await self._call(method, {"type": event_type, "payload": payload}, req_id=req_id)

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
            "active_clone_slot": "primary",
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
        if method == "wechat.preparePrivateChat":
            params = dict(frame.get("params") or {})
            self.prepare_calls.append(params)
            if self.prepare_delay_sec > 0:
                await asyncio.sleep(self.prepare_delay_sec)
            if self.prepare_mode == "fail":
                await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": False, "error_code": self.prepare_error_code}}))
                return
            self._prep_seq += 1
            ctv_role = str(params.get("role") or "")
            ctv_stable = str(params.get("stable_contact_id") or "")
            ctv_name = str(params.get("display_name") or "")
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
                await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": False, "error_code": str(ctv_res.get("error_code") or "PREPARE_VERIFY_REJECTED")}}))
                return
            self.active_chat_title = ctv_name
            self.active_verified_stable_id = ctv_stable
            self.active_role = ctv_role
            self.stage = "chat"
            await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True, "contact_verification_id": str(ctv_res.get("contact_verification_id") or "")}}))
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
                if self.stage == "search":
                    self.search_queries.append(txt)
                    self.stage = "search_results"
                    self._pending_search_query = txt
                elif self.stage == "chat":
                    chat_key = (self.active_chat_title, self.active_verified_stable_id)
                    self._chat_inputs[chat_key] = txt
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
                    sent_text = self._chat_inputs.pop(chat_key, "")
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
                    await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True, "observation": self._obs(obs_nodes)}}))
                else:
                    await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True}}))
        elif method == "observe.snapshot":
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
                cur_input = self._chat_inputs.get((self.active_chat_title, self.active_verified_stable_id), "")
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
async def follow_wake_env(tmp_path: Path):
    orig_db_url = settings.database_url
    orig_boot = settings.bootstrap_demo_data
    orig_llm = settings.llm_api_key
    db_path = tmp_path / "follow_wake.db"
    settings.database_url = f"sqlite+aiosqlite:///{db_path}"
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
            login = await client.post("/api/v1/auth/dev-login", json={"username": "follow_boss", "role": "user"})
            assert login.status_code == 200
            token = login.json()["access_token"]
            hdr = {"Authorization": f"Bearer {token}"}
            user_id = login.json()["user"]["id"]
            tenant_id = login.json()["user"]["tenant_id"]

            tok_follow = "tok_follow_01"
            tok_other = "tok_other_02"
            async with app.state.db.session_factory() as session:
                session.add(
                    Device(
                        id="dev-follow-01",
                        tenant_id=tenant_id,
                        pool_name="standard",
                        owner_user_id=user_id,
                        token_hash=hash_secret(tok_follow),
                        device_type="phone",
                        status="offline",
                    )
                )
                session.add(
                    Device(
                        id="dev-other-02",
                        tenant_id=tenant_id,
                        pool_name="standard",
                        owner_user_id=user_id,
                        token_hash=hash_secret(tok_other),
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
                    "bound_device_id": "dev-follow-01",
                    "wechat_account_name": "客服Follow",
                    "wechat_id": "wxid_cs_follow",
                    "wechat_clone_slot": "primary",
                    "mode": "hybrid",
                    "external_reply_only": True,
                    "auto_reply_enabled": False,
                    "strict_stable_contact_outbound": True,
                },
            )
            await client.put(
                "/api/v1/services/wechat-cs/operator-relay/config",
                headers=hdr,
                json={"subscription_id": sub_id, "enabled": True, "allow_simulated_identity": False},
            )

            dc = await client.post("/api/v1/services/wechat-cs/superbots/device")
            assert dc.status_code == 200
            ap = await client.post(
                "/api/v1/services/wechat-cs/superbots/consent/approve",
                headers=hdr,
                json={"user_code": dc.json()["user_code"], "subscription_id": sub_id},
            )
            assert ap.status_code == 200
            tk = await client.post(
                "/api/v1/services/wechat-cs/superbots/poll",
                json={"device_code": dc.json()["device_code"]},
            )
            assert tk.status_code == 200
            sb_token = tk.json()["channel_token"]

            yield {
                "app": app,
                "db": app.state.db,
                "ws_hub": app.state.ws_hub,
                "client": client,
                "ws_url": f"ws://127.0.0.1:{port}/ws/v1/device",
                "hdr": hdr,
                "mcp_hdr": {"Authorization": f"Bearer {mcp_token}"},
                "sb_hdr": {"Authorization": f"Bearer {sb_token}"},
                "sb_token": sb_token,
                "sub_id": sub_id,
                "user_id": user_id,
                "tok_follow": tok_follow,
                "tok_other": tok_other,
            }
    finally:
        server.should_exit = True
        await srv_task
        settings.database_url = orig_db_url
        settings.bootstrap_demo_data = orig_boot
        settings.llm_api_key = orig_llm


class _ControlledPrepareClock:
    """Deterministic clock proxy for wechat_verified_chat_prepare.time."""

    def __init__(self, initial_sec: float | None = None) -> None:
        self.now_sec: float = time.time() if initial_sec is None else initial_sec

    def time(self) -> float:
        return self.now_sec

    def now_ms(self) -> int:
        return int(self.now_sec * 1000)

    def advance(self, seconds: float) -> None:
        self.now_sec += seconds

    def sync_min_now(self) -> None:
        cur = time.time()
        if self.now_sec < cur:
            self.now_sec = cur

    def __getattr__(self, name: str) -> Any:
        return getattr(time, name)


async def _wait_prepare_count(phone: _FollowSimPhone, expected: int, timeout: float = 5.0) -> None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if len(phone.prepare_calls) >= expected:
            return
        await asyncio.sleep(0.01)
    raise AssertionError(f"Timed out waiting for {expected} prepare calls, got {len(phone.prepare_calls)}")


async def _drain_session_event_queue(ws_hub, device_id: str, timeout: float = 10.0) -> None:
    sess = ws_hub.get_session(device_id)
    if sess is None or sess.closed:
        return
    arrived = asyncio.Event()

    async def _barrier() -> None:
        arrived.set()

    assert ws_hub.enqueue_session_job(device_id, sess, _barrier) is True
    await asyncio.wait_for(arrived.wait(), timeout=timeout)


async def _wait_follow_wake_idle(ws_hub, device_id: str, timeout: float = 10.0) -> None:
    await _drain_session_event_queue(ws_hub, device_id, timeout=timeout)
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        sess = ws_hub.get_session(device_id)
        if sess is None:
            return
        task = sess.follow_wake_task
        if (task is None or task.done()) and not sess.follow_wake_scheduled and not sess.follow_wake_pending:
            return
        if task is not None and not task.done():
            remaining = max(0.05, deadline - time.monotonic())
            try:
                await asyncio.wait_for(asyncio.shield(task), timeout=remaining)
            except asyncio.TimeoutError:
                pass
        await asyncio.sleep(0.01)
    raise AssertionError(f"follow_wake worker did not settle within {timeout}s")


async def _verify_customer(phone: _FollowSimPhone, *, name: str, wxid: str, dedupe: str) -> dict[str, Any]:
    res = (
        await phone.push_event(
            "WECHAT_CONTACT_VERIFIED",
            {
                "role": "customer",
                "clone_slot": "primary",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_follow",
                "stable_contact_id": wxid,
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


async def _pair_confirm_operator(c: httpx.AsyncClient, mcp_hdr: dict[str, str], sub_id: str, phone: _FollowSimPhone) -> tuple[int, str]:
    pair = (
        await c.post(
            "/api/v1/services/wechat-cs/operator-relay/pairings",
            headers=mcp_hdr,
            json={"subscription_id": sub_id, "expected_operator_display_name": "王经理"},
        )
    ).json()
    pid = pair["pairing"]["id"]
    res1 = (
        await phone.push_event(
            "WECHAT_CONTACT_VERIFIED",
            {
                "role": "manager",
                "clone_slot": "primary",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_follow",
                "stable_contact_id": "wxid_wang_mgr",
                "stable_contact_id_verified": True,
                "contact_display_name": "王经理",
                "pairing_code": pair["pairing_code"],
                "source_proof": "a11y_contact_profile",
                "capture_consent_mode": "a11y_visible",
                "dedupe_key": f"pair_{pid}",
            },
            req_id=f"pair_{pid}",
        )
    )["result"]
    assert res1["ok"] is True
    tn = (
        await c.post(
            "/api/v1/services/wechat-cs/operator-relay/notices",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "kind": "binding_test_notice",
                "text": "配对测试提醒，无客户数据",
                "client_request_id": f"tn_{pid}",
            },
        )
    ).json()
    assert tn["ok"] is True
    conf = (
        await c.post(
            f"/api/v1/services/wechat-cs/operator-relay/pairings/{pid}/confirm",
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
                "verified_wechat_id": "wxid_cs_follow",
                "stable_contact_id": "wxid_wang_mgr",
                "stable_contact_id_verified": True,
                "contact_display_name": "王经理",
                "source_proof": "a11y_contact_profile",
                "capture_consent_mode": "a11y_visible",
                "dedupe_key": f"op_bound_{pid}",
            },
            req_id=f"op_bound_{pid}",
        )
    )["result"]
    assert op_ctv["ok"] is True
    return int(conf["binding_version"]), str(op_ctv["contact_verification_id"])


@pytest.mark.asyncio
async def test_follow_wake_positive_customer_operator_and_live_only(follow_wake_env, caplog):
    c: httpx.AsyncClient = follow_wake_env["client"]
    mcp_hdr = follow_wake_env["mcp_hdr"]
    sb_hdr = follow_wake_env["sb_hdr"]
    sub_id = follow_wake_env["sub_id"]
    db = follow_wake_env["db"]

    device_exec_lock._owners.pop("dev-follow-01", None)
    device_exec_lock._device_queues.pop("dev-follow-01", None)
    phone = _FollowSimPhone(follow_wake_env["ws_url"], "dev-follow-01", follow_wake_env["tok_follow"], _follow_caps())
    phone.contacts["wxid_wang_mgr"] = ("王经理", "wxid_wang_mgr")
    caplog.set_level(logging.INFO)
    await phone.connect()
    try:
        bv, op_ctv_id = await _pair_confirm_operator(c, mcp_hdr, sub_id, phone)
        lin_ctv = await _verify_customer(phone, name="林女士", wxid="wxid_lin_cust", dedupe="ctv_lin_1")
        await _verify_customer(phone, name="周先生", wxid="wxid_zhou_cust", dedupe="ctv_zhou_1")
        phone.prepare_calls.clear()
        phone.action_exec_calls.clear()
        phone.search_queries.clear()
        phone.sent_records.clear()

        now_ms = int(time.time() * 1000)
        notif_ack = await phone.push_event(
            "NOTIFICATION_RECEIVED",
            {
                "pkg": "com.tencent.mm",
                "title": "林女士",
                "text": "SECRET_NOTIF_BODY_991",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "is_group": False,
                "source_proof": "notification_listener_user_handle",
                "ts_ms": now_ms,
            },
            req_id="notif_lin_wake_1",
        )
        assert notif_ack["result"] == {"ok": True, "queued": True}
        await _wait_prepare_count(phone, 1)
        assert len(phone.prepare_calls) == 1
        assert phone.prepare_calls[0] == {
            "subscription_id": sub_id,
            "binding_version": bv,
            "verified_wechat_id": "wxid_cs_follow",
            "stable_contact_id": "wxid_lin_cust",
            "display_name": "林女士",
            "role": "customer",
            "resume_only": True,
        }
        assert type(phone.prepare_calls[0]["resume_only"]) is bool
        assert phone.action_exec_calls == []
        assert phone.search_queries == []
        assert phone.sent_records == []

        async with db.session_factory() as session:
            inbounds = list(
                (
                    await session.execute(
                        select(WeChatCsInboundEvent).where(
                            WeChatCsInboundEvent.subscription_id == sub_id,
                            WeChatCsInboundEvent.event_type == "inbound_message",
                        )
                    )
                ).scalars().all()
            )
            outbounds = list(
                (
                    await session.execute(
                        select(WeChatCsOutboundMessage).where(WeChatCsOutboundMessage.subscription_id == sub_id)
                    )
                ).scalars().all()
            )
            assert inbounds == []
            assert outbounds == []

        live_ack = (
            await phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": bv,
                    "verified_wechat_id": "wxid_cs_follow",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_lin_cust",
                    "role": "customer",
                    "observed_header_title": "林女士",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "live_lin_1",
                    "content_text": "SECRET_LIVE_BODY_882",
                    "occurred_at": "2026-12-21T03:00:00Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "live_lin_1",
                    "contact_verification_id": lin_ctv["contact_verification_id"],
                },
                req_id="live_lin_1",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert live_ack["ok"] is True

        evs = (await c.get("/api/v1/services/wechat-cs/channel/events?cursor_seq=0", headers=sb_hdr)).json()["events"]
        live_evs = [e for e in evs if e["event_type"] == "inbound_message"]
        assert len(live_evs) == 1
        assert live_evs[0]["content_text"] == "SECRET_LIVE_BODY_882"

        await phone.push_event(
            "NOTIFICATION_RECEIVED",
            {
                "pkg": "com.tencent.mm",
                "title": "王经理",
                "text": "接管 001",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "is_group": False,
                "source_proof": "notification_listener_user_handle",
                "ts_ms": int(time.time() * 1000),
            },
            req_id="notif_op_wake_1",
        )
        await _wait_prepare_count(phone, 2)
        assert len(phone.prepare_calls) == 2
        assert phone.prepare_calls[1] == {
            "subscription_id": sub_id,
            "binding_version": bv,
            "verified_wechat_id": "wxid_cs_follow",
            "stable_contact_id": "wxid_wang_mgr",
            "display_name": "王经理",
            "role": "operator",
            "resume_only": True,
        }
        async with db.session_factory() as session:
            lin_cust = (
                await session.execute(
                    select(WeChatCsCustomer).where(
                        WeChatCsCustomer.subscription_id == sub_id,
                        WeChatCsCustomer.customer_name == "林女士",
                    )
                )
            ).scalar_one()
            assert lin_cust.human_takeover is False

        assert "SECRET_NOTIF_BODY_991" not in caplog.text
        assert "SECRET_LIVE_BODY_882" not in caplog.text
        assert follow_wake_env["tok_follow"] not in caplog.text
        assert follow_wake_env["sb_token"] not in caplog.text
        assert op_ctv_id
    finally:
        await phone.close()


@pytest.mark.asyncio
async def test_follow_wake_guards_capabilities_grants_credentials_and_ambiguity(follow_wake_env):
    c: httpx.AsyncClient = follow_wake_env["client"]
    hdr = follow_wake_env["hdr"]
    mcp_hdr = follow_wake_env["mcp_hdr"]
    sub_id = follow_wake_env["sub_id"]
    db = follow_wake_env["db"]
    ws_hub = follow_wake_env["ws_hub"]

    no_follow_caps = [cap for cap in _follow_caps() if cap != VERIFIED_CHAT_FOLLOW_CAPABILITY]
    legacy_phone = _FollowSimPhone(follow_wake_env["ws_url"], "dev-follow-01", follow_wake_env["tok_follow"], no_follow_caps)
    await legacy_phone.connect()
    try:
        await _verify_customer(legacy_phone, name="林女士", wxid="wxid_lin_cust", dedupe="ctv_leg_1")
        legacy_phone.prepare_calls.clear()
        await legacy_phone.push_event(
            "NOTIFICATION_RECEIVED",
            {
                "pkg": "com.tencent.mm",
                "title": "林女士",
                "text": "未声明follow能力不唤醒",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "is_group": False,
                "source_proof": "notification_listener_user_handle",
                "ts_ms": int(time.time() * 1000),
            },
            req_id="notif_no_cap_1",
        )
        await _wait_follow_wake_idle(ws_hub, "dev-follow-01")
        assert legacy_phone.prepare_calls == []
    finally:
        await legacy_phone.close()

    device_exec_lock._owners.pop("dev-follow-01", None)
    device_exec_lock._device_queues.pop("dev-follow-01", None)
    phone = _FollowSimPhone(follow_wake_env["ws_url"], "dev-follow-01", follow_wake_env["tok_follow"], _follow_caps())
    phone.contacts["wxid_wang_mgr"] = ("王经理", "wxid_wang_mgr")
    await phone.connect()
    try:
        bv, _ = await _pair_confirm_operator(c, mcp_hdr, sub_id, phone)
        lin_ctv = await _verify_customer(phone, name="林女士", wxid="wxid_lin_cust", dedupe="ctv_guard_lin")
        await _verify_customer(phone, name="重名客户", wxid="wxid_dup_1", dedupe="ctv_dup_1")
        async with db.session_factory() as session:
            session.add(
                WeChatCsCustomer(
                    subscription_id=sub_id,
                    user_id=follow_wake_env["user_id"],
                    customer_name="重名客户",
                    customer_key="wxid:wxid_dup_2",
                    stable_contact_id="wxid_dup_2",
                    stable_contact_verified=True,
                    stable_contact_binding_version=bv,
                    is_group=False,
                )
            )
            session.add(
                WeChatCsCustomer(
                    subscription_id=sub_id,
                    user_id=follow_wake_env["user_id"],
                    customer_name="未核实客户",
                    is_group=False,
                    stable_contact_verified=False,
                )
            )
            session.add(
                WeChatCsCustomer(
                    subscription_id=sub_id,
                    user_id=follow_wake_env["user_id"],
                    customer_name="旧绑定客户",
                    customer_key="wxid:wxid_old_bv",
                    stable_contact_id="wxid_old_bv",
                    stable_contact_verified=True,
                    stable_contact_binding_version=bv + 99,
                    is_group=False,
                )
            )
            session.add(
                WeChatCsCustomer(
                    subscription_id=sub_id,
                    user_id=follow_wake_env["user_id"],
                    customer_name="王经理",
                    customer_key="wxid:wxid_fake_mgr_cust",
                    stable_contact_id="wxid_fake_mgr_cust",
                    stable_contact_verified=True,
                    stable_contact_binding_version=bv,
                    is_group=False,
                )
            )
            await session.commit()

        await _verify_customer(phone, name="异机客户", wxid="wxid_other_dev_cust", dedupe="ctv_other_dev")
        async with db.session_factory() as session:
            await session.execute(
                update(WeChatCsInboundEvent)
                .where(
                    WeChatCsInboundEvent.subscription_id == sub_id,
                    WeChatCsInboundEvent.event_type == "contact_verified",
                    WeChatCsInboundEvent.customer_name == "异机客户",
                )
                .values(device_id="dev-other-02")
            )
            await session.commit()

        phone.prepare_calls.clear()
        now_ms = int(time.time() * 1000)
        bad_payloads = [
            {"pkg": "com.other.app", "title": "林女士", "clone_slot": "primary", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "android_user_id": 0, "is_group": False, "source_proof": "a11y_guess", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "clone", "android_user_id": 999, "is_clone": True, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "android_user_id": "0", "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "android_user_id": False, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "android_user_id": 0.0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "android_user_id": None, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "android_user_id": 0, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "android_user_id": 0, "is_group": 0, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "android_user_id": 0, "is_group": "false", "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "android_user_id": 0, "is_group": None, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "android_user_id": 0, "is_group": True, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "林女士", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "wechat_clone_slot": "clone", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "is_clone": True, "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "is_clone": "false", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "active_clone_slot": "clone", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle"},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": 0},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": None},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": False},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": int(time.time())},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": float(now_ms)},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms + 120_000},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms - 10_000},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms, "is_history": True},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms, "history_backfill": True},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms, "is_self_echo": True},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms, "stale": True},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms, "action": "removed"},
            {"pkg": "com.tencent.mm", "title": "VIP群(5)", "clone_slot": "primary", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "林女士", "clone_slot": "primary", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms - 120_000},
            {"pkg": "com.tencent.mm", "title": "未知目标", "clone_slot": "primary", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "未核实客户", "clone_slot": "primary", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "重名客户", "clone_slot": "primary", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "旧绑定客户", "clone_slot": "primary", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "王经理", "clone_slot": "primary", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
            {"pkg": "com.tencent.mm", "title": "异机客户", "clone_slot": "primary", "android_user_id": 0, "is_group": False, "source_proof": "notification_listener_user_handle", "ts_ms": now_ms},
        ]
        for idx, pl in enumerate(bad_payloads):
            await phone.push_event("NOTIFICATION_RECEIVED", pl, req_id=f"bad_notif_{idx}")
        await phone.push_event(
            "NOTIFICATION_RECEIVED",
            {
                "pkg": "com.tencent.mm",
                "title": "林女士",
                "text": "LEGACY_SUMMARY_KEEP_301",
                "clone_slot": "primary",
                "android_user_id": 0,
                "source_proof": "notification_listener_user_handle",
                "ts_ms": 0,
            },
            req_id="legacy_summary_notif",
        )
        await _wait_follow_wake_idle(ws_hub, "dev-follow-01")
        assert phone.prepare_calls == []
        async with db.session_factory() as session:
            hints = list(
                (
                    await session.execute(
                        select(WeChatCsInboundEvent).where(
                            WeChatCsInboundEvent.subscription_id == sub_id,
                            WeChatCsInboundEvent.event_type == "notification_hint",
                            WeChatCsInboundEvent.raw_summary == "LEGACY_SUMMARY_KEEP_301",
                        )
                    )
                ).scalars().all()
            )
            assert len(hints) == 1

        sess = ws_hub.get_session("dev-follow-01")
        assert sess is not None
        sess.wechat_contact_verifications[lin_ctv["contact_verification_id"]]["expires_at"] = datetime.now(timezone.utc) - timedelta(seconds=5)
        await phone.push_event(
            "NOTIFICATION_RECEIVED",
            {
                "pkg": "com.tencent.mm",
                "title": "林女士",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_group": False,
                "source_proof": "notification_listener_user_handle",
                "ts_ms": int(time.time() * 1000),
            },
            req_id="expired_ctv_notif",
        )
        await _wait_follow_wake_idle(ws_hub, "dev-follow-01")
        assert phone.prepare_calls == []

        await _verify_customer(phone, name="林女士", wxid="wxid_lin_cust", dedupe="ctv_guard_lin_2")
        phone.prepare_mode = "fail"
        phone.prepare_error_code = "NO_CONTINUOUS_BASELINE"
        phone.search_queries.clear()
        phone.action_exec_calls.clear()
        await phone.push_event(
            "NOTIFICATION_RECEIVED",
            {
                "pkg": "com.tencent.mm",
                "title": "林女士",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_group": False,
                "source_proof": "notification_listener_user_handle",
                "ts_ms": int(time.time() * 1000),
            },
            req_id="fail_no_retry_notif",
        )
        await _wait_prepare_count(phone, 1)
        await _wait_follow_wake_idle(ws_hub, "dev-follow-01")
        assert len(phone.prepare_calls) == 1
        assert phone.search_queries == []
        assert phone.action_exec_calls == []

        rev = await c.post("/api/v1/services/wechat-cs/superbots/revoke", headers=hdr, json={"subscription_id": sub_id})
        assert rev.status_code == 200
        phone.prepare_mode = "ok"
        phone.prepare_calls.clear()
        await asyncio.sleep(2.1)
        await phone.push_event(
            "NOTIFICATION_RECEIVED",
            {
                "pkg": "com.tencent.mm",
                "title": "林女士",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_group": False,
                "source_proof": "notification_listener_user_handle",
                "ts_ms": int(time.time() * 1000),
            },
            req_id="revoked_grant_notif",
        )
        await _wait_follow_wake_idle(ws_hub, "dev-follow-01")
        assert phone.prepare_calls == []
    finally:
        await phone.close()


@pytest.mark.asyncio
async def test_follow_wake_coalesce_lock_recheck_and_rate_cap(follow_wake_env):
    c: httpx.AsyncClient = follow_wake_env["client"]
    sub_id = follow_wake_env["sub_id"]
    db = follow_wake_env["db"]
    ws_hub = follow_wake_env["ws_hub"]

    device_exec_lock._owners.pop("dev-follow-01", None)
    device_exec_lock._device_queues.pop("dev-follow-01", None)
    phone = _FollowSimPhone(follow_wake_env["ws_url"], "dev-follow-01", follow_wake_env["tok_follow"], _follow_caps())
    await phone.connect()
    try:
        await _verify_customer(phone, name="林女士", wxid="wxid_lin_cust", dedupe="ctv_conc_lin")
        await _verify_customer(phone, name="周先生", wxid="wxid_zhou_cust", dedupe="ctv_conc_zhou")
        phone.prepare_calls.clear()

        async with device_exec_lock.serial_hold("dev-follow-01", "send:active_task"):
            for idx in range(6):
                await phone.push_event(
                    "NOTIFICATION_RECEIVED",
                    {
                        "pkg": "com.tencent.mm",
                        "title": "林女士",
                        "clone_slot": "primary",
                        "android_user_id": 0,
                        "is_group": False,
                        "source_proof": "notification_listener_user_handle",
                        "ts_ms": int(time.time() * 1000),
                    },
                    req_id=f"burst_lin_{idx}",
                )
            ping_ack = await phone._call("device.ping", {}, req_id="ping_during_lock")
            assert ping_ack["result"]["ok"] is True
            await _drain_session_event_queue(ws_hub, "dev-follow-01")
            assert phone.prepare_calls == []

        await _wait_prepare_count(phone, 1)
        await _wait_follow_wake_idle(ws_hub, "dev-follow-01")
        assert len(phone.prepare_calls) == 1

        async with device_exec_lock.serial_hold("dev-follow-01", "send:before_revoke"):
            await phone.push_event(
                "NOTIFICATION_RECEIVED",
                {
                    "pkg": "com.tencent.mm",
                    "title": "周先生",
                    "clone_slot": "primary",
                    "android_user_id": 0,
                    "is_group": False,
                    "source_proof": "notification_listener_user_handle",
                    "ts_ms": int(time.time() * 1000),
                },
                req_id="recheck_zhou_1",
            )
            await _drain_session_event_queue(ws_hub, "dev-follow-01")
            async with db.session_factory() as session:
                await session.execute(
                    update(ServiceSubscription)
                    .where(ServiceSubscription.id == sub_id)
                    .values(binding_version=ServiceSubscription.binding_version + 1)
                )
                await session.commit()

        await _wait_follow_wake_idle(ws_hub, "dev-follow-01")
        assert len(phone.prepare_calls) == 1

        sess = ws_hub.get_session("dev-follow-01")
        assert sess is not None
        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            assert sub is not None
            cur_bv = int(sub.binding_version or 1)
            await session.execute(
                update(ServiceSubscription)
                .where(ServiceSubscription.id == sub_id)
                .values(binding_version=1)
            )
            await session.commit()
            assert cur_bv >= 1
        sess.follow_wake_recent_ts.clear()
        for _ in range(FOLLOW_WAKE_MAX_PER_WINDOW):
            sess.follow_wake_recent_ts.append(time.monotonic())
        await phone.push_event(
            "NOTIFICATION_RECEIVED",
            {
                "pkg": "com.tencent.mm",
                "title": "林女士",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_group": False,
                "source_proof": "notification_listener_user_handle",
                "ts_ms": int(time.time() * 1000),
            },
            req_id="rate_cap_notif",
        )
        await _wait_follow_wake_idle(ws_hub, "dev-follow-01")
        assert len(phone.prepare_calls) == 1
        assert c
    finally:
        await phone.close()


@pytest.mark.asyncio
async def test_follow_wake_queue_expiry_cross_conn_grant_and_backlog(follow_wake_env, monkeypatch, caplog):
    c: httpx.AsyncClient = follow_wake_env["client"]
    hdr = follow_wake_env["hdr"]
    sub_id = follow_wake_env["sub_id"]
    db = follow_wake_env["db"]
    ws_hub = follow_wake_env["ws_hub"]
    caplog.set_level(logging.WARNING)

    device_exec_lock._owners.pop("dev-follow-01", None)
    device_exec_lock._device_queues.pop("dev-follow-01", None)
    phone = _FollowSimPhone(follow_wake_env["ws_url"], "dev-follow-01", follow_wake_env["tok_follow"], _follow_caps())
    phone2: _FollowSimPhone | None = None
    await phone.connect()
    try:
        for i in range(10):
            await _verify_customer(phone, name=f"客户{i}", wxid=f"wxid_cust_{i}", dedupe=f"ctv_q_{i}")
        phone.prepare_calls.clear()

        import app.services.wechat_verified_chat_prepare as prep_mod

        clock = _ControlledPrepareClock()
        monkeypatch.setattr(prep_mod, "time", clock)

        sess = ws_hub.get_session("dev-follow-01")
        assert sess is not None
        sess.connected_at = datetime.now(timezone.utc) - timedelta(minutes=2)

        async with device_exec_lock.serial_hold("dev-follow-01", "hold:lock_expire"):
            await phone.push_event(
                "NOTIFICATION_RECEIVED",
                {
                    "pkg": "com.tencent.mm",
                    "title": "客户0",
                    "text": "WAIT_LOCK_EXPIRE_1",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "is_group": False,
                    "source_proof": "notification_listener_user_handle",
                    "ts_ms": clock.now_ms() - FOLLOW_WAKE_FRESHNESS_MS + 450,
                },
                req_id="wait_lock_expire_1",
            )
            await _drain_session_event_queue(ws_hub, "dev-follow-01")
            assert len(sess.follow_wake_pending) == 1
            clock.advance(1.0)
        await _wait_follow_wake_idle(ws_hub, "dev-follow-01")
        assert phone.prepare_calls == []

        gate_started = asyncio.Event()
        gate_release = asyncio.Event()

        async def _slow_event_job() -> None:
            gate_started.set()
            await gate_release.wait()

        assert ws_hub.enqueue_session_job("dev-follow-01", sess, _slow_event_job) is True
        await asyncio.wait_for(gate_started.wait(), timeout=5.0)
        await phone.push_event(
            "NOTIFICATION_RECEIVED",
            {
                "pkg": "com.tencent.mm",
                "title": "客户0",
                "text": "WAIT_EVENTQ_EXPIRE_202",
                "clone_slot": "primary",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "is_group": False,
                "source_proof": "notification_listener_user_handle",
                "ts_ms": clock.now_ms() - FOLLOW_WAKE_FRESHNESS_MS + 450,
            },
            req_id="wait_eventq_expire_1",
        )
        clock.advance(1.0)
        gate_release.set()
        await _wait_follow_wake_idle(ws_hub, "dev-follow-01")
        assert phone.prepare_calls == []
        async with db.session_factory() as session:
            hints = list(
                (
                    await session.execute(
                        select(WeChatCsInboundEvent).where(
                            WeChatCsInboundEvent.subscription_id == sub_id,
                            WeChatCsInboundEvent.event_type == "notification_hint",
                            WeChatCsInboundEvent.raw_summary == "WAIT_EVENTQ_EXPIRE_202",
                        )
                    )
                ).scalars().all()
            )
            assert len(hints) == 1

        clock.sync_min_now()
        async with device_exec_lock.serial_hold("dev-follow-01", "hold:cross_conn"):
            await phone.push_event(
                "NOTIFICATION_RECEIVED",
                {
                    "pkg": "com.tencent.mm",
                    "title": "客户0",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "is_group": False,
                    "source_proof": "notification_listener_user_handle",
                    "ts_ms": clock.now_ms(),
                },
                req_id="cross_conn_notif_1",
            )
            await _drain_session_event_queue(ws_hub, "dev-follow-01")
            assert len(sess.follow_wake_pending) == 1
            await phone.close()
            phone2 = _FollowSimPhone(follow_wake_env["ws_url"], "dev-follow-01", follow_wake_env["tok_follow"], _follow_caps())
            await phone2.connect()
            for i in range(10):
                await _verify_customer(phone2, name=f"客户{i}", wxid=f"wxid_cust_{i}", dedupe=f"ctv_q2_{i}")
            phone2.prepare_calls.clear()
        await _wait_follow_wake_idle(ws_hub, "dev-follow-01")
        assert phone.prepare_calls == []
        assert phone2.prepare_calls == []

        clock.sync_min_now()
        async with device_exec_lock.serial_hold("dev-follow-01", "hold:revoke_grant"):
            await phone2.push_event(
                "NOTIFICATION_RECEIVED",
                {
                    "pkg": "com.tencent.mm",
                    "title": "客户0",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "is_group": False,
                    "source_proof": "notification_listener_user_handle",
                    "ts_ms": clock.now_ms(),
                },
                req_id="grant_revoke_in_queue",
            )
            await _drain_session_event_queue(ws_hub, "dev-follow-01")
            rev = await c.post("/api/v1/services/wechat-cs/superbots/revoke", headers=hdr, json={"subscription_id": sub_id})
            assert rev.status_code == 200
        await _wait_follow_wake_idle(ws_hub, "dev-follow-01")
        assert phone2.prepare_calls == []

        dc = await c.post("/api/v1/services/wechat-cs/superbots/device")
        assert dc.status_code == 200
        ap = await c.post(
            "/api/v1/services/wechat-cs/superbots/consent/approve",
            headers=hdr,
            json={"user_code": dc.json()["user_code"], "subscription_id": sub_id},
        )
        assert ap.status_code == 200
        tk = await c.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": dc.json()["device_code"]})
        assert tk.status_code == 200

        sess2 = ws_hub.get_session("dev-follow-01")
        assert sess2 is not None
        sess2.connected_at = datetime.now(timezone.utc) - timedelta(minutes=2)
        sess2.follow_wake_recent_ts.clear()
        clock.sync_min_now()

        async with device_exec_lock.serial_hold("dev-follow-01", "hold:backlog"):
            now_ms = clock.now_ms()
            await phone2.push_event(
                "NOTIFICATION_RECEIVED",
                {
                    "pkg": "com.tencent.mm",
                    "title": "客户0",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "is_group": False,
                    "source_proof": "notification_listener_user_handle",
                    "ts_ms": now_ms,
                },
                req_id="backlog_0",
            )
            await _drain_session_event_queue(ws_hub, "dev-follow-01")
            await phone2.push_event(
                "NOTIFICATION_RECEIVED",
                {
                    "pkg": "com.tencent.mm",
                    "title": "客户1",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "is_group": False,
                    "source_proof": "notification_listener_user_handle",
                    "ts_ms": now_ms - FOLLOW_WAKE_FRESHNESS_MS + 400,
                },
                req_id="backlog_1_expire",
            )
            for idx in range(2, 8):
                await phone2.push_event(
                    "NOTIFICATION_RECEIVED",
                    {
                        "pkg": "com.tencent.mm",
                        "title": f"客户{idx}",
                        "clone_slot": "primary",
                        "wechat_clone_slot": "primary",
                        "android_user_id": 0,
                        "is_clone": False,
                        "is_group": False,
                        "source_proof": "notification_listener_user_handle",
                        "ts_ms": now_ms,
                    },
                    req_id=f"backlog_{idx}",
                )
            await phone2.push_event(
                "NOTIFICATION_RECEIVED",
                {
                    "pkg": "com.tencent.mm",
                    "title": "客户2",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "is_group": False,
                    "source_proof": "notification_listener_user_handle",
                    "ts_ms": now_ms,
                },
                req_id="backlog_2_dup",
            )
            await phone2.push_event(
                "NOTIFICATION_RECEIVED",
                {
                    "pkg": "com.tencent.mm",
                    "title": "客户8",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "is_group": False,
                    "source_proof": "notification_listener_user_handle",
                    "ts_ms": now_ms,
                },
                req_id="backlog_8_dropped",
            )
            await _drain_session_event_queue(ws_hub, "dev-follow-01")
            assert len(sess2.follow_wake_pending) == FOLLOW_WAKE_MAX_PENDING
            clock.advance(1.0)
        await _wait_prepare_count(phone2, 7, timeout=5.0)
        await _wait_follow_wake_idle(ws_hub, "dev-follow-01")
        assert len(phone2.prepare_calls) == 7
        assert [call["display_name"] for call in phone2.prepare_calls] == [
            "客户0",
            "客户2",
            "客户3",
            "客户4",
            "客户5",
            "客户6",
            "客户7",
        ]

        caplog.clear()
        orig_prepare = prep_mod.prepare_verified_private_chat

        async def _raise_secret_runtime(*args, **kwargs):
            raise RuntimeError("DEVICE_BUSY:SECRET_HOLDER_XYZ_999")

        async def _raise_secret_value(*args, **kwargs):
            raise ValueError("SECRET_EXCEPTION_MSG_888")

        clock.sync_min_now()
        sess2.follow_wake_recent_ts.clear()
        monkeypatch.setattr(prep_mod, "prepare_verified_private_chat", _raise_secret_runtime)
        await phone2.push_event(
            "NOTIFICATION_RECEIVED",
            {
                "pkg": "com.tencent.mm",
                "title": "客户0",
                "clone_slot": "primary",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "is_group": False,
                "source_proof": "notification_listener_user_handle",
                "ts_ms": clock.now_ms(),
            },
            req_id="secret_err_1",
        )
        await _wait_follow_wake_idle(ws_hub, "dev-follow-01")
        monkeypatch.setattr(prep_mod, "prepare_verified_private_chat", _raise_secret_value)
        await phone2.push_event(
            "NOTIFICATION_RECEIVED",
            {
                "pkg": "com.tencent.mm",
                "title": "客户1",
                "clone_slot": "primary",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "is_group": False,
                "source_proof": "notification_listener_user_handle",
                "ts_ms": clock.now_ms(),
            },
            req_id="secret_err_2",
        )
        await _wait_follow_wake_idle(ws_hub, "dev-follow-01")
        monkeypatch.setattr(prep_mod, "prepare_verified_private_chat", orig_prepare)
        assert "DEVICE_BUSY" in caplog.text
        assert "FOLLOW_WAKE_ERROR" in caplog.text
        assert "SECRET_HOLDER_XYZ_999" not in caplog.text
        assert "SECRET_EXCEPTION_MSG_888" not in caplog.text
        assert "FOLLOW_WAKE_ERROR" in caplog.text
    finally:
        if phone2 is not None:
            await phone2.close()
        await phone.close()
        device_exec_lock._owners.pop("dev-follow-01", None)
        device_exec_lock._device_queues.pop("dev-follow-01", None)
