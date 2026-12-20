from __future__ import annotations

import asyncio
import json
import socket
from pathlib import Path
from typing import Any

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
    WeChatCsOperatorMessage,
    WeChatCsOperatorPairing,
)
from app.db.session import DatabaseManager
from app.main import create_app
from app.services.wechat_operator_relay import issue_relay_handle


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


class _RealProtocolWsPhone:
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
        self.chat_inputs: dict[tuple[str, str], str] = {}
        self.active_chat_title = ""
        self.active_verified_stable_id = ""
        self.contacts: dict[str, tuple[str, str]] = {}
        self.reveal_verified_in_chat = True
        self.logged_in_wechat_id = "wxid_cs_north"
        self.active_clone_slot = "primary"

    async def connect(self) -> dict[str, Any]:
        self.ws = await websockets.connect(
            f"{self.ws_url}?device_id={self.device_id}",
            additional_headers={"Authorization": f"Bearer {self.token}"},
        )
        self._task = asyncio.create_task(self._recv_loop())
        ack = await self._call(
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
        return ack

    async def close(self) -> None:
        if self._task is not None:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
                pass
        if self.ws is not None:
            await self.ws.close()

    async def push_event(self, event_type: str, payload: dict[str, Any], req_id: str) -> dict[str, Any]:
        return await self._call("event.push", {"type": event_type, "payload": payload}, req_id=req_id)

    async def _call(self, method: str, params: dict[str, Any], req_id: str | None = None) -> dict[str, Any]:
        rid = req_id or f"req_{len(self._pending_acks) + 1}_{method}"
        fut: asyncio.Future[dict[str, Any]] = asyncio.get_running_loop().create_future()
        self._pending_acks[rid] = fut
        await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "method": method, "params": params}))
        return await asyncio.wait_for(fut, timeout=10.0)

    def _obs(self, nodes: list[dict[str, Any]]) -> dict[str, Any]:
        return {
            "pkg": "com.tencent.mm",
            "activity": ".ui.LauncherUI",
            "screen_w": 1080,
            "screen_h": 2400,
            "node_count": len(nodes),
            "active_clone_slot": self.active_clone_slot,
            "logged_in_wechat_id": self.logged_in_wechat_id,
            "stable_contact_id_verified": bool(self.reveal_verified_in_chat and self.active_verified_stable_id),
            "verified_stable_contact_id": self.active_verified_stable_id if self.reveal_verified_in_chat else "",
            "nodes": nodes,
        }

    async def _recv_loop(self) -> None:
        assert self.ws is not None
        async for raw in self.ws:
            frame = json.loads(raw)
            rid = frame.get("id")
            method = frame.get("method")
            if not method and rid and rid in self._pending_acks:
                fut = self._pending_acks.pop(rid)
                if not fut.done():
                    fut.set_result(frame)
                continue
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
                        if act.get("require_verified_stable_contact") and (not self.reveal_verified_in_chat or self.active_verified_stable_id != exp_stable):
                            await self.ws.send(
                                json.dumps(
                                    {
                                        "jsonrpc": "2.0",
                                        "id": rid,
                                        "result": {"ok": False, "error_code": "STABLE_CONTACT_UNVERIFIED", "detail": "blocked locally"},
                                    }
                                )
                            )
                            continue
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
                        q = getattr(self, "_pending_search_query", "")
                        if q in self.contacts:
                            self.active_chat_title, self.active_verified_stable_id = self.contacts[q]
                        self.stage = "chat"
                        await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True}}))
                    elif self.stage == "chat" and x >= 750 and y >= 850:
                        exp_stable = str(act.get("expected_stable_contact_id") or "")
                        if act.get("require_verified_stable_contact") and (not self.reveal_verified_in_chat or self.active_verified_stable_id != exp_stable):
                            await self.ws.send(
                                json.dumps(
                                    {
                                        "jsonrpc": "2.0",
                                        "id": rid,
                                        "result": {"ok": False, "error_code": "STABLE_CONTACT_UNVERIFIED", "detail": "blocked locally"},
                                    }
                                )
                            )
                            continue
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
                    cur_input = self.chat_inputs.get((self.active_chat_title, self.active_verified_stable_id), "")
                    nodes = [
                        _node(text="返回", desc="返回", bounds=[20, 40, 120, 110]),
                        _node(text=self.active_chat_title, bounds=[300, 40, 700, 110]),
                        _node(text=cur_input, hint="输入消息", cls="android.widget.EditText", bounds=[120, 880, 760, 960]),
                        _node(text="发送", cls="android.widget.Button", bounds=[800, 880, 960, 960]),
                    ]
                await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True, "observation": self._obs(nodes)}}))


@pytest.fixture
async def real_device_e2e_env(tmp_path: Path):
    db_path = tmp_path / "real_device_e2e.db"
    orig_db_url = settings.database_url
    orig_boot = settings.bootstrap_demo_data
    orig_llm = settings.llm_api_key
    settings.database_url = f"sqlite+aiosqlite:///{db_path}"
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
            login = await client.post("/api/v1/auth/dev-login", json={"username": "e2e_boss", "role": "user"})
            assert login.status_code == 200
            token = login.json()["access_token"]
            hdr = {"Authorization": f"Bearer {token}"}
            user_id = login.json()["user"]["id"]

            real_tok = "tok_real_phone_01"
            sim_tok = "tok_sim_phone_02"
            async with app.state.db.session_factory() as session:
                session.add(
                    Device(
                        id="dev-real-01",
                        tenant_id="ten_demo",
                        pool_name="standard",
                        owner_user_id=user_id,
                        token_hash=hash_secret(real_tok),
                        device_type="phone",
                        status="offline",
                    )
                )
                session.add(
                    Device(
                        id="dev-sim-02",
                        tenant_id="ten_demo",
                        pool_name="standard",
                        owner_user_id=user_id,
                        token_hash=hash_secret(sim_tok),
                        device_type="phone",
                        status="offline",
                    )
                )
                await session.commit()

            sub_resp = await client.get("/api/v1/services/wechat-cs", headers=hdr)
            assert sub_resp.status_code == 200
            sub_id = sub_resp.json()["subscription"]["id"]
            mcp_token = sub_resp.json().get("new_mcp_token") or (
                await client.post("/api/v1/services/wechat-cs/mcp-token/rotate", headers=hdr, json={"subscription_id": sub_id})
            ).json()["new_mcp_token"]

            await client.put(
                "/api/v1/services/wechat-cs/config",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "bound_device_id": "dev-real-01",
                    "wechat_account_name": "北区客服小灵",
                    "wechat_id": "wxid_cs_north",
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
                "user_id": user_id,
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


@pytest.mark.asyncio
async def test_reject_http_simulated_and_plain_notification_identity_upgrade_e2e(real_device_e2e_env):
    c: httpx.AsyncClient = real_device_e2e_env["client"]
    hdr = real_device_e2e_env["hdr"]
    mcp_hdr = real_device_e2e_env["mcp_hdr"]
    sub_id = real_device_e2e_env["sub_id"]
    db: DatabaseManager = real_device_e2e_env["db"]

    cfg_default = (await c.get(f"/api/v1/services/wechat-cs/operator-relay/config?subscription_id={sub_id}", headers=hdr)).json()
    assert cfg_default["operator_relay"]["enabled"] is False

    inj_resp = await c.post(
        "/api/v1/services/wechat-cs/channel/events/ingest",
        headers=mcp_hdr,
        json={
            "subscription_id": sub_id,
            "customer_name": "林女士",
            "source_msg_id": "inj_spoof_1",
            "content_text": "伪造身份消息",
            "meta": {"identity_confidence": "verified_device", "stable_contact_id_verified": True},
        },
    )
    assert inj_resp.status_code == 403
    assert "DEVICE_WS_EVIDENCE_REQUIRED" in inj_resp.text

    await c.put(
        "/api/v1/services/wechat-cs/operator-relay/config",
        headers=hdr,
        json={"subscription_id": sub_id, "enabled": True, "allow_simulated_identity": False},
    )

    http_op_spoof = (
        await c.post(
            "/api/v1/services/wechat-cs/operator-relay/inbound",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "text": "接管 037",
                "sender_display_name": "王经理",
                "sender_wechat_id": "wxid_wang_mgr",
                "device_id": "dev-real-01",
                "clone_slot": "primary",
                "stable_contact_id": "wxid_wang_mgr",
                "identity_confidence": "verified_device",
                "source_msg_id": "http_spoof_op_1",
            },
        )
    ).json()
    assert http_op_spoof["ok"] is False
    assert http_op_spoof["error_code"] == "DEVICE_WS_EVIDENCE_REQUIRED"

    sim_phone = _RealProtocolWsPhone(
        real_device_e2e_env["ws_url"],
        "dev-sim-02",
        real_device_e2e_env["sim_tok"],
        ["intent", "a11y", "wechat_contact_profile_verify", "simulated_test_device"],
    )
    await sim_phone.connect()
    try:
        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            assert sub is not None
            orig_dev = sub.bound_device_id
            sub.bound_device_id = "dev-sim-02"
            await session.commit()

        sim_verify_ack = await sim_phone.push_event(
            "WECHAT_CONTACT_VERIFIED",
            {
                "role": "customer",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_north",
                "stable_contact_id": "wxid_sim_spoof",
                "stable_contact_id_verified": True,
                "contact_display_name": "林女士",
                "source_proof": "a11y_contact_profile",
            },
            req_id="sim_ctv_1",
        )
        assert sim_verify_ack["result"]["ok"] is False
        assert sim_verify_ack["result"]["error_code"] == "SIMULATED_IDENTITY_FORBIDDEN"

        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            assert sub is not None
            sub.bound_device_id = orig_dev
            await session.commit()
    finally:
        await sim_phone.close()

    real_phone = _RealProtocolWsPhone(
        real_device_e2e_env["ws_url"],
        "dev-real-01",
        real_device_e2e_env["real_tok"],
        ["intent", "a11y", "wechat_contact_profile_verify", "wechat_a11y_chat_backfill"],
    )
    await real_phone.connect()
    try:
        await real_phone.push_event(
            "NOTIFICATION_RECEIVED",
            {
                "pkg": "com.tencent.mm",
                "title": "分身秘密联系人",
                "text": "u999分身通知不得入队",
                "clone_slot": "clone",
                "android_user_id": 999,
                "is_clone": True,
                "source_proof": "notification_listener_user_handle",
                "identity_confidence": "verified_device",
            },
            req_id="clone_notif_1",
        )
        await real_phone.push_event(
            "NOTIFICATION_RECEIVED",
            {
                "pkg": "com.tencent.mm",
                "title": "林女士",
                "text": "普通通知",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "source_proof": "notification_listener_user_handle",
                "stable_contact_id": "wxid_forged_in_notif",
                "identity_confidence": "verified_device",
            },
            req_id="plain_notif_1",
        )
        await asyncio.sleep(0.25)

        ev_list = (await c.get("/api/v1/services/wechat-cs/channel/events?cursor_seq=0", headers=mcp_hdr)).json()["events"]
        assert not any(e["customer_name"] == "分身秘密联系人" for e in ev_list)
        lin_notifs = [e for e in ev_list if e["event_type"] == "notification_hint" and e["customer_name"] == "林女士"]
        assert len(lin_notifs) == 1
        assert lin_notifs[0]["meta"]["identity_confidence"] == "unverified"
        assert lin_notifs[0]["meta"]["stable_contact_id_verified"] is False
        assert lin_notifs[0]["meta"]["stable_contact_id"] == ""
    finally:
        await real_phone.close()


@pytest.mark.asyncio
async def test_real_device_manager_and_customer_verified_paths_and_outbound_guards_e2e(real_device_e2e_env):
    c: httpx.AsyncClient = real_device_e2e_env["client"]
    hdr = real_device_e2e_env["hdr"]
    mcp_hdr = real_device_e2e_env["mcp_hdr"]
    sub_id = real_device_e2e_env["sub_id"]
    db: DatabaseManager = real_device_e2e_env["db"]

    await c.put(
        "/api/v1/services/wechat-cs/operator-relay/config",
        headers=hdr,
        json={"subscription_id": sub_id, "enabled": True, "allow_simulated_identity": False},
    )

    phone = _RealProtocolWsPhone(
        real_device_e2e_env["ws_url"],
        "dev-real-01",
        real_device_e2e_env["real_tok"],
        ["intent", "a11y", "wechat_contact_profile_verify", "wechat_a11y_chat_backfill"],
    )
    phone.contacts["wxid_wang_mgr"] = ("王经理", "wxid_wang_mgr")
    phone.contacts["wxid_lin_cust"] = ("林女士", "wxid_lin_cust")
    await phone.connect()

    try:
        unverified_send = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "unver_cust_1",
                    "customer_name": "林女士",
                    "reply_text": "未核验前不应发出",
                },
            )
        ).json()
        assert unverified_send["ok"] is False
        assert unverified_send["error_code"] == "STABLE_CONTACT_UNVERIFIED"
        assert phone.sent_records == []

        pair_res = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/pairings",
                headers=mcp_hdr,
                json={"subscription_id": sub_id, "expected_operator_display_name": "王经理"},
            )
        ).json()
        pairing_code = pair_res["pairing_code"]
        pairing_id = pair_res["pairing"]["id"]

        await phone.push_event(
            "NOTIFICATION_RECEIVED",
            {
                "pkg": "com.tencent.mm",
                "title": "王经理",
                "text": f"绑定 {pairing_code}",
                "full_text": f"绑定 {pairing_code}",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "is_group": False,
                "source_proof": "notification_listener_user_handle",
                "source_msg_id": "plain_pair_notif_1",
            },
            req_id="plain_pair_1",
        )
        await asyncio.sleep(0.2)
        async with db.session_factory() as session:
            p_after_notif = await session.get(WeChatCsOperatorPairing, pairing_id)
            assert p_after_notif is not None
            assert p_after_notif.status != "device_verified"
            assert p_after_notif.status != "confirmed"

        mgr_verify_payload = {
            "role": "manager",
            "clone_slot": "primary",
            "wechat_clone_slot": "primary",
            "android_user_id": 0,
            "is_clone": False,
            "verified_wechat_id": "wxid_cs_north",
            "stable_contact_id": "wxid_wang_mgr",
            "stable_contact_id_verified": True,
            "contact_display_name": "王经理",
            "pairing_code": pairing_code,
            "source_proof": "a11y_contact_profile",
            "identity_confidence": "verified_device",
            "verification_id": "ctv_mgr_1",
            "dedupe_key": "ctv_mgr_dedupe_1",
        }
        mgr_ack = await phone.push_event("WECHAT_CONTACT_VERIFIED", mgr_verify_payload, req_id="mgr_ctv_1")
        assert mgr_ack["result"]["ok"] is True
        assert mgr_ack["result"]["identity_confidence"] == "verified_device"
        assert mgr_ack["result"]["stable_contact_id_verified"] is True
        assert mgr_ack["result"]["stable_contact_id"] == "wxid_wang_mgr"
        assert mgr_ack["result"]["wechat_clone_slot"] == "primary"

        mgr_dup = await phone.push_event("WECHAT_CONTACT_VERIFIED", mgr_verify_payload, req_id="mgr_ctv_dup")
        assert mgr_dup["result"]["deduplicated"] is True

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

        notice_res = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/notices",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "kind": "binding_test_notice",
                    "text": "真机配对核验测试提醒，无客户数据",
                    "client_request_id": "tn_real_1",
                },
            )
        ).json()
        assert notice_res["ok"] is True
        assert notice_res["delivery_status"] == "ui_displayed"
        assert "wxid_wang_mgr" in phone.search_queries
        assert "王经理" not in phone.search_queries
        assert phone.sent_records[-1] == ("王经理", "wxid_wang_mgr", "真机配对核验测试提醒，无客户数据")

        conf_res = (
            await c.post(
                f"/api/v1/services/wechat-cs/operator-relay/pairings/{pairing_id}/confirm",
                headers=mcp_hdr,
                json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
            )
        ).json()
        assert conf_res["ok"] is True
        assert conf_res["operator_relay"]["binding_state"] == "bound"
        assert conf_res["operator_relay"]["identity_confidence"] == "verified_device"
        assert conf_res["operator_relay"]["stable_contact_id_verified"] is True
        cur_bv = conf_res["binding_version"]

        cust_verify_ack = await phone.push_event(
            "WECHAT_CONTACT_VERIFIED",
            {
                "role": "customer",
                "clone_slot": "primary",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_north",
                "stable_contact_id": "wxid_lin_cust",
                "stable_contact_id_verified": True,
                "contact_display_name": "林女士",
                "source_proof": "a11y_contact_profile",
                "identity_confidence": "verified_device",
                "verification_id": "ctv_cust_1",
                "dedupe_key": "ctv_cust_dedupe_1",
            },
            req_id="cust_ctv_1",
        )
        assert cust_verify_ack["result"]["ok"] is True
        cust_ev_meta = cust_verify_ack["result"]["event"]["meta"]
        assert cust_ev_meta["identity_confidence"] == "verified_device"
        assert cust_ev_meta["stable_contact_id_verified"] is True
        assert cust_ev_meta["stable_contact_id"] == "wxid_lin_cust"
        assert cust_ev_meta["wechat_clone_slot"] == "primary"
        assert cust_ev_meta["binding_version"] == cur_bv

        bkf_ack = await phone.push_event(
            "WECHAT_CHAT_BACKFILL",
            {
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "is_group": False,
                "target_customer_name": "林女士",
                "observed_header_title": "林女士",
                "verified_wechat_id": "wxid_cs_north",
                "source_mode": "real_device_a11y",
                "source_proof": "a11y_chat_visible",
                "capture_consent_mode": "a11y_visible",
                "stable_contact_id": "wxid_lin_cust",
                "stable_contact_id_verified": True,
                "identity_confidence": "verified_device",
                "messages": [
                    {
                        "direction": "inbound",
                        "content_text": "黑色M码今天能发顺丰吗？",
                        "msg_type": "text",
                        "source_msg_id": "bkf_lin_1",
                        "dedupe_key": "bkf:lin:1",
                    }
                ],
            },
            req_id="bkf_lin_verified_1",
        )
        assert bkf_ack["result"]["ok"] is True

        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            assert sub is not None
            await issue_relay_handle(session, sub=sub, customer_name="林女士", round_seq_hint=37)
            await session.commit()

        await phone.push_event(
            "WECHAT_OPERATOR_COMMAND",
            {
                "text": "接管 037",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_north",
                "stable_contact_id": "wxid_wrong_mgr",
                "stable_contact_id_verified": True,
                "contact_display_name": "王经理",
                "source_proof": "a11y_contact_profile",
                "source_msg_id": "op_wrong_wxid_1",
            },
            req_id="op_wrong_1",
        )
        await phone.push_event(
            "NOTIFICATION_RECEIVED",
            {
                "pkg": "com.tencent.mm",
                "title": "王经理",
                "text": "接管 037",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "source_proof": "notification_listener_user_handle",
                "source_msg_id": "op_plain_notif_tk_1",
            },
            req_id="op_plain_1",
        )
        await asyncio.sleep(0.25)

        async with db.session_factory() as session:
            lin_row = (
                await session.execute(
                    select(WeChatCsCustomer).where(
                        WeChatCsCustomer.subscription_id == sub_id,
                        WeChatCsCustomer.customer_name == "林女士",
                    )
                )
            ).scalar_one()
            assert lin_row.human_takeover is False

        await phone.push_event(
            "WECHAT_OPERATOR_COMMAND",
            {
                "text": "接管 037",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_north",
                "stable_contact_id": "wxid_wang_mgr",
                "stable_contact_id_verified": True,
                "contact_display_name": "王经理",
                "source_proof": "a11y_contact_profile",
                "source_msg_id": "op_real_tk_1",
                "deliver_receipt_to_device": True,
            },
            req_id="op_tk_real_1",
        )
        for _ in range(80):
            await asyncio.sleep(0.1)
            if any(rec[0] == "王经理" and "已接管客户" in rec[2] for rec in phone.sent_records):
                break
        async with db.session_factory() as session:
            lin_row = (
                await session.execute(
                    select(WeChatCsCustomer).where(
                        WeChatCsCustomer.subscription_id == sub_id,
                        WeChatCsCustomer.customer_name == "林女士",
                    )
                )
            ).scalar_one()
        assert lin_row.human_takeover is True

        phone.reveal_verified_in_chat = False
        before_blocked_count = len(phone.sent_records)
        await phone.push_event(
            "WECHAT_OPERATOR_COMMAND",
            {
                "text": "回 037 未知联系人状态不应发出",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_north",
                "stable_contact_id": "wxid_wang_mgr",
                "stable_contact_id_verified": True,
                "contact_display_name": "王经理",
                "source_proof": "a11y_contact_profile",
                "source_msg_id": "op_real_rep_blocked_1",
                "deliver_receipt_to_device": False,
            },
            req_id="op_rep_blocked_1",
        )
        for _ in range(80):
            await asyncio.sleep(0.1)
            async with db.session_factory() as session:
                cmd_blk = (
                    await session.execute(
                        select(WeChatCsOperatorCommand).where(
                            WeChatCsOperatorCommand.subscription_id == sub_id,
                            WeChatCsOperatorCommand.source_msg_id == "op_real_rep_blocked_1",
                        )
                    )
                ).scalar_one_or_none()
                if cmd_blk is not None:
                    break
        assert cmd_blk is not None
        assert cmd_blk.error_code == "STABLE_CONTACT_UNVERIFIED"
        assert len(phone.sent_records) == before_blocked_count

        phone.reveal_verified_in_chat = True
        phone.search_queries.clear()
        await phone.push_event(
            "WECHAT_OPERATOR_COMMAND",
            {
                "text": "回 037 今天下午顺丰发出。",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_north",
                "stable_contact_id": "wxid_wang_mgr",
                "stable_contact_id_verified": True,
                "contact_display_name": "王经理",
                "source_proof": "a11y_contact_profile",
                "source_msg_id": "op_real_rep_ok_1",
                "deliver_receipt_to_device": True,
            },
            req_id="op_rep_ok_1",
        )
        for _ in range(80):
            await asyncio.sleep(0.1)
            if any(rec[0] == "王经理" and rec[1] == "wxid_wang_mgr" and "已在客服微信界面显示" in rec[2] for rec in phone.sent_records):
                break
        assert ("林女士", "wxid_lin_cust", "今天下午顺丰发出。") in phone.sent_records
        assert any(rec[0] == "王经理" and rec[1] == "wxid_wang_mgr" and "已在客服微信界面显示" in rec[2] for rec in phone.sent_records)
        assert "wxid_lin_cust" in phone.search_queries
        assert "林女士" not in phone.search_queries

        await phone.push_event(
            "WECHAT_OPERATOR_COMMAND",
            {
                "text": "交还 037",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_north",
                "stable_contact_id": "wxid_wang_mgr",
                "stable_contact_id_verified": True,
                "contact_display_name": "王经理",
                "source_proof": "a11y_contact_profile",
                "source_msg_id": "op_real_rel_1",
                "deliver_receipt_to_device": True,
            },
            req_id="op_rel_ok_1",
        )
        for _ in range(80):
            await asyncio.sleep(0.1)
            if any(rec[0] == "王经理" and "已交还客户" in rec[2] for rec in phone.sent_records):
                break
        async with db.session_factory() as session:
            lin_row = (
                await session.execute(
                    select(WeChatCsCustomer).where(
                        WeChatCsCustomer.subscription_id == sub_id,
                        WeChatCsCustomer.customer_name == "林女士",
                    )
                )
            ).scalar_one()
        assert lin_row.human_takeover is False

        phone.search_queries.clear()
        cust_direct = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "cust_verified_direct_1",
                    "customer_name": "林女士",
                    "reply_text": "单号已生成，请注意查收。",
                },
            )
        ).json()
        assert cust_direct["ok"] is True
        assert cust_direct["outbound"]["status"] == "ui_displayed"
        assert ("林女士", "wxid_lin_cust", "单号已生成，请注意查收。") in phone.sent_records
        assert "wxid_lin_cust" in phone.search_queries
        assert "林女士" not in phone.search_queries

        await c.put(
            "/api/v1/services/wechat-cs/config",
            headers=hdr,
            json={"subscription_id": sub_id, "wechat_id": "wxid_cs_switched"},
        )
        after_rebind = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "after_rebind_blocked_1",
                    "customer_name": "林女士",
                    "reply_text": "换号后不应继续发出",
                },
            )
        ).json()
        assert after_rebind["ok"] is False
        assert after_rebind["error_code"] == "STABLE_CONTACT_UNVERIFIED"
    finally:
        await phone.close()
