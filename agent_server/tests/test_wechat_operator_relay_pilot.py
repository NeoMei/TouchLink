from __future__ import annotations

import asyncio
import json
import socket
from pathlib import Path
from typing import Any

import httpx
import pytest
import uvicorn
from sqlalchemy import select

from app.config import settings
from app.core.protocol import ObservationEnvelope, RpcExecutionResult
from app.db.models import (
    Device,
    ServiceSubscription,
    WeChatCsCustomer,
    WeChatCsEventLog,
    WeChatCsInboundEvent,
    WeChatCsOperatorCommand,
    WeChatCsOperatorMessage,
    WeChatCsOutboundMessage,
    WeChatCsRelaySession,
)
from app.db.session import DatabaseManager
from app.handlers.base import AppGroupConfig, TaskRuntimeContext
from app.handlers.wechat_cs_agent import WeChatCustomerServiceHandler
from app.main import create_app
from app.services.wechat_cs_channel import record_device_notification_event
from app.services.wechat_operator_relay import (
    check_quote_routing_guard,
    issue_relay_handle,
    update_operator_relay_config,
)


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def _make_obs(pkg: str, nodes: list[dict[str, Any]], w: int = 1080, h: int = 2400) -> dict[str, Any]:
    return {
        "pkg": pkg,
        "activity": ".ui.LauncherUI",
        "screen_w": w,
        "screen_h": h,
        "node_count": len(nodes),
        "nodes": nodes,
    }


def _node(text: str = "", desc: str = "", cls: str = "android.widget.TextView", bounds: list[int] | None = None, hint: str = "", flags: list[str] | None = None) -> dict[str, Any]:
    return {
        "cls": cls,
        "res": "",
        "text": text,
        "desc": desc,
        "hint": hint,
        "bounds": bounds or [100, 100, 400, 180],
        "flags": flags or [],
    }


class _SimulatedAndroidWs:
    """Simulated Android JSON-RPC peer plugged into the REAL `DeviceWsHub`."""

    def __init__(
        self,
        hub,
        device_id: str,
        *,
        chat_title: str = "林女士",
        ambiguous_search: bool = False,
        drop_after_tap: bool = False,
    ) -> None:
        self.hub = hub
        self.device_id = device_id
        self.chat_title = chat_title
        self.ambiguous_search = ambiguous_search
        self.drop_after_tap = drop_after_tap
        self.rpc_log: list[tuple[str, dict[str, Any]]] = []
        self.typed_texts: list[str] = []
        self.tap_count = 0
        self.stage = "home"
        self.last_typed = ""
        self.chat_inputs: dict[str, str] = {}
        self.session = None

    async def attach(self):
        self.session = await self.hub.attach(self.device_id, self)
        self.hub.mark_registered(self.device_id, protocol_version="1.1", supported_methods=["action.exec", "observe.snapshot"])
        return self.session

    async def detach(self):
        if self.session is not None:
            await self.hub.detach(self.device_id, self.session)

    async def send_json(self, payload: dict[str, Any]) -> None:
        req_id = payload.get("id")
        method = payload.get("method", "")
        params = payload.get("params") or {}
        self.rpc_log.append((method, params))

        if method == "action.exec":
            act = params.get("action") or {}
            atype = act.get("type")
            if atype == "open_app":
                self.stage = "home"
                self.hub.resolve_response(self.device_id, {"jsonrpc": "2.0", "id": req_id, "result": {"ok": True, "executor_actual": "intent"}})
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
                self.hub.resolve_response(self.device_id, {"jsonrpc": "2.0", "id": req_id, "result": {"ok": True, "executor_actual": "a11y"}})
                return
            if atype == "tap":
                x, y = int(act.get("x") or 0), int(act.get("y") or 0)
                if self.stage == "home" and x >= 700 and y <= 200:
                    self.stage = "search"
                    self.hub.resolve_response(self.device_id, {"jsonrpc": "2.0", "id": req_id, "result": {"ok": True, "executor_actual": "a11y"}})
                    return
                if self.stage == "search_results":
                    self.stage = "chat"
                    self.hub.resolve_response(self.device_id, {"jsonrpc": "2.0", "id": req_id, "result": {"ok": True, "executor_actual": "a11y"}})
                    return
                if self.stage == "chat" and x >= 750 and y >= 850:
                    self.tap_count += 1
                    if self.drop_after_tap:
                        await self.detach()
                        return
                    sent_text = self.chat_inputs.pop(self.chat_title, "")
                    obs_nodes = [
                        _node(text="返回", desc="返回", bounds=[20, 40, 120, 110]),
                        _node(text=self.chat_title, bounds=[300, 40, 700, 110]),
                    ]
                    if sent_text:
                        obs_nodes.append(_node(text=sent_text, bounds=[400, 600, 950, 700]))
                    obs_nodes.extend(
                        [
                            _node(text="", hint="输入消息", cls="android.widget.EditText", bounds=[120, 880, 760, 960]),
                            _node(text="发送", cls="android.widget.Button", bounds=[800, 880, 960, 960]),
                        ]
                    )
                    obs = _make_obs("com.tencent.mm", obs_nodes)
                    self.hub.resolve_response(
                        self.device_id,
                        {"jsonrpc": "2.0", "id": req_id, "result": {"ok": True, "executor_actual": "a11y", "observation": obs}},
                    )
                    return
                self.hub.resolve_response(self.device_id, {"jsonrpc": "2.0", "id": req_id, "result": {"ok": True, "executor_actual": "a11y"}})
                return

        if method == "observe.snapshot":
            if self.stage == "home":
                obs = _make_obs(
                    "com.tencent.mm",
                    [
                        _node(text="微信", bounds=[60, 40, 260, 110]),
                        _node(desc="搜索", bounds=[860, 40, 960, 110]),
                        _node(text="微信", bounds=[60, 920, 200, 980]),
                    ],
                )
            elif self.stage == "search":
                obs = _make_obs("com.tencent.mm", [_node(hint="搜索", cls="android.widget.EditText", bounds=[120, 60, 850, 130])])
            elif self.stage == "search_results":
                if self.ambiguous_search:
                    obs = _make_obs(
                        "com.tencent.mm",
                        [
                            _node(text="联系人", bounds=[60, 180, 300, 230]),
                            _node(text=self.chat_title, bounds=[140, 260, 760, 330]),
                            _node(text=self.chat_title, bounds=[140, 420, 760, 490]),
                        ],
                    )
                else:
                    obs = _make_obs(
                        "com.tencent.mm",
                        [
                            _node(text="联系人", bounds=[60, 180, 300, 230]),
                            _node(text=self.chat_title, bounds=[140, 260, 760, 330]),
                        ],
                    )
            else:
                cur_input = self.chat_inputs.get(self.chat_title, "")
                obs = _make_obs(
                    "com.tencent.mm",
                    [
                        _node(text="返回", desc="返回", bounds=[20, 40, 120, 110]),
                        _node(text=self.chat_title, bounds=[300, 40, 700, 110]),
                        _node(text=cur_input, hint="输入消息", cls="android.widget.EditText", bounds=[120, 880, 760, 960]),
                        _node(text="发送", cls="android.widget.Button", bounds=[800, 880, 960, 960]),
                    ],
                )
            self.hub.resolve_response(self.device_id, {"jsonrpc": "2.0", "id": req_id, "result": {"ok": True, "observation": obs}})
            return

        self.hub.resolve_response(self.device_id, {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32601, "message": method}})


@pytest.fixture
async def relay_env(tmp_path: Path):
    db_path = tmp_path / "relay_pilot.db"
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
            login = await client.post("/api/v1/auth/dev-login", json={"username": "pilot_boss", "role": "user"})
            assert login.status_code == 200, login.text
            token = login.json()["access_token"]
            hdr = {"Authorization": f"Bearer {token}"}
            user_id = login.json()["user"]["id"]

            # Seed dedicated device and secondary online decoy device (must NEVER be used as fallback!)
            async with app.state.db.session_factory() as session:
                session.add(Device(id="dev-cs-01", tenant_id="ten_demo", pool_name="standard", owner_user_id=user_id, token_hash="h_dev1", device_type="phone", status="idle"))
                session.add(Device(id="dev-decoy-02", tenant_id="ten_demo", pool_name="standard", owner_user_id=user_id, token_hash="h_dev2", device_type="phone", status="idle"))
                await session.commit()

            sub_resp = await client.get("/api/v1/services/wechat-cs", headers=hdr)
            assert sub_resp.status_code == 200, sub_resp.text
            sub_id = sub_resp.json()["subscription"]["id"]
            mcp_token = sub_resp.json().get("new_mcp_token") or ""
            if not mcp_token:
                rot = await client.post(
                    "/api/v1/services/wechat-cs/mcp-token/rotate",
                    headers=hdr,
                    json={"subscription_id": sub_id},
                )
                assert rot.status_code == 200, rot.text
                mcp_token = rot.json()["new_mcp_token"]

            cfg_r = await client.put(
                "/api/v1/services/wechat-cs/config",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "bound_device_id": "dev-cs-01",
                    "wechat_account_name": "北区客服小灵",
                    "wechat_id": "wxid_cs_north",
                    "wechat_clone_slot": "primary",
                    "mode": "hybrid",
                    "auto_reply_enabled": True,
                },
            )

            yield {
                "app": app,
                "db": app.state.db,
                "ws_hub": app.state.ws_hub,
                "client": client,
                "hdr": hdr,
                "mcp_hdr": {"Authorization": f"Bearer {mcp_token}"},
                "user_id": user_id,
                "sub_id": sub_id,
            }
    finally:
        server.should_exit = True
        await srv_task
        settings.database_url = orig_db_url
        settings.bootstrap_demo_data = orig_boot
        settings.llm_api_key = orig_llm


async def _enable_simulated_operator(env: dict[str, Any], *, allow_sim: bool = True) -> dict[str, Any]:
    resp = await env["client"].put(
        "/api/v1/services/wechat-cs/operator-relay/config",
        headers=env["hdr"],
        json={
            "subscription_id": env["sub_id"],
            "enabled": True,
            "operator_id": "op_wang",
            "operator_display_name": "王经理",
            "operator_wechat_id": "wxid_wang_mgr",
            "binding_state": "bound",
            "identity_confidence": "simulated",
            "allow_simulated_identity": allow_sim,
        },
    )
    assert resp.status_code == 200, resp.text
    return resp.json()


@pytest.mark.asyncio
async def test_operator_relay_default_off_and_simulated_identity_rejected_by_default(relay_env):
    c = relay_env["client"]
    hdr = relay_env["hdr"]
    sub_id = relay_env["sub_id"]

    # 1. Default OFF
    cfg_r = await c.get(f"/api/v1/services/wechat-cs/operator-relay/config?subscription_id={sub_id}", headers=hdr)
    assert cfg_r.status_code == 200
    assert cfg_r.json()["operator_relay"]["enabled"] is False
    assert cfg_r.json()["operator_relay"]["allow_simulated_identity"] is False
    assert cfg_r.json()["quote_routing_status"] == "blocked_pending_real_device_verification"

    # Inbound command while OFF does nothing
    off_r = await c.post(
        "/api/v1/services/wechat-cs/operator-relay/inbound",
        headers=hdr,
        json={
            "subscription_id": sub_id,
            "text": "接管 037",
            "sender_display_name": "王经理",
            "sender_wechat_id": "wxid_wang_mgr",
            "device_id": "dev-cs-01",
            "clone_slot": "primary",
            "identity_confidence": "simulated",
        },
    )
    assert off_r.status_code == 200
    assert off_r.json()["status"] == "disabled"
    assert off_r.json()["error_code"] == "OPERATOR_RELAY_DISABLED"

    # 2. Enabled, but `allow_simulated_identity=False` -> simulated evidence MUST be blocked!
    await _enable_simulated_operator(relay_env, allow_sim=False)
    sim_blk = await c.post(
        "/api/v1/services/wechat-cs/operator-relay/inbound",
        headers=hdr,
        json={
            "subscription_id": sub_id,
            "text": "接管 037",
            "sender_display_name": "王经理",
            "sender_wechat_id": "wxid_wang_mgr",
            "device_id": "dev-cs-01",
            "clone_slot": "primary",
            "source_msg_id": "m_sim_blocked_1",
            "identity_confidence": "simulated",
        },
    )
    assert sim_blk.json()["ok"] is False
    assert sim_blk.json()["error_code"] == "SIMULATED_IDENTITY_FORBIDDEN"


@pytest.mark.asyncio
async def test_operator_relay_shortcode_lifecycle_body_only_and_dual_customer_interleave(relay_env):
    c = relay_env["client"]
    hdr = relay_env["hdr"]
    mcp_hdr = relay_env["mcp_hdr"]
    sub_id = relay_env["sub_id"]
    db: DatabaseManager = relay_env["db"]
    hub = relay_env["ws_hub"]

    await _enable_simulated_operator(relay_env, allow_sim=True)
    sim_dev = _SimulatedAndroidWs(hub, "dev-cs-01", chat_title="林女士")
    await sim_dev.attach()
    try:
        # Issue handle 037 for Customer A (林女士)
        h_resp = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=hdr,
            json={"subscription_id": sub_id, "customer_name": "林女士", "round_seq_hint": 37},
        )
        assert h_resp.status_code == 201
        handle_037 = h_resp.json()["handle"]
        assert handle_037["handle_code"] == "037"
        assert handle_037["real_device_verified"] is False

        # Pre-seed an inbound message with sensitive phone + queued AI outbound for 林女士
        await c.post(
            "/api/v1/services/wechat-cs/channel/events/ingest",
            headers=mcp_hdr,
            json={"customer_name": "林女士", "source_msg_id": "a_in_1", "content_text": "订单有问题，手机 13812345678"},
        )
        async with db.session_factory() as session:
            session.add(
                WeChatCsOutboundMessage(
                    subscription_id=sub_id,
                    user_id=relay_env["user_id"],
                    client_request_id="ai_queued_before_takeover",
                    customer_name="林女士",
                    reply_text="AI旧草稿",
                    status="queued",
                    delivery_confidence="pending",
                )
            )
            await session.commit()

        # 1. `接管 037`
        tk = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/inbound",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "text": "接管 037",
                    "sender_display_name": "王经理",
                    "sender_wechat_id": "wxid_wang_mgr",
                    "device_id": "dev-cs-01",
                    "clone_slot": "primary",
                    "source_msg_id": "op_cmd_tk_1",
                    "identity_confidence": "simulated",
                },
            )
        ).json()
        assert tk["ok"] is True
        assert tk["cancelled_queued_count"] == 1
        assert tk["handle"]["status"] == "active_takeover"

        # 2. While 林女士 is taken over:
        #    (a) Ordinary AI/external_agent send MUST be blocked by HUMAN_TAKEOVER
        ai_blk = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={"client_request_id": "ext_blocked_1", "customer_name": "林女士", "reply_text": "AI不应发出"},
            )
        ).json()
        assert ai_blk["ok"] is False
        assert ai_blk["error_code"] == "HUMAN_TAKEOVER"

        #    (b) Patrol opens 林女士 -> collects new message, forwards to operator, sends ZERO AI reply!
        handler = WeChatCustomerServiceHandler(db_override=db)
        task_ctx = TaskRuntimeContext(
            task_id="tsk_interleave",
            tenant_id="ten_demo",
            app_group_code="wechat_cs_agent",
            device_id="dev-cs-01",
            step_count=1,
            input_payload={"subscription_id": sub_id, "user_id": relay_env["user_id"], "dry_run": False, "max_replies": 3},
            context_state={
                "stage": "read_and_reply",
                "active_customer": "林女士",
                "visited_customers": ["林女士"],
                "preview_text": "我急着换尺码，麻烦王经理看下",
            },
        )
        group_cfg = AppGroupConfig(code="wechat_cs_agent", name="CS", target_packages=["com.tencent.mm"], policy={}, handler_type="wechat_cs_agent", handler_config={})
        obs_a = ObservationEnvelope(
            pkg="com.tencent.mm",
            screen_w=1080,
            screen_h=2400,
            node_count=3,
            nodes=[
                {"text": "返回", "desc": "返回", "bounds": [20, 40, 120, 110]},
                {"text": "林女士", "bounds": [300, 40, 700, 110]},
                {"text": "我急着换尺码，麻烦王经理看下", "bounds": [80, 350, 700, 430]},
            ],
        )
        dec_a = await handler.on_observation(task_ctx, group_cfg, obs_a, RpcExecutionResult(ok=True))
        assert dec_a.directive["action"]["type"] == "press_back"

        #    (c) Customer B (周先生) is NOT taken over -> agent continues serving 周先生 normally!
        task_b = TaskRuntimeContext(
            task_id="tsk_interleave_b",
            tenant_id="ten_demo",
            app_group_code="wechat_cs_agent",
            device_id="dev-cs-01",
            step_count=1,
            input_payload={"subscription_id": sub_id, "user_id": relay_env["user_id"], "dry_run": True, "max_replies": 3},
            context_state={
                "stage": "read_and_reply",
                "active_customer": "周先生",
                "visited_customers": ["周先生"],
                "preview_text": "请问多少钱",
            },
        )
        obs_b = ObservationEnvelope(
            pkg="com.tencent.mm",
            screen_w=1080,
            screen_h=2400,
            node_count=3,
            nodes=[
                {"text": "返回", "desc": "返回", "bounds": [20, 40, 120, 110]},
                {"text": "周先生", "bounds": [300, 40, 700, 110]},
                {"text": "请问多少钱", "bounds": [80, 350, 700, 430]},
            ],
        )
        dec_b = await handler.on_observation(task_b, group_cfg, obs_b, RpcExecutionResult(ok=True))
        assert dec_b.context_patch["handled"][0]["reply"] != ""
        assert dec_b.context_patch["handled"][0].get("skipped") is not True

        #    (d) Verify 林女士's new message WAS collected and forwarded to Wang Manager!
        async with db.session_factory() as session:
            ev_a = list(
                (await session.execute(select(WeChatCsInboundEvent).where(WeChatCsInboundEvent.subscription_id == sub_id, WeChatCsInboundEvent.customer_name == "林女士", WeChatCsInboundEvent.event_type == "inbound_message"))).scalars().all()
            )
            assert any("我急着换尺码" in e.content_text for e in ev_a)
            op_msgs = list((await session.execute(select(WeChatCsOperatorMessage).where(WeChatCsOperatorMessage.subscription_id == sub_id, WeChatCsOperatorMessage.direction == "outbound"))).scalars().all())
            assert any("[037]" in m.content_text and "我急着换尺码" in m.content_text for m in op_msgs)

        # 3. `记录 037` -> explicitly reports source, partial coverage, gaps, redacted phone
        hist = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/inbound",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "text": "记录 037",
                    "sender_display_name": "王经理",
                    "sender_wechat_id": "wxid_wang_mgr",
                    "device_id": "dev-cs-01",
                    "clone_slot": "primary",
                    "source_msg_id": "op_cmd_hist_1",
                    "identity_confidence": "simulated",
                },
            )
        ).json()
        assert hist["ok"] is True
        assert hist["history"]["coverage"] == "partial"
        assert hist["history"]["is_complete_wechat_history"] is False
        assert "pre_binding_history_unavailable" in hist["history"]["gaps"]
        assert "138****5678" in hist["response_text"]
        assert "13812345678" not in hist["response_text"]

        # 4. Bare text without handle MUST be blocked (never default to most recent customer!)
        bare = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/inbound",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "text": "好的马上处理",
                    "sender_display_name": "王经理",
                    "sender_wechat_id": "wxid_wang_mgr",
                    "device_id": "dev-cs-01",
                    "clone_slot": "primary",
                    "source_msg_id": "op_cmd_bare_1",
                    "identity_confidence": "simulated",
                },
            )
        ).json()
        assert bare["ok"] is False
        assert bare["error_code"] == "HANDLE_REQUIRED"
        assert sim_dev.tap_count == 0

        # 5. `回 037 正文` -> sends ONLY body text, NEVER releases takeover!
        rep = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/inbound",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "text": "回 037 您好，我已帮您登记换码",
                    "sender_display_name": "王经理",
                    "sender_wechat_id": "wxid_wang_mgr",
                    "device_id": "dev-cs-01",
                    "clone_slot": "primary",
                    "source_msg_id": "op_cmd_rep_1",
                    "identity_confidence": "simulated",
                },
            )
        ).json()
        assert rep["ok"] is True
        assert rep["status"] == "ui_displayed"
        assert rep["outbound"]["delivery_confidence"] == "ui_verified"
        assert rep["outbound"]["verification"]["operator_relay"]["real_device_verified"] is False
        assert sim_dev.typed_texts == ["您好，我已帮您登记换码"]
        assert "037" not in sim_dev.typed_texts[0]
        assert "王经理" not in sim_dev.typed_texts[0]

        async with db.session_factory() as session:
            cust_a = (await session.execute(select(WeChatCsCustomer).where(WeChatCsCustomer.subscription_id == sub_id, WeChatCsCustomer.customer_name == "林女士"))).scalar_one()
            assert cust_a.human_takeover is True
            release_logs = list(
                (await session.execute(select(WeChatCsEventLog).where(WeChatCsEventLog.subscription_id == sub_id, WeChatCsEventLog.action_taken == "takeover_release"))).scalars().all()
            )
            assert release_logs == []

        # 6. Duplicate `回 037` command -> deduplicated, zero second tap!
        dup = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/inbound",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "text": "回 037 您好，我已帮您登记换码",
                    "sender_display_name": "王经理",
                    "sender_wechat_id": "wxid_wang_mgr",
                    "device_id": "dev-cs-01",
                    "clone_slot": "primary",
                    "source_msg_id": "op_cmd_rep_1",
                    "identity_confidence": "simulated",
                },
            )
        ).json()
        assert dup["status"] == "deduplicated"
        assert sim_dev.tap_count == 1

        # 7. `交还 037` -> closes handle permanently; late `回 037` MUST fail STALE_HANDLE!
        rel = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/inbound",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "text": "交还 037",
                    "sender_display_name": "王经理",
                    "sender_wechat_id": "wxid_wang_mgr",
                    "device_id": "dev-cs-01",
                    "clone_slot": "primary",
                    "source_msg_id": "op_cmd_rel_1",
                    "identity_confidence": "simulated",
                },
            )
        ).json()
        assert rel["ok"] is True
        assert rel["handle"]["status"] == "released"

        late = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/inbound",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "text": "回 037 迟到的消息",
                    "sender_display_name": "王经理",
                    "sender_wechat_id": "wxid_wang_mgr",
                    "device_id": "dev-cs-01",
                    "clone_slot": "primary",
                    "source_msg_id": "op_cmd_late_1",
                    "identity_confidence": "simulated",
                },
            )
        ).json()
        assert late["ok"] is False
        assert late["error_code"] == "STALE_HANDLE"
        assert sim_dev.tap_count == 1
    finally:
        await sim_dev.detach()


@pytest.mark.asyncio
async def test_operator_isolation_loop_suppression_impersonation_and_quote_block(relay_env):
    c = relay_env["client"]
    hdr = relay_env["hdr"]
    mcp_hdr = relay_env["mcp_hdr"]
    sub_id = relay_env["sub_id"]
    db: DatabaseManager = relay_env["db"]

    await _enable_simulated_operator(relay_env, allow_sim=True)
    async with db.session_factory() as session:
        sub = await session.get(ServiceSubscription, sub_id)
        h = await issue_relay_handle(session, sub=sub, customer_name="林女士", round_seq_hint=37)
        await session.commit()
        assert h.handle_code == "037"

    # 1. Operator notification diverted AWAY from customer table / inbound event queue / patrol wake-up!
    woke = await record_device_notification_event(
        db,
        device_id="dev-cs-01",
        pkg="com.tencent.mm",
        title="王经理",
        text="接管 037",
        ts_ms=1766210000000,
        payload={
            "clone_slot": "primary",
            "sender_wechat_id": "wxid_wang_mgr",
            "source_msg_id": "notif_op_tk_1",
            "identity_confidence": "simulated",
        },
    )
    assert woke == []
    async with db.session_factory() as session:
        op_in_customers = (
            await session.execute(select(WeChatCsCustomer).where(WeChatCsCustomer.subscription_id == sub_id, WeChatCsCustomer.customer_name == "王经理"))
        ).scalar_one_or_none()
        assert op_in_customers is None
        op_in_events = list(
            (await session.execute(select(WeChatCsInboundEvent).where(WeChatCsInboundEvent.subscription_id == sub_id, WeChatCsInboundEvent.customer_name == "王经理"))).scalars().all()
        )
        assert op_in_events == []

    # 2. Loop suppression: re-delivering our own system receipt MUST be dropped!
    async with db.session_factory() as session:
        last_receipt = (
            await session.execute(select(WeChatCsOperatorMessage).where(WeChatCsOperatorMessage.subscription_id == sub_id, WeChatCsOperatorMessage.direction == "outbound").order_by(WeChatCsOperatorMessage.created_at.desc()).limit(1))
        ).scalar_one()
        receipt_txt = last_receipt.content_text
    loop_r = (
        await c.post(
            "/api/v1/services/wechat-cs/operator-relay/inbound",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "text": receipt_txt,
                "sender_display_name": "王经理",
                "sender_wechat_id": "wxid_wang_mgr",
                "device_id": "dev-cs-01",
                "clone_slot": "primary",
                "source_msg_id": "echo_msg_1",
                "identity_confidence": "simulated",
            },
        )
    ).json()
    assert loop_r["status"] == "loop_suppressed"

    # 3. Spoofed display name / wrong wxid / missing slot / unauthorized -> REJECTED!
    spoof = (
        await c.post(
            "/api/v1/services/wechat-cs/operator-relay/inbound",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "text": "回 037 攻击消息",
                "sender_display_name": "王经理",
                "sender_wechat_id": "wxid_evil_spoof",
                "device_id": "dev-cs-01",
                "clone_slot": "primary",
                "source_msg_id": "op_spoof_1",
                "identity_confidence": "simulated",
            },
        )
    ).json()
    assert spoof["ok"] is False
    assert spoof["error_code"] == "OPERATOR_IDENTITY_MISMATCH"

    no_slot = (
        await c.post(
            "/api/v1/services/wechat-cs/operator-relay/inbound",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "text": "记录 037",
                "sender_display_name": "王经理",
                "sender_wechat_id": "wxid_wang_mgr",
                "device_id": "dev-cs-01",
                "clone_slot": "",
                "source_msg_id": "op_noslot_1",
                "identity_confidence": "simulated",
            },
        )
    ).json()
    assert no_slot["ok"] is False
    assert no_slot["error_code"] == "ACCOUNT_SLOT_MISSING"

    # 4. Customer trying to inject `交还 037` in customer chat MUST NOT trigger operator command!
    await c.post(
        "/api/v1/services/wechat-cs/channel/events/ingest",
        headers=mcp_hdr,
        json={"customer_name": "林女士", "source_msg_id": "cust_inject_1", "content_text": "交还 037"},
    )
    async with db.session_factory() as session:
        cust_a = (await session.execute(select(WeChatCsCustomer).where(WeChatCsCustomer.subscription_id == sub_id, WeChatCsCustomer.customer_name == "林女士"))).scalar_one()
        assert cust_a.human_takeover is True

    # 5. Native WeChat quote routing guard ALWAYS blocks lacking verified_device evidence!
    q_ok, q_code, _, q_missing = check_quote_routing_guard(
        is_quote_reply=True,
        quoted_msg_id="q_123",
        quoted_sender_account="wxid_cust_a",
        clone_slot="primary",
        identity_confidence="simulated",
    )
    assert q_ok is False
    assert q_code == "QUOTE_ROUTING_BLOCKED"
    assert "verified_device_identity" in q_missing

    quote_r = (
        await c.post(
            "/api/v1/services/wechat-cs/operator-relay/inbound",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "text": "好的马上处理",
                "sender_display_name": "王经理",
                "sender_wechat_id": "wxid_wang_mgr",
                "device_id": "dev-cs-01",
                "clone_slot": "primary",
                "source_msg_id": "op_quote_1",
                "identity_confidence": "simulated",
                "is_quote_reply": True,
                "quoted_msg_id": "",
                "quoted_sender_account": "",
            },
        )
    ).json()
    assert quote_r["ok"] is False
    assert quote_r["command_kind"] == "quote_blocked"
    assert quote_r["error_code"] == "QUOTE_ROUTING_BLOCKED"
    assert quote_r["real_device_verification_required"] is True


@pytest.mark.asyncio
async def test_operator_relay_ambiguous_offline_unknown_and_rebind_invalidates(relay_env):
    c = relay_env["client"]
    hdr = relay_env["hdr"]
    sub_id = relay_env["sub_id"]
    db: DatabaseManager = relay_env["db"]
    hub = relay_env["ws_hub"]

    await _enable_simulated_operator(relay_env, allow_sim=True)
    async with db.session_factory() as session:
        sub = await session.get(ServiceSubscription, sub_id)
        await issue_relay_handle(session, sub=sub, customer_name="张伟", round_seq_hint=37)
        await session.commit()

    # Takeover 037
    tk = (
        await c.post(
            "/api/v1/services/wechat-cs/operator-relay/inbound",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "text": "接管 037",
                "sender_display_name": "王经理",
                "sender_wechat_id": "wxid_wang_mgr",
                "device_id": "dev-cs-01",
                "clone_slot": "primary",
                "source_msg_id": "amb_tk_1",
                "identity_confidence": "simulated",
            },
        )
    ).json()
    assert tk["ok"] is True

    # 1. Bound device offline while decoy phone `dev-decoy-02` IS online -> MUST fail DEVICE_OFFLINE!
    decoy = _SimulatedAndroidWs(hub, "dev-decoy-02", chat_title="张伟")
    await decoy.attach()
    try:
        off_rep = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/inbound",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "text": "回 037 测试离线",
                    "sender_display_name": "王经理",
                    "sender_wechat_id": "wxid_wang_mgr",
                    "device_id": "dev-cs-01",
                    "clone_slot": "primary",
                    "source_msg_id": "amb_off_1",
                    "identity_confidence": "simulated",
                },
            )
        ).json()
        assert off_rep["ok"] is False
        assert off_rep["error_code"] == "DEVICE_OFFLINE"
        assert decoy.rpc_log == []
    finally:
        await decoy.detach()

    # 2. Ambiguous search results (same-name 张伟) -> blocked, zero send!
    sim_amb = _SimulatedAndroidWs(hub, "dev-cs-01", chat_title="张伟", ambiguous_search=True)
    await sim_amb.attach()
    try:
        amb_rep = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/inbound",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "text": "回 037 测试重名",
                    "sender_display_name": "王经理",
                    "sender_wechat_id": "wxid_wang_mgr",
                    "device_id": "dev-cs-01",
                    "clone_slot": "primary",
                    "source_msg_id": "amb_dup_1",
                    "identity_confidence": "simulated",
                },
            )
        ).json()
        assert amb_rep["ok"] is False
        assert amb_rep["error_code"] == "AMBIGUOUS_CUSTOMER"
        assert sim_amb.tap_count == 0
    finally:
        await sim_amb.detach()

    # Re-takeover fresh handle after safety pause bumped takeover_version
    async with db.session_factory() as session:
        sub = await session.get(ServiceSubscription, sub_id)
        h2 = await issue_relay_handle(session, sub=sub, customer_name="张伟", round_seq_hint=38)
        await session.commit()
        assert h2.handle_code == "038"
    await c.post(
        "/api/v1/services/wechat-cs/operator-relay/inbound",
        headers=hdr,
        json={
            "subscription_id": sub_id,
            "text": "接管 038",
            "sender_display_name": "王经理",
            "sender_wechat_id": "wxid_wang_mgr",
            "device_id": "dev-cs-01",
            "clone_slot": "primary",
            "source_msg_id": "amb_tk_2",
            "identity_confidence": "simulated",
        },
    )

    # 3. Disconnect after tapping Send -> `send_unknown` (`unknown`, `retry_allowed=False`), no blind retry!
    sim_drop = _SimulatedAndroidWs(hub, "dev-cs-01", chat_title="张伟", drop_after_tap=True)
    await sim_drop.attach()
    unk_rep = (
        await c.post(
            "/api/v1/services/wechat-cs/operator-relay/inbound",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "text": "回 038 断线测试",
                "sender_display_name": "王经理",
                "sender_wechat_id": "wxid_wang_mgr",
                "device_id": "dev-cs-01",
                "clone_slot": "primary",
                "source_msg_id": "amb_unk_1",
                "identity_confidence": "simulated",
            },
        )
    ).json()
    assert unk_rep["ok"] is False, unk_rep
    assert unk_rep["status"] == "send_unknown", f"FULL={unk_rep}"
    assert unk_rep["outbound"]["status"] == "unknown"
    assert unk_rep["outbound"]["retry_allowed"] is False
    assert sim_drop.tap_count == 1

    # 4. Rebinding operator invalidates active handle 038 immediately!
    rebind_r = await c.put(
        "/api/v1/services/wechat-cs/operator-relay/config",
        headers=hdr,
        json={"subscription_id": sub_id, "operator_wechat_id": "wxid_li_mgr"},
    )
    assert rebind_r.status_code == 200
    assert rebind_r.json()["invalidated_handle_count"] >= 1
    assert rebind_r.json()["operator_relay"]["binding_state"] == "unbound"
    assert rebind_r.json()["operator_relay"]["identity_confidence"] == "unverified"

    unbound_after_rebind = (
        await c.post(
            "/api/v1/services/wechat-cs/operator-relay/inbound",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "text": "回 038 换绑后未重新配对",
                "sender_display_name": "王经理",
                "sender_wechat_id": "wxid_li_mgr",
                "device_id": "dev-cs-01",
                "clone_slot": "primary",
                "source_msg_id": "amb_rebind_unbound_1",
                "identity_confidence": "simulated",
            },
        )
    ).json()
    assert unbound_after_rebind["ok"] is False
    assert unbound_after_rebind["error_code"] == "OPERATOR_UNBOUND"

    await c.put(
        "/api/v1/services/wechat-cs/operator-relay/config",
        headers=hdr,
        json={
            "subscription_id": sub_id,
            "operator_wechat_id": "wxid_li_mgr",
            "binding_state": "bound",
            "identity_confidence": "simulated",
            "allow_simulated_identity": True,
        },
    )

    stale_after_rebind = (
        await c.post(
            "/api/v1/services/wechat-cs/operator-relay/inbound",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "text": "回 038 换绑后迟到",
                "sender_display_name": "王经理",
                "sender_wechat_id": "wxid_li_mgr",
                "device_id": "dev-cs-01",
                "clone_slot": "primary",
                "source_msg_id": "amb_rebind_1",
                "identity_confidence": "simulated",
            },
        )
    ).json()
    assert stale_after_rebind["ok"] is False
    assert stale_after_rebind["error_code"] == "STALE_HANDLE"


class _RoutingSimulatedAndroidWs(_SimulatedAndroidWs):
    """Simulated Android phone tracking exact chat target selected via search."""

    def __init__(self, hub: Any, device_id: str) -> None:
        super().__init__(hub, device_id, chat_title="")
        self.sent_records: list[tuple[str, str]] = []
        self.current_target = ""

    async def send_json(self, payload: dict[str, Any]) -> None:
        method = payload.get("method", "")
        params = payload.get("params") or {}
        if method == "action.exec":
            act = params.get("action") or {}
            atype = act.get("type")
            if atype == "set_text":
                txt = str(act.get("text") or "")
                if self.stage == "search":
                    self.current_target = txt
                    self.chat_title = txt
                elif self.stage == "chat":
                    self.sent_records.append((self.current_target, txt))
        await super().send_json(payload)


@pytest.mark.asyncio
async def test_notification_operator_receipt_pagination_gap_and_guards(relay_env):
    from app.services.wechat_operator_relay import (
        _format_history_receipt,
        build_customer_history_report,
        send_operator_receipt,
    )

    sub_id = relay_env["sub_id"]
    db: DatabaseManager = relay_env["db"]
    hub = relay_env["ws_hub"]

    await _enable_simulated_operator(relay_env, allow_sim=True)

    # Seed 10 history events for fictional inventory inquiry customer 林小姐 + handle 002
    async with db.session_factory() as session:
        sub = await session.get(ServiceSubscription, sub_id)
        assert sub is not None
        cust = WeChatCsCustomer(
            subscription_id=sub_id,
            user_id=sub.user_id,
            customer_name="林小姐",
            customer_key="cust_lin_inv",
            human_takeover=False,
        )
        session.add(cust)
        await session.flush()

        for idx in range(1, 11):
            is_cust = idx % 2 == 1
            body = (
                "请问A12型号黑色风衣现在还有库存吗？"
                if idx == 1
                else (f"库存追问第{idx}条：M码今天能发吗？" if is_cust else f"客服同步第{idx}条：正在核实A12仓库库存。")
            )
            session.add(
                WeChatCsInboundEvent(
                    subscription_id=sub_id,
                    user_id=sub.user_id,
                    tenant_id=sub.tenant_id,
                    seq=100 + idx,
                    event_type="inbound_message" if is_cust else "outbound_status",
                    customer_id=cust.id,
                    customer_name="林小姐",
                    content_text=body,
                    source_msg_id=f"inv_hist_{idx}",
                    dedupe_key=f"inv_hist_dk_{idx}",
                    direction="inbound" if is_cust else "outbound",
                )
            )

        handle = await issue_relay_handle(
            session,
            sub=sub,
            customer_name="林小姐",
            round_seq_hint=2,
        )
        assert handle.handle_code == "002"
        await session.commit()

        # Verify bounded window gap note when total events exceed read window
        bounded = await build_customer_history_report(
            session,
            sub=sub,
            cust=cust,
            limit=4,
            page=1,
            page_size=2,
        )
        assert "older_events_beyond_window" in bounded["gaps"]
        bounded_text = _format_history_receipt("002", bounded)
        assert "缺口说明" in bounded_text
        assert "第 1/2 页" in bounded_text

    phone = _RoutingSimulatedAndroidWs(hub, "dev-cs-01")
    await phone.attach()
    try:
        def _op_payload(src_id: str, *, confidence: str = "simulated", wxid: str = "wxid_wang_mgr") -> dict[str, Any]:
            return {
                "clone_slot": "primary",
                "sender_wechat_id": wxid,
                "source_msg_id": src_id,
                "identity_confidence": confidence,
            }

        # 1. Manager sends "接管 002" via device notification pipeline -> delivered to 王经理
        await record_device_notification_event(
            db,
            device_id="dev-cs-01",
            pkg="com.tencent.mm",
            title="王经理",
            text="接管 002",
            payload=_op_payload("notif_tk_002"),
            ws_hub=hub,
        )
        assert len(phone.sent_records) == 1
        assert phone.sent_records[0][0] == "王经理"
        assert "002" in phone.sent_records[0][1]
        assert "林小姐" in phone.sent_records[0][1]

        # 2. Replay same notification -> idempotent, ZERO extra sends to phone
        await record_device_notification_event(
            db,
            device_id="dev-cs-01",
            pkg="com.tencent.mm",
            title="王经理",
            text="接管 002",
            payload=_op_payload("notif_tk_002"),
            ws_hub=hub,
        )
        assert len(phone.sent_records) == 1

        # 3. Manager sends "记录 002" -> page 1/2 delivered to 王经理 (earliest 6 chronological msgs)
        await record_device_notification_event(
            db,
            device_id="dev-cs-01",
            pkg="com.tencent.mm",
            title="王经理",
            text="记录 002",
            payload=_op_payload("notif_hist_p1"),
            ws_hub=hub,
        )
        assert len(phone.sent_records) == 2
        assert phone.sent_records[1][0] == "王经理"
        assert "第 1/2 页" in phone.sent_records[1][1]
        assert "记录 002 2" in phone.sent_records[1][1]
        assert "请问A12型号黑色风衣现在还有库存吗？" in phone.sent_records[1][1]

        # 4. Manager sends "记录 002 2" -> page 2/2 delivered to 王经理 (latest 4 msgs)
        await record_device_notification_event(
            db,
            device_id="dev-cs-01",
            pkg="com.tencent.mm",
            title="王经理",
            text="记录 002 2",
            payload=_op_payload("notif_hist_p2"),
            ws_hub=hub,
        )
        assert len(phone.sent_records) == 3
        assert phone.sent_records[2][0] == "王经理"
        assert "第 2/2 页" in phone.sent_records[2][1]
        assert "库存追问第9条" in phone.sent_records[2][1]

        # 5. Manager replies "回 002 ..." -> customer gets pure body AND 王经理 gets confirmation receipt
        await record_device_notification_event(
            db,
            device_id="dev-cs-01",
            pkg="com.tencent.mm",
            title="王经理",
            text="回 002 仓库刚核实A12黑色还有12件现货。",
            payload=_op_payload("notif_rep_002"),
            ws_hub=hub,
        )
        assert len(phone.sent_records) == 5
        assert phone.sent_records[3] == ("林小姐", "仓库刚核实A12黑色还有12件现货。")
        assert phone.sent_records[4][0] == "王经理"
        assert "002" in phone.sent_records[4][1]
        assert "已在客服微信界面显示" in phone.sent_records[4][1]

        # 6. Manager releases "交还 002" -> 王经理 receives release receipt
        await record_device_notification_event(
            db,
            device_id="dev-cs-01",
            pkg="com.tencent.mm",
            title="王经理",
            text="交还 002",
            payload=_op_payload("notif_rel_002"),
            ws_hub=hub,
        )
        assert len(phone.sent_records) == 6
        assert phone.sent_records[5][0] == "王经理"
        assert "交还" in phone.sent_records[5][1]

        # 7. Unverified/spoofed operator identity MUST NOT trigger receipt delivery or handle action
        await record_device_notification_event(
            db,
            device_id="dev-cs-01",
            pkg="com.tencent.mm",
            title="王经理",
            text="记录 002",
            payload=_op_payload("notif_spoof_002", confidence="unverified", wxid=""),
            ws_hub=hub,
        )
        assert len(phone.sent_records) == 6

        # 8. Stale binding_version in send_operator_receipt MUST fail closed and send nothing
        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            assert sub is not None
        stale_rcpt = await send_operator_receipt(
            db,
            hub,
            sub=sub,
            operator_id="op_wang",
            handle_code="002",
            text="不应发出的陈旧版本回执",
            deliver_to_device=True,
            receipt_source_msg_id="rcpt_stale_guard_1",
            expected_binding_version=int(sub.binding_version or 1) + 99,
        )
        assert stale_rcpt["delivery_status"] == "failed"
        assert stale_rcpt["error_code"] == "BINDING_VERSION_MISMATCH"
        assert len(phone.sent_records) == 6

        # 9. Customer chat NEVER received any internal commands or operator receipts
        cust_texts = [txt for target, txt in phone.sent_records if target == "林小姐"]
        assert cust_texts == ["仓库刚核实A12黑色还有12件现货。"]
    finally:
        await phone.detach()


@pytest.mark.asyncio
async def test_real_device_ws_backfill_contract_in_relay_pilot(relay_env):
    import websockets
    from app.core.security import hash_secret

    db: DatabaseManager = relay_env["db"]
    sub_id = relay_env["sub_id"]
    c = relay_env["client"]
    hdr = relay_env["hdr"]
    mcp_hdr = relay_env["mcp_hdr"]
    base_url = str(c.base_url).replace("http://", "ws://")

    # Configure cs wechat_id matching real-device primary account & assign dev token
    dev_tok = "tok_op16_relay"
    async with db.session_factory() as session:
        dev = await session.get(Device, "dev-cs-01")
        assert dev is not None
        dev.token_hash = hash_secret(dev_tok)
        sub = await session.get(ServiceSubscription, sub_id)
        assert sub is not None
        sub.wechat_id = "wxid_cs_north"
        await session.commit()

    async with websockets.connect(
        f"{base_url}/ws/v1/device?device_id=dev-cs-01",
        additional_headers={"Authorization": f"Bearer {dev_tok}"},
    ) as ws:
        await ws.send(
            json.dumps(
                {
                    "jsonrpc": "2.0",
                    "id": "reg_bkf",
                    "method": "device.register",
                    "params": {
                        "device_id": "dev-cs-01",
                        "device_type": "phone",
                        "model": "OnePlus PJD110",
                        "android_api": 36,
                        "capabilities": ["intent", "a11y", "wechat_a11y_chat_backfill", "wechat_local_ocr_backfill"],
                    },
                }
            )
        )
        reg_ack = json.loads(await asyncio.wait_for(ws.recv(), timeout=5.0))
        assert reg_ack["result"]["ok"] is True

        await ws.send(
            json.dumps(
                {
                    "jsonrpc": "2.0",
                    "id": "evt_bkf_8",
                    "method": "event.push",
                    "params": {
                        "type": "WECHAT_CHAT_BACKFILL",
                        "payload": {
                            "clone_slot": "primary",
                            "android_user_id": 0,
                            "is_clone": False,
                            "is_group": False,
                            "target_customer_name": "周小姐",
                            "observed_header_title": "周小姐",
                            "verified_wechat_id": "wxid_cs_north",
                            "source_mode": "real_device_a11y",
                            "source_proof": "a11y_chat_visible",
                            "capture_consent_mode": "a11y_visible",
                            "history_only": True,
                            "auto_reply_allowed": False,
                            "stable_contact_id_verified": False,
                            "messages": [
                                {
                                    "direction": "inbound",
                                    "content_text": "请问之前那单A12黑色还有货吗？",
                                    "msg_type": "text",
                                    "source_msg_id": "bkf_zhou_1",
                                    "dedupe_key": "bkf:primary:zhou:1",
                                },
                                {
                                    "direction": "outbound",
                                    "content_text": "己方发送不能入库",
                                    "msg_type": "text",
                                },
                            ],
                        },
                    },
                }
            )
        )
        bkf_ack = json.loads(await asyncio.wait_for(ws.recv(), timeout=5.0))
        assert bkf_ack["result"]["ok"] is True
        assert bkf_ack["result"]["ingested_count"] == 1
        assert bkf_ack["result"]["skipped_outbound_count"] == 1
        assert bkf_ack["result"]["history_only"] is True
        assert bkf_ack["result"]["auto_reply_triggered"] is False

    ev_resp = (await c.get("/api/v1/services/wechat-cs/channel/events?cursor_seq=0", headers=mcp_hdr)).json()
    inbounds = [e for e in ev_resp["events"] if e["event_type"] == "inbound_message" and e["customer_name"] == "周小姐"]
    assert len(inbounds) == 1
    assert inbounds[0]["meta"]["history_backfill"] is True
    assert inbounds[0]["meta"]["auto_reply_allowed"] is False
    assert inbounds[0]["meta"]["real_device"] is True
    assert inbounds[0]["meta"]["source_mode"] == "real_device_a11y"

    # Also check channel/status reflects capabilities without faking stable_contact_id
    st = (await c.get("/api/v1/services/wechat-cs/channel/status", headers=mcp_hdr)).json()
    assert st["device_verification_capability"]["supports_stable_contact_id"] is False
    async with db.session_factory() as session:
        dev_after = await session.get(Device, "dev-cs-01")
        assert dev_after is not None
        assert "wechat_a11y_chat_backfill" in (dev_after.capabilities or [])
        assert "wechat_local_ocr_backfill" in (dev_after.capabilities or [])


@pytest.mark.asyncio
async def test_operator_history_utf16_pagination_emoji_safety_and_inbound_summary(relay_env):
    from app.services.wechat_cs_channel import _utf16_unit_len
    from app.services.wechat_operator_relay import (
        _format_history_receipt,
        _split_grapheme_clusters,
        build_customer_history_report,
        forward_customer_inbound_to_operator,
        send_operator_receipt,
    )

    sub_id = relay_env["sub_id"]
    db: DatabaseManager = relay_env["db"]
    hub = relay_env["ws_hub"]
    await _enable_simulated_operator(relay_env, allow_sim=True)

    emoji_seq = "👨‍👩‍👧‍👦👍🏽🇨🇳1️⃣❤️😀"
    long_msg = (
        ("咨询型号A12发货与库存详情" + emoji_seq) * 8
        + "请联系13812345678确认"
        + ("加急备注" + emoji_seq) * 6
    )
    assert len(long_msg) > 200
    expected_redacted = long_msg.replace("13812345678", "138****5678")

    async with db.session_factory() as session:
        sub = await session.get(ServiceSubscription, sub_id)
        assert sub is not None
        cust = WeChatCsCustomer(
            subscription_id=sub_id,
            user_id=sub.user_id,
            customer_name="周先生",
            customer_key="cust_zhou_long",
            human_takeover=True,
            assigned_owner="human:op_wang",
        )
        session.add(cust)
        await session.flush()
        session.add(
            WeChatCsInboundEvent(
                subscription_id=sub_id,
                user_id=sub.user_id,
                tenant_id=sub.tenant_id,
                seq=501,
                event_type="inbound_message",
                customer_id=cust.id,
                customer_name="周先生",
                content_text=long_msg,
                source_msg_id="long_in_501",
                dedupe_key="long_in_dk_501",
                direction="inbound",
            )
        )
        handle = await issue_relay_handle(
            session,
            sub=sub,
            customer_name="周先生",
            round_seq_hint=19,
        )
        handle.status = "active_takeover"
        handle.operator_id = "op_wang"
        handle.takeover_version = int(cust.takeover_version or 0)
        await session.commit()
        assert handle.handle_code == "019"

        first_report = await build_customer_history_report(
            session,
            sub=sub,
            cust=cust,
            page=1,
            handle_code="019",
        )
        assert first_report["total_messages"] == 1
        assert first_report["total_pages"] >= 3

        recovered_chunks: list[str] = []
        for p in range(1, first_report["total_pages"] + 1):
            rep_p = await build_customer_history_report(
                session,
                sub=sub,
                cust=cust,
                page=p,
                handle_code="019",
            )
            txt_p = _format_history_receipt("019", rep_p)
            assert _utf16_unit_len(txt_p) < 240
            assert "[019]" in txt_p
            assert f"第 {p}/{first_report['total_pages']} 页" in txt_p
            assert "缺口说明" in txt_p
            if p < first_report["total_pages"]:
                assert f"记录 019 {p + 1}" in txt_p
                assert "下一页" in txt_p
            for pm in rep_p["page_messages"]:
                recovered_chunks.append(pm["text"])
                for cl in _split_grapheme_clusters(pm["text"]):
                    assert not cl.startswith(("\u200d", "\ufe0f", "\u20e3", "\U0001f3fd"))
        assert "".join(recovered_chunks) == expected_redacted
        assert "13812345678" not in "".join(recovered_chunks)

    phone = _RoutingSimulatedAndroidWs(hub, "dev-cs-01")
    await phone.attach()
    try:
        def _op_payload(src_id: str) -> dict[str, Any]:
            return {
                "clone_slot": "primary",
                "sender_wechat_id": "wxid_wang_mgr",
                "source_msg_id": src_id,
                "identity_confidence": "simulated",
            }

        await record_device_notification_event(
            db,
            device_id="dev-cs-01",
            pkg="com.tencent.mm",
            title="王经理",
            text="记录 019",
            payload=_op_payload("notif_long_p1"),
            ws_hub=hub,
        )
        assert len(phone.sent_records) == 1
        assert _utf16_unit_len(phone.sent_records[0][1]) < 240
        assert "第 1/" in phone.sent_records[0][1]
        assert "记录 019 2" in phone.sent_records[0][1]

        await record_device_notification_event(
            db,
            device_id="dev-cs-01",
            pkg="com.tencent.mm",
            title="王经理",
            text="记录 019 2",
            payload=_op_payload("notif_long_p2"),
            ws_hub=hub,
        )
        assert len(phone.sent_records) == 2
        assert _utf16_unit_len(phone.sent_records[1][1]) < 240
        assert "第 2/" in phone.sent_records[1][1]

        fwd = await forward_customer_inbound_to_operator(
            db,
            hub,
            sub_id=sub_id,
            customer_id=cust.id,
            customer_name="周先生",
            incoming_text=long_msg,
            inbound_seq=502,
            deliver_to_device=True,
        )
        assert fwd is not None
        assert fwd["delivery_status"] == "ui_displayed"
        assert _utf16_unit_len(fwd["text"]) < 240
        assert "摘要" in fwd["text"]
        assert "记录 019" in fwd["text"]
        assert "13812345678" not in fwd["text"]
        for cl in _split_grapheme_clusters(fwd["text"]):
            assert not cl.startswith(("\u200d", "\ufe0f", "\u20e3", "\U0001f3fd"))

        cust_reply_verbatim = "请查收详细方案" + ("👍🏽" * 50) + "明天上午十点安排发货"
        assert 200 < _utf16_unit_len(cust_reply_verbatim) < 240
        await record_device_notification_event(
            db,
            device_id="dev-cs-01",
            pkg="com.tencent.mm",
            title="王经理",
            text=f"回 019 {cust_reply_verbatim}",
            payload=_op_payload("notif_rep_019_long"),
            ws_hub=hub,
        )
        cust_sent = [txt for target, txt in phone.sent_records if target == "周先生"]
        assert cust_sent == [cust_reply_verbatim]

        async with db.session_factory() as session:
            sub_now = await session.get(ServiceSubscription, sub_id)
            assert sub_now is not None
        sent_before_too_long = len(phone.sent_records)
        too_long_rcpt = await send_operator_receipt(
            db,
            hub,
            sub=sub_now,
            operator_id="op_wang",
            handle_code="019",
            text="超长回执测试" + ("😀" * 130),
            deliver_to_device=True,
            receipt_source_msg_id="rcpt_too_long_240",
        )
        assert too_long_rcpt["delivery_status"] == "failed"
        assert too_long_rcpt["error_code"] == "OP_RECEIPT_TOO_LONG_UNVERIFIABLE"
        assert len(phone.sent_records) == sent_before_too_long
    finally:
        await phone.detach()


@pytest.mark.asyncio
async def test_operator_receipt_redacted_12digit_name_budget_and_history_pagination(relay_env):
    from app.services.wechat_cs_channel import _utf16_unit_len
    from app.services.wechat_cs_engine import redact_sensitive_text
    from app.services.wechat_operator_relay import (
        _fit_operator_receipt_with_name,
        _format_history_receipt,
        build_customer_history_report,
        forward_customer_inbound_to_operator,
    )

    sub_id = relay_env["sub_id"]
    db: DatabaseManager = relay_env["db"]
    hub = relay_env["ws_hub"]
    await _enable_simulated_operator(relay_env, allow_sim=True)

    raw_name = "123456789012"
    masked_name = "1234********9012"
    long_zh_body = "一二三四五六七八九十" * 30
    assert len(long_zh_body) == 300

    fitted_boundary = _fit_operator_receipt_with_name("[037] 客户「", raw_name, "」" + ("甲" * 218))
    assert _utf16_unit_len(redact_sensitive_text(fitted_boundary)) <= 239
    assert raw_name not in fitted_boundary

    async with db.session_factory() as session:
        sub = await session.get(ServiceSubscription, sub_id)
        assert sub is not None
        cust = WeChatCsCustomer(
            subscription_id=sub_id,
            user_id=sub.user_id,
            customer_name=raw_name,
            customer_key="cust_12digit_budget",
            human_takeover=True,
            assigned_owner="human:op_wang",
        )
        session.add(cust)
        await session.flush()
        session.add(
            WeChatCsInboundEvent(
                subscription_id=sub_id,
                user_id=sub.user_id,
                tenant_id=sub.tenant_id,
                seq=601,
                event_type="inbound_message",
                customer_id=cust.id,
                customer_name=raw_name,
                content_text=long_zh_body,
                source_msg_id="digit12_in_601",
                dedupe_key="digit12_in_dk_601",
                direction="inbound",
            )
        )
        handle = await issue_relay_handle(
            session,
            sub=sub,
            customer_name=raw_name,
            round_seq_hint=37,
        )
        handle.status = "active_takeover"
        handle.operator_id = "op_wang"
        handle.takeover_version = int(cust.takeover_version or 0)
        await session.commit()
        assert handle.handle_code == "037"

        rep_1 = await build_customer_history_report(
            session,
            sub=sub,
            cust=cust,
            page=1,
            handle_code="037",
        )
        assert rep_1["customer_name"] == raw_name
        assert rep_1["total_pages"] >= 2
        recovered_parts: list[str] = []
        for p in range(1, rep_1["total_pages"] + 1):
            rep_p = await build_customer_history_report(
                session,
                sub=sub,
                cust=cust,
                page=p,
                handle_code="037",
            )
            txt_p = _format_history_receipt("037", rep_p)
            assert _utf16_unit_len(txt_p) <= 239
            assert _utf16_unit_len(redact_sensitive_text(txt_p)) <= 239
            assert masked_name in txt_p
            assert raw_name not in txt_p
            for pm in rep_p["page_messages"]:
                recovered_parts.append(pm["text"])
        assert "".join(recovered_parts) == long_zh_body

    phone = _RoutingSimulatedAndroidWs(hub, "dev-cs-01")
    await phone.attach()
    try:
        def _op_payload(src_id: str) -> dict[str, Any]:
            return {
                "clone_slot": "primary",
                "sender_wechat_id": "wxid_wang_mgr",
                "source_msg_id": src_id,
                "identity_confidence": "simulated",
            }

        fwd_long = await forward_customer_inbound_to_operator(
            db,
            hub,
            sub_id=sub_id,
            customer_id=cust.id,
            customer_name=raw_name,
            incoming_text=long_zh_body,
            inbound_seq=602,
            deliver_to_device=True,
        )
        assert fwd_long is not None
        assert fwd_long["delivery_status"] == "ui_displayed"
        assert _utf16_unit_len(fwd_long["text"]) <= 239
        assert masked_name in fwd_long["text"]
        assert raw_name not in fwd_long["text"]

        boundary_body = "甲" * 206
        fwd_boundary = await forward_customer_inbound_to_operator(
            db,
            hub,
            sub_id=sub_id,
            customer_id=cust.id,
            customer_name=raw_name,
            incoming_text=boundary_body,
            inbound_seq=603,
            deliver_to_device=True,
        )
        assert fwd_boundary is not None
        assert fwd_boundary["delivery_status"] == "ui_displayed"
        assert _utf16_unit_len(fwd_boundary["text"]) <= 239
        assert masked_name in fwd_boundary["text"]
        assert raw_name not in fwd_boundary["text"]

        for p in range(1, rep_1["total_pages"] + 1):
            before = len(phone.sent_records)
            cmd_txt = "记录 037" if p == 1 else f"记录 037 {p}"
            await record_device_notification_event(
                db,
                device_id="dev-cs-01",
                pkg="com.tencent.mm",
                title="王经理",
                text=cmd_txt,
                payload=_op_payload(f"notif_12d_hist_{p}"),
                ws_hub=hub,
            )
            assert len(phone.sent_records) == before + 1
            sent_target, sent_txt = phone.sent_records[-1]
            assert sent_target == "王经理"
            assert _utf16_unit_len(sent_txt) <= 239
            assert masked_name in sent_txt
            assert raw_name not in sent_txt

        await record_device_notification_event(
            db,
            device_id="dev-cs-01",
            pkg="com.tencent.mm",
            title="王经理",
            text="接管 037",
            payload=_op_payload("notif_12d_tk"),
            ws_hub=hub,
        )
        assert phone.sent_records[-1][0] == "王经理"
        assert _utf16_unit_len(phone.sent_records[-1][1]) <= 239
        assert masked_name in phone.sent_records[-1][1]
        assert raw_name not in phone.sent_records[-1][1]

        await record_device_notification_event(
            db,
            device_id="dev-cs-01",
            pkg="com.tencent.mm",
            title="王经理",
            text="回 037 123456789012你好，订单已安排",
            payload=_op_payload("notif_12d_rep"),
            ws_hub=hub,
        )
        cust_msgs = [txt for target, txt in phone.sent_records if target == raw_name]
        assert cust_msgs == ["123456789012你好，订单已安排"]

        await record_device_notification_event(
            db,
            device_id="dev-cs-01",
            pkg="com.tencent.mm",
            title="王经理",
            text="交还 037",
            payload=_op_payload("notif_12d_rel"),
            ws_hub=hub,
        )
        assert phone.sent_records[-1][0] == "王经理"
        assert _utf16_unit_len(phone.sent_records[-1][1]) <= 239
        assert masked_name in phone.sent_records[-1][1]
        assert raw_name not in phone.sent_records[-1][1]

        async with db.session_factory() as session:
            db_cust = await session.get(WeChatCsCustomer, cust.id)
            db_handle = await session.get(WeChatCsRelaySession, handle.id)
            assert db_cust is not None and db_cust.customer_name == raw_name
            assert db_handle is not None and db_handle.customer_name == raw_name
    finally:
        await phone.detach()


@pytest.mark.asyncio
async def test_issue_relay_handle_serial_lock_task_reentrancy_and_isolation():
    from app.services.wechat_operator_relay import issue_relay_handle_serial_lock as serial

    # 1. Same task reentrant + child task via create_task waits + different subscription runs in parallel
    child_entered = asyncio.Event()
    other_entered = asyncio.Event()
    nested_entered = False
    nested_exc_caught = False

    async def same_sub_contender() -> None:
        async with serial("sub_alpha"):
            child_entered.set()

    async def other_sub_worker() -> None:
        async with serial("sub_beta"):
            other_entered.set()

    async with serial("sub_alpha"):
        async with serial("sub_alpha"):
            nested_entered = True
        try:
            async with serial("sub_alpha"):
                raise ValueError("inner_boom")
        except ValueError:
            nested_exc_caught = True

        child_task = asyncio.create_task(same_sub_contender())
        other_task = asyncio.create_task(other_sub_worker())
        await asyncio.sleep(0.05)

        # Child task MUST NOT inherit parent's lock; other subscription MUST proceed in parallel
        assert nested_entered is True
        assert nested_exc_caught is True
        assert not child_entered.is_set()
        assert other_entered.is_set()

    await asyncio.wait_for(child_task, timeout=1.0)
    await asyncio.wait_for(other_task, timeout=1.0)
    assert child_entered.is_set()

    # 2. Holder exception releases lock for waiting task
    after_exc_entered = asyncio.Event()

    async def failing_holder() -> None:
        async with serial("sub_exc"):
            await asyncio.sleep(0.02)
            raise RuntimeError("holder_failed")

    async def waiter_after_exc() -> None:
        async with serial("sub_exc"):
            after_exc_entered.set()

    h_exc = asyncio.create_task(failing_holder())
    await asyncio.sleep(0.005)
    w_exc = asyncio.create_task(waiter_after_exc())
    with pytest.raises(RuntimeError, match="holder_failed"):
        await h_exc
    await asyncio.wait_for(w_exc, timeout=1.0)
    assert after_exc_entered.is_set()

    # 3. Holder cancellation releases lock; waiter cancellation does not corrupt ownership
    holder_entered = asyncio.Event()
    waiter_entered = asyncio.Event()
    final_entered = asyncio.Event()

    async def cancellable_holder() -> None:
        async with serial("sub_cancel"):
            holder_entered.set()
            await asyncio.sleep(5.0)

    async def cancellable_waiter() -> None:
        async with serial("sub_cancel"):
            waiter_entered.set()

    async def final_waiter() -> None:
        async with serial("sub_cancel"):
            final_entered.set()

    h_can = asyncio.create_task(cancellable_holder())
    await asyncio.wait_for(holder_entered.wait(), timeout=1.0)
    w_can = asyncio.create_task(cancellable_waiter())
    await asyncio.sleep(0.02)
    w_can.cancel()
    with pytest.raises(asyncio.CancelledError):
        await w_can
    assert not waiter_entered.is_set()

    h_can.cancel()
    with pytest.raises(asyncio.CancelledError):
        await h_can

    w_final = asyncio.create_task(final_waiter())
    await asyncio.wait_for(w_final, timeout=1.0)
    assert final_entered.is_set()


def test_issue_relay_handle_serial_lock_across_event_loops():
    from app.services.wechat_operator_relay import issue_relay_handle_serial_lock as serial

    async def _run_contended() -> None:
        entered = asyncio.Event()

        async def _contender() -> None:
            async with serial("sub_loop_reuse"):
                entered.set()

        async with serial("sub_loop_reuse"):
            t = asyncio.create_task(_contender())
            await asyncio.sleep(0.02)
            assert not entered.is_set()
        await asyncio.wait_for(t, timeout=1.0)
        assert entered.is_set()

    asyncio.run(_run_contended())
    asyncio.run(_run_contended())


@pytest.mark.asyncio
async def test_handle_operator_message_event_releases_subscription_lock_before_receipt_and_ack(relay_env, monkeypatch):
    from app.services import wechat_operator_relay as relay

    sub_id = relay_env["sub_id"]
    db: DatabaseManager = relay_env["db"]
    hub = relay_env["ws_hub"]
    await _enable_simulated_operator(relay_env, allow_sim=True)

    async with db.session_factory() as session:
        sub = await session.get(ServiceSubscription, sub_id)
        assert sub is not None
        cust = WeChatCsCustomer(
            subscription_id=sub_id,
            user_id=sub.user_id,
            customer_name="林女士",
            customer_key="cust_lin_lock_order",
            human_takeover=False,
        )
        session.add(cust)
        await session.flush()
        handle = await issue_relay_handle(session, sub=sub, customer_name="林女士", round_seq_hint=12)
        assert handle.handle_code == "012"
        await session.commit()

    phone = _RoutingSimulatedAndroidWs(hub, "dev-cs-01")
    await phone.attach()
    try:
        lock_key = f"{id(db)}:{sub_id}"
        observed: list[tuple[str, bool]] = []
        real_send_receipt = relay.send_operator_receipt

        async def _assert_sub_lock_free(stage: str) -> None:
            free = asyncio.Event()

            async def _competitor() -> None:
                async with relay.issue_relay_handle_serial_lock(lock_key):
                    free.set()

            t = asyncio.create_task(_competitor())
            try:
                await asyncio.wait_for(free.wait(), timeout=0.5)
                observed.append((stage, True))
            except asyncio.TimeoutError:
                observed.append((stage, False))
                t.cancel()
                with pytest.raises(asyncio.CancelledError):
                    await t
            else:
                await t

        async def _observed_receipt(*args, **kwargs):
            await _assert_sub_lock_free("send_operator_receipt")
            return await real_send_receipt(*args, **kwargs)

        async def _observed_ack(_res: dict[str, Any]) -> None:
            await _assert_sub_lock_free("ack_callback")

        monkeypatch.setattr(relay, "send_operator_receipt", _observed_receipt)

        commands = [
            ("takeover", "接管 012", False, "cmd_order_tk_1"),
            ("takeover_idem", "接管 012", False, "cmd_order_tk_2"),
            ("history", "记录 012", False, "cmd_order_hist_1"),
            ("reply", "回 012 收到，马上处理", False, "cmd_order_rep_1"),
            ("release", "交还 012", False, "cmd_order_rel_1"),
            ("bare_text_blocked", "没有短号的普通消息", False, "cmd_order_bare_1"),
            ("unknown_command", "无效指令 012", False, "cmd_order_unk_1"),
            ("quote_blocked", "引用消息测试", True, "cmd_order_quote_1"),
        ]
        for label, txt, is_quote, src_id in commands:
            observed.clear()
            res = await relay.handle_operator_message_event(
                db,
                hub,
                sub_id=sub_id,
                text=txt,
                sender_display_name="王经理",
                sender_wechat_id="wxid_wang_mgr",
                device_id="dev-cs-01",
                clone_slot="primary",
                source_msg_id=src_id,
                identity_confidence="simulated",
                is_quote_reply=is_quote,
                quoted_msg_id="q_1" if is_quote else "",
                deliver_receipt_to_device=True,
                ack_callback=_observed_ack,
            )
            assert observed == [("ack_callback", True), ("send_operator_receipt", True)], f"{label} held lock: {observed}"
            assert res["receipt"]["delivery_status"] == "ui_displayed", f"{label} receipt failed: {res}"
    finally:
        await phone.detach()


@pytest.mark.asyncio
async def test_sqlite_opposite_lock_order_notice_and_command_receipt_no_deadlock(relay_env, monkeypatch):
    from app.services import wechat_operator_relay as relay
    from app.services.wechat_ui_locator import device_exec_lock

    sub_id = relay_env["sub_id"]
    db: DatabaseManager = relay_env["db"]
    hub = relay_env["ws_hub"]
    await _enable_simulated_operator(relay_env, allow_sim=True)

    async with db.session_factory() as session:
        sub = await session.get(ServiceSubscription, sub_id)
        assert sub is not None
        cust = WeChatCsCustomer(
            subscription_id=sub_id,
            user_id=sub.user_id,
            customer_name="林女士",
            customer_key="cust_lin_opposite_order",
            human_takeover=False,
        )
        session.add(cust)
        await session.flush()
        h1 = await issue_relay_handle(session, sub=sub, customer_name="林女士", round_seq_hint=15)
        h2 = await issue_relay_handle(session, sub=sub, customer_name="林女士", round_seq_hint=16)
        assert h1.handle_code == "015"
        assert h2.handle_code == "016"
        await session.commit()

    phone = _RoutingSimulatedAndroidWs(hub, "dev-cs-01")
    await phone.attach()
    try:
        # 1. Verify DB concurrency serialization is preserved on SQLite
        db_lock_held = asyncio.Event()
        release_db_lock = asyncio.Event()
        cmd_finished_during_db_lock = False

        async def _hold_sub_db_lock() -> None:
            async with relay._locked_subscription_session(db, sub_id):
                db_lock_held.set()
                await release_db_lock.wait()

        holder_task = asyncio.create_task(_hold_sub_db_lock())
        await asyncio.wait_for(db_lock_held.wait(), timeout=2.0)

        async def _run_serialized_cmd() -> dict[str, Any]:
            nonlocal cmd_finished_during_db_lock
            res = await relay.handle_operator_message_event(
                db,
                hub,
                sub_id=sub_id,
                text="接管 015",
                sender_display_name="王经理",
                sender_wechat_id="wxid_wang_mgr",
                device_id="dev-cs-01",
                clone_slot="primary",
                source_msg_id="cmd_serial_check_015",
                identity_confidence="simulated",
                deliver_receipt_to_device=True,
            )
            cmd_finished_during_db_lock = not release_db_lock.is_set()
            return res

        cmd_serial_task = asyncio.create_task(_run_serialized_cmd())
        await asyncio.sleep(0.05)
        assert not cmd_serial_task.done()
        release_db_lock.set()
        await holder_task
        cmd_serial_res = await asyncio.wait_for(cmd_serial_task, timeout=5.0)
        assert cmd_finished_during_db_lock is False
        assert cmd_serial_res["ok"] is True
        assert cmd_serial_res["receipt"]["delivery_status"] == "ui_displayed"

        # 2. Opposite lock order: notice holds device_exec_lock first, waits until command enters
        # send_operator_receipt, then acquires subscription lock before finishing device RPC.
        notice_entered_device_lock = asyncio.Event()
        cmd_entered_receipt = asyncio.Event()
        real_send_receipt = relay.send_operator_receipt
        real_serial_hold = device_exec_lock.serial_hold

        @relay.asynccontextmanager
        async def _interleaved_serial_hold(device_id: str, owner: str):
            async with real_serial_hold(device_id, owner):
                if owner.startswith(f"op_receipt:{sub_id}:016"):
                    notice_entered_device_lock.set()
                    await asyncio.wait_for(cmd_entered_receipt.wait(), timeout=3.0)
                yield

        async def _observed_receipt(*args, **kwargs):
            if kwargs.get("receipt_source_msg_id") == "rcpt:opsrc:" + sub_id + ":cmd_opp_015_hist:history:p1":
                cmd_entered_receipt.set()
            return await real_send_receipt(*args, **kwargs)

        monkeypatch.setattr(device_exec_lock, "serial_hold", _interleaved_serial_hold)
        monkeypatch.setattr(relay, "send_operator_receipt", _observed_receipt)

        notice_task = asyncio.create_task(
            relay.send_restricted_operator_notice(
                db,
                hub,
                sub_id=sub_id,
                kind="handoff_notice",
                handle_code="016",
                text="[016] 客户林女士新消息待接管",
                client_request_id="notice_opp_016",
                deliver_to_device=True,
            )
        )
        await asyncio.wait_for(notice_entered_device_lock.wait(), timeout=3.0)

        cmd_task = asyncio.create_task(
            relay.handle_operator_message_event(
                db,
                hub,
                sub_id=sub_id,
                text="记录 015",
                sender_display_name="王经理",
                sender_wechat_id="wxid_wang_mgr",
                device_id="dev-cs-01",
                clone_slot="primary",
                source_msg_id="cmd_opp_015_hist",
                identity_confidence="simulated",
                deliver_receipt_to_device=True,
            )
        )

        notice_res, cmd_res = await asyncio.wait_for(asyncio.gather(notice_task, cmd_task), timeout=15.0)
        assert notice_res["ok"] is True
        assert notice_res["delivery_status"] == "ui_displayed"
        assert cmd_res["ok"] is True
        assert cmd_res["receipt"]["delivery_status"] == "ui_displayed"
        assert cmd_res["receipt"]["error_code"] == ""
    finally:
        await phone.detach()


@pytest.mark.asyncio
async def test_first_notice_empty_tree_title_missing_window_reuse_and_recorded_upgrade_isolated(relay_env):
    """
    Isolated reproduction & verification for Item 1A:
    1) Empty A11y tree without OCR corroboration or missing header title -> fails closed with TITLE_MISSING, zero taps.
    2) Already in verified target manager chat with purpose='verified_send_chat' OCR corroboration -> reuses window,
       falls back to purpose='verified_send_chat' post-tap snapshot when inline return_observe is empty, and succeeds as ui_displayed.
    3) Ledger-only 'recorded' notice reports delivered_to_wechat_ui=False (never treated as delivered), upgrades cleanly
       to ui_displayed on explicit deliver_to_device=True retry with same client_request_id, while 'unknown' and 'ui_displayed'
       never re-deliver on retry.
    """
    import app.services.wechat_operator_relay as relay
    from app.services.wechat_verified_chat_prepare import verify_prepared_chat_snapshot

    db: DatabaseManager = relay_env["db"]
    hub = relay_env["ws_hub"]
    sub_id = relay_env["sub_id"]
    dev_id = "dev-cs-01"

    async with db.session_factory() as session:
        sub = await session.get(ServiceSubscription, sub_id)
        assert sub is not None
        sub.wechat_id = "wxid_cs_iso_main"
        sub.wechat_account_name = "隔离客服主号"
        sub.binding_version = 2
        cfg = relay.get_operator_relay_config(sub)
        cfg.update(
            {
                "enabled": True,
                "operator_id": "op_iso_mgr",
                "operator_display_name": "隔离经理",
                "operator_wechat_id": "wxid_iso_mgr_01",
                "binding_state": "bound",
                "identity_confidence": "verified_device",
                "stable_contact_id_verified": True,
                "relay_binding_version": 3,
            }
        )
        ch_cfg = dict(sub.channel_config_json or {})
        ch_cfg["operator_relay"] = cfg
        sub.channel_config_json = ch_cfg

        cust = WeChatCsCustomer(
            subscription_id=sub_id,
            user_id=sub.user_id,
            customer_name="隔离客户甲",
            customer_key="wxid:wxid_iso_cust_01",
            stable_contact_id="wxid_iso_cust_01",
            stable_contact_verified=True,
            stable_contact_binding_version=2,
            human_takeover=False,
        )
        session.add(cust)
        await session.flush()
        handle = await issue_relay_handle(
            session,
            sub=sub,
            customer_ref="stable:wxid_iso_cust_01",
            round_seq_hint=41,
        )
        assert handle.handle_code == "041"
        await session.commit()

    class _IsolatedOcrManagerPhone:
        def __init__(self) -> None:
            self.mode = "empty_tree"
            self.rpc_calls: list[tuple[str, dict[str, Any]]] = []
            self.typed_text = ""
            self.sent_texts: list[str] = []
            self.tap_count = 0
            self.session = None
            self.ctv_id = ""

        async def attach(self) -> None:
            self.session = await hub.attach(dev_id, self)
            hub.mark_registered(
                dev_id,
                protocol_version="1.1",
                supported_methods=["action.exec", "observe.snapshot", "wechat.preparePrivateChat"],
                capabilities=[
                    "intent",
                    "a11y",
                    "dual_wechat_present",
                    "wechat_clone_isolation",
                    "wechat_in_app_account_check",
                    "wechat_stable_contact_id",
                    "wechat_contact_profile_verify",
                    "wechat_verified_chat_prepare_v1",
                ],
            )
            self.refresh_credential()

        def refresh_credential(self) -> None:
            rec = hub.record_wechat_contact_verification(
                dev_id,
                subscription_id=sub_id,
                binding_version=2,
                verified_wechat_id="wxid_cs_iso_main",
                wechat_clone_slot="primary",
                stable_contact_id="wxid_iso_mgr_01",
                contact_display_name="隔离经理",
                live_role="operator",
                source_proof="media_projection_contact_profile",
                dedupe_key=f"iso_mgr_ctv_{len(self.rpc_calls)}",
            )
            assert rec is not None
            self.ctv_id = rec["contact_verification_id"]

        async def detach(self) -> None:
            if self.session is not None:
                await hub.detach(dev_id, self.session)

        def _verified_chat_obs(self, nodes: list[dict[str, Any]]) -> dict[str, Any]:
            return {
                "pkg": "com.tencent.mm",
                "activity": ".ui.LauncherUI",
                "active_clone_slot": "primary",
                "wechat_clone_slot": "primary",
                "clone_slot": "primary",
                "wechat_login_state": "logged_in",
                "logged_in": True,
                "verified_wechat_id": "wxid_cs_iso_main",
                "logged_in_wechat_id": "wxid_cs_iso_main",
                "subscription_id": sub_id,
                "binding_version": 2,
                "contact_verification_id": self.ctv_id,
                "stable_contact_id_verified": True,
                "verified_stable_contact_id": "wxid_iso_mgr_01",
                "stable_contact_id": "wxid_iso_mgr_01",
                "role": "operator",
                "live_role": "operator",
                "is_group": False,
                "wechat_window_source": "primary_verified",
                "isolation_blocked": False,
                "screen_w": 1080,
                "screen_h": 2400,
                "node_count": len(nodes),
                "nodes": nodes,
            }

        async def send_json(self, payload: dict[str, Any]) -> None:
            req_id = payload.get("id")
            method = payload.get("method", "")
            params = payload.get("params") or {}
            self.rpc_calls.append((method, params))

            if method == "wechat.preparePrivateChat":
                hub.resolve_response(
                    dev_id,
                    {"jsonrpc": "2.0", "id": req_id, "result": {"ok": True, "contact_verification_id": self.ctv_id}},
                )
                return

            if method == "observe.snapshot":
                purpose = str(params.get("purpose") or "")
                if self.mode == "empty_tree" or purpose != "verified_send_chat":
                    obs = self._verified_chat_obs([])
                elif self.mode == "title_missing":
                    obs = self._verified_chat_obs(
                        [
                            _node(text="", hint="输入消息", cls="android.widget.EditText", bounds=[120, 880, 760, 960]),
                        ]
                    )
                elif self.mode == "chooser_blocked_empty":
                    obs = {
                        "pkg": "com.oplus.resolver",
                        "activity": ".OplusMultiAppResolver",
                        "wechat_window_source": "dual_app_chooser",
                        "isolation_blocked": True,
                        "block_error_code": "DUAL_APP_CHOOSER_ACTIVE",
                        "nodes": [],
                    }
                else:
                    nodes = [
                        _node(text="隔离经理", bounds=[180, 45, 420, 90]),
                        _node(
                            text=self.typed_text,
                            hint="输入消息",
                            cls="android.widget.EditText",
                            bounds=[120, 880, 760, 960],
                            flags=["editable"] if self.typed_text else ["editable", "showing_hint"],
                        ),
                    ]
                    if self.typed_text:
                        nodes.append(_node(text="发送", desc="发送", cls="android.widget.Button", bounds=[800, 880, 960, 960], flags=["clickable"]))
                    for idx, sent in enumerate(self.sent_texts):
                        nodes.append(_node(text=sent, bounds=[400, 560 + idx * 80, 930, 620 + idx * 80]))
                    obs = self._verified_chat_obs(nodes)
                hub.resolve_response(dev_id, {"jsonrpc": "2.0", "id": req_id, "result": {"ok": True, "observation": obs}})
                return

            if method == "action.exec":
                act = params.get("action") or {}
                atype = act.get("type")
                if atype == "set_text":
                    self.typed_text = str(act.get("text") or "")
                    hub.resolve_response(dev_id, {"jsonrpc": "2.0", "id": req_id, "result": {"ok": True, "executor_actual": "ocr_verified"}})
                    return
                if atype == "tap":
                    self.tap_count += 1
                    if self.typed_text:
                        self.sent_texts.append(self.typed_text)
                        self.typed_text = ""
                    # Simulate empty inline return_observe when ColorOS empty A11y tree requires purpose=verified_send_chat follow-up
                    inline_obs = self._verified_chat_obs([])
                    hub.resolve_response(
                        dev_id,
                        {"jsonrpc": "2.0", "id": req_id, "result": {"ok": True, "executor_actual": "ocr_verified", "observation": inline_obs}},
                    )
                    return
                hub.resolve_response(dev_id, {"jsonrpc": "2.0", "id": req_id, "result": {"ok": False}})
                return

            hub.resolve_response(dev_id, {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32601, "message": method}})

    phone = _IsolatedOcrManagerPhone()
    await phone.attach()
    try:
        # 1. Empty tree -> fails closed with TITLE_MISSING, zero text or taps
        r_empty = await relay.send_restricted_operator_notice(
            db,
            hub,
            sub_id=sub_id,
            kind="handoff_notice",
            handle_code="041",
            text="[041] 客户隔离客户甲请求人工协助",
            client_request_id="iso_notice_empty_1",
            deliver_to_device=True,
        )
        assert r_empty["ok"] is False
        assert r_empty["delivery_status"] == "failed"
        assert r_empty["error_code"] == "TITLE_MISSING"
        assert r_empty["delivered_to_wechat_ui"] is False
        assert phone.tap_count == 0
        assert phone.sent_texts == []

        # 2. Title missing -> fails closed with TITLE_MISSING, zero text or taps
        phone.refresh_credential()
        phone.mode = "title_missing"
        r_no_title = await relay.send_restricted_operator_notice(
            db,
            hub,
            sub_id=sub_id,
            kind="handoff_notice",
            handle_code="041",
            text="[041] 客户隔离客户甲请求人工协助",
            client_request_id="iso_notice_notitle_1",
            deliver_to_device=True,
        )
        assert r_no_title["ok"] is False
        assert r_no_title["delivery_status"] == "failed"
        assert r_no_title["error_code"] == "TITLE_MISSING"
        assert phone.tap_count == 0

        # 3. Dual-app chooser stripped empty snapshot must report DUAL_APP_CHOOSER_VISIBLE (never disguised as TITLE_MISSING!)
        phone.refresh_credential()
        snap_ok, snap_code, _ = verify_prepared_chat_snapshot(
            {
                "pkg": "com.oplus.resolver",
                "activity": ".OplusMultiAppResolver",
                "wechat_window_source": "dual_app_chooser",
                "isolation_blocked": True,
                "block_error_code": "DUAL_APP_CHOOSER_ACTIVE",
                "nodes": [],
            },
            ws_hub=hub,
            device_id=dev_id,
            subscription_id=sub_id,
            binding_version=2,
            verified_wechat_id="wxid_cs_iso_main",
            expected_wechat_account_name="隔离客服主号",
            stable_contact_id="wxid_iso_mgr_01",
            display_name="隔离经理",
            role="operator",
            contact_verification_id=phone.ctv_id,
        )
        assert snap_ok is False
        assert snap_code == "DUAL_APP_CHOOSER_VISIBLE"

        # 4. Ledger-only 'recorded' notice -> delivered_to_wechat_ui is False, then explicit deliver_to_device=True upgrades to ui_displayed!
        phone.refresh_credential()
        phone.mode = "verified_ocr_ready"
        r_rec = await relay.send_restricted_operator_notice(
            db,
            hub,
            sub_id=sub_id,
            kind="handoff_notice",
            handle_code="041",
            text="[041] 客户隔离客户甲请求人工协助",
            client_request_id="iso_notice_upgrade_1",
            deliver_to_device=False,
        )
        assert r_rec["delivery_status"] == "recorded"
        assert r_rec["delivered_to_wechat_ui"] is False
        assert phone.tap_count == 0

        r_upgraded = await relay.send_restricted_operator_notice(
            db,
            hub,
            sub_id=sub_id,
            kind="handoff_notice",
            handle_code="041",
            text="[041] 客户隔离客户甲请求人工协助",
            client_request_id="iso_notice_upgrade_1",
            deliver_to_device=True,
        )
        assert r_upgraded["ok"] is True
        assert r_upgraded["id"] == r_rec["id"]
        assert r_upgraded["delivery_status"] == "ui_displayed"
        assert r_upgraded["delivered_to_wechat_ui"] is True
        assert phone.tap_count == 1
        assert phone.sent_texts == ["[041] 客户隔离客户甲请求人工协助"]
        assert not any(m == "action.exec" and (p.get("action") or {}).get("type") == "open_app" for m, p in phone.rpc_calls)

        # Repeated retry after ui_displayed never re-taps
        r_replay = await relay.send_restricted_operator_notice(
            db,
            hub,
            sub_id=sub_id,
            kind="handoff_notice",
            handle_code="041",
            text="[041] 客户隔离客户甲请求人工协助",
            client_request_id="iso_notice_upgrade_1",
            deliver_to_device=True,
        )
        assert r_replay["idempotent_replay"] is True
        assert r_replay["delivery_status"] == "ui_displayed"
        assert phone.tap_count == 1
    finally:
        await phone.detach()


@pytest.mark.asyncio
async def test_takeover_receipt_stale_heartbeat_no_open_app_chooser_stop_and_separated_status_isolated(relay_env):
    """
    Isolated reproduction & verification for Item 1B & 1C (exact 11:12:11 real-device failure):
    1) Device registered 'wechat.preparePrivateChat' in supported_methods and holds valid WECHAT_CONTACT_VERIFIED,
       but transient 15s heartbeat omitted 'wechat_verified_chat_prepare_v1' from capabilities.
       If send_operator_receipt fell back to smart_open_customer_chat -> open_app, dual-WeChat phone would fail with ACTION_FAILED / chooser.
       Must route through prepare_verified_private_chat, reuse verified target window with ZERO open_app calls, and deliver receipt!
    2) If Dual-App Chooser appears during takeover receipt, immediately stop with DUAL_APP_CHOOSER_VISIBLE (zero chooser taps,
       never infer clone identity); takeover business state stays 'executed' (no duplicate takeover on repeat command),
       while command metadata & operator_relay_status('receipt_status') separately report business='executed' and receipt='failed'.
    3) Reply with deliver_receipt_to_device=False reports business='ui_displayed' and receipt='recorded' (delivered_to_wechat_ui=False);
       Release with deliver_receipt_to_device=True reports business='executed' and receipt='ui_displayed'.
    """
    import app.services.wechat_operator_relay as relay
    from app.services.wechat_cs_channel import smart_open_customer_chat

    db: DatabaseManager = relay_env["db"]
    hub = relay_env["ws_hub"]
    sub_id = relay_env["sub_id"]
    dev_id = "dev-cs-01"

    async with db.session_factory() as session:
        sub = await session.get(ServiceSubscription, sub_id)
        assert sub is not None
        sub.wechat_id = "wxid_cs_iso_02"
        sub.wechat_account_name = "隔离主微信"
        sub.binding_version = 2
        cfg = relay.get_operator_relay_config(sub)
        cfg.update(
            {
                "enabled": True,
                "operator_id": "op_iso_mgr_02",
                "operator_display_name": "隔离点点经理",
                "operator_wechat_id": "wxid_iso_mgr_02",
                "binding_state": "bound",
                "identity_confidence": "verified_device",
                "stable_contact_id_verified": True,
                "relay_binding_version": 2,
            }
        )
        ch_cfg = dict(sub.channel_config_json or {})
        ch_cfg["operator_relay"] = cfg
        sub.channel_config_json = ch_cfg

        cust_a = WeChatCsCustomer(
            subscription_id=sub_id,
            user_id=sub.user_id,
            customer_name="隔离酷客A",
            customer_key="wxid:wxid_iso_kuke_a",
            stable_contact_id="wxid_iso_kuke_a",
            stable_contact_verified=True,
            stable_contact_binding_version=2,
            human_takeover=False,
        )
        cust_b = WeChatCsCustomer(
            subscription_id=sub_id,
            user_id=sub.user_id,
            customer_name="隔离酷客B",
            customer_key="wxid:wxid_iso_kuke_b",
            stable_contact_id="wxid_iso_kuke_b",
            stable_contact_verified=True,
            stable_contact_binding_version=2,
            human_takeover=False,
        )
        session.add_all([cust_a, cust_b])
        await session.flush()
        ha = await issue_relay_handle(session, sub=sub, customer_ref="stable:wxid_iso_kuke_a", round_seq_hint=51)
        hb = await issue_relay_handle(session, sub=sub, customer_ref="stable:wxid_iso_kuke_b", round_seq_hint=52)
        assert ha.handle_code == "051"
        assert hb.handle_code == "052"
        await session.commit()

    class _StaleHeartbeatDualWeChatPhone:
        def __init__(self) -> None:
            self.session = None
            self.op_ctv_id = ""
            self.cust_b_ctv_id = ""
            self.active_target = "operator"  # "operator" | "customer_b" | "chooser"
            self.open_app_calls = 0
            self.chooser_taps = 0
            self.prepare_calls: list[dict[str, Any]] = []
            self.typed_text = ""
            self.sent_by_role: list[tuple[str, str]] = []

        async def attach(self) -> None:
            self.session = await hub.attach(dev_id, self)
            # Notice: supported_methods includes wechat.preparePrivateChat (as Android v0.5.7 always registers),
            # while capabilities deliberately OMITS wechat_verified_chat_prepare_v1 to reproduce the 15s heartbeat gap!
            hub.mark_registered(
                dev_id,
                protocol_version="1.1",
                supported_methods=["action.exec", "observe.snapshot", "wechat.preparePrivateChat"],
                capabilities=[
                    "intent",
                    "a11y",
                    "dual_wechat_present",
                    "wechat_clone_isolation",
                    "wechat_in_app_account_check",
                    "wechat_stable_contact_id",
                    "wechat_contact_profile_verify",
                ],
            )
            self.refresh_credentials()

        def refresh_credentials(self) -> None:
            op_rec = hub.record_wechat_contact_verification(
                dev_id,
                subscription_id=sub_id,
                binding_version=2,
                verified_wechat_id="wxid_cs_iso_02",
                wechat_clone_slot="primary",
                stable_contact_id="wxid_iso_mgr_02",
                contact_display_name="隔离点点经理",
                live_role="operator",
                source_proof="media_projection_contact_profile",
                dedupe_key=f"op_ctv_{len(self.prepare_calls)}",
            )
            cust_rec = hub.record_wechat_contact_verification(
                dev_id,
                subscription_id=sub_id,
                binding_version=2,
                verified_wechat_id="wxid_cs_iso_02",
                wechat_clone_slot="primary",
                stable_contact_id="wxid_iso_kuke_b",
                contact_display_name="隔离酷客B",
                live_role="customer",
                source_proof="media_projection_contact_profile",
                dedupe_key=f"cust_b_ctv_{len(self.prepare_calls)}",
            )
            assert op_rec is not None and cust_rec is not None
            self.op_ctv_id = op_rec["contact_verification_id"]
            self.cust_b_ctv_id = cust_rec["contact_verification_id"]

        async def detach(self) -> None:
            if self.session is not None:
                await hub.detach(dev_id, self.session)

        def _chooser_obs(self) -> dict[str, Any]:
            return {
                "pkg": "com.oplus.resolver",
                "activity": ".OplusMultiAppResolver",
                "wechat_window_source": "dual_app_chooser",
                "screen_w": 1080,
                "screen_h": 2400,
                "node_count": 3,
                "nodes": [
                    _node(text="请选择要打开的应用", bounds=[200, 520, 880, 590]),
                    _node(text="微信", bounds=[180, 740, 460, 900]),
                    _node(text="微信分身", bounds=[580, 740, 860, 900]),
                ],
            }

        def _chat_obs(self, title: str, stable_id: str, role: str, ctv_id: str) -> dict[str, Any]:
            nodes = [
                _node(text=title, bounds=[180, 45, 480, 95]),
                _node(
                    text=self.typed_text,
                    hint="输入消息",
                    cls="android.widget.EditText",
                    bounds=[120, 880, 760, 960],
                    flags=["editable"] if self.typed_text else ["editable", "showing_hint"],
                ),
            ]
            if self.typed_text:
                nodes.append(_node(text="发送", desc="发送", cls="android.widget.Button", bounds=[800, 880, 960, 960], flags=["clickable"]))
            for r_role, sent in self.sent_by_role:
                if r_role == role:
                    nodes.append(_node(text=sent, bounds=[420, 620, 930, 700]))
            return {
                "pkg": "com.tencent.mm",
                "activity": ".ui.LauncherUI",
                "active_clone_slot": "primary",
                "wechat_clone_slot": "primary",
                "clone_slot": "primary",
                "wechat_login_state": "logged_in",
                "logged_in": True,
                "verified_wechat_id": "wxid_cs_iso_02",
                "logged_in_wechat_id": "wxid_cs_iso_02",
                "subscription_id": sub_id,
                "binding_version": 2,
                "contact_verification_id": ctv_id,
                "stable_contact_id_verified": True,
                "verified_stable_contact_id": stable_id,
                "stable_contact_id": stable_id,
                "role": role,
                "live_role": role,
                "is_group": False,
                "wechat_window_source": "primary_verified",
                "isolation_blocked": False,
                "screen_w": 1080,
                "screen_h": 2400,
                "node_count": len(nodes),
                "nodes": nodes,
            }

        async def send_json(self, payload: dict[str, Any]) -> None:
            req_id = payload.get("id")
            method = payload.get("method", "")
            params = payload.get("params") or {}

            if method == "wechat.preparePrivateChat":
                self.prepare_calls.append(params)
                if self.active_target == "chooser":
                    hub.resolve_response(dev_id, {"jsonrpc": "2.0", "id": req_id, "result": {"ok": True, "contact_verification_id": self.op_ctv_id}})
                    return
                role = str(params.get("role") or "")
                self.active_target = "customer_b" if role == "customer" else "operator"
                ctv = self.cust_b_ctv_id if role == "customer" else self.op_ctv_id
                hub.resolve_response(dev_id, {"jsonrpc": "2.0", "id": req_id, "result": {"ok": True, "contact_verification_id": ctv}})
                return

            if method == "observe.snapshot":
                if self.active_target == "chooser":
                    obs = self._chooser_obs()
                elif self.active_target == "customer_b":
                    obs = self._chat_obs("隔离酷客B", "wxid_iso_kuke_b", "customer", self.cust_b_ctv_id)
                else:
                    obs = self._chat_obs("隔离点点经理", "wxid_iso_mgr_02", "operator", self.op_ctv_id)
                hub.resolve_response(dev_id, {"jsonrpc": "2.0", "id": req_id, "result": {"ok": True, "observation": obs}})
                return

            if method == "action.exec":
                act = params.get("action") or {}
                atype = act.get("type")
                if atype == "open_app":
                    self.open_app_calls += 1
                    self.active_target = "chooser"
                    # Exact ColorOS dual-app failure mode: open_app fails without error_code (producing ACTION_FAILED) and pops chooser
                    hub.resolve_response(
                        dev_id,
                        {"jsonrpc": "2.0", "id": req_id, "result": {"ok": False, "executor_actual": "intent", "detail": "open_app failed"}},
                    )
                    return
                if atype == "set_text":
                    self.typed_text = str(act.get("text") or "")
                    hub.resolve_response(dev_id, {"jsonrpc": "2.0", "id": req_id, "result": {"ok": True, "executor_actual": "ocr_verified"}})
                    return
                if atype == "tap":
                    if self.active_target == "chooser":
                        self.chooser_taps += 1
                        hub.resolve_response(dev_id, {"jsonrpc": "2.0", "id": req_id, "result": {"ok": False, "error_code": "DUAL_APP_CHOOSER_ACTIVE"}})
                        return
                    role = "customer" if self.active_target == "customer_b" else "operator"
                    if self.typed_text:
                        self.sent_by_role.append((role, self.typed_text))
                        self.typed_text = ""
                    obs = (
                        self._chat_obs("隔离酷客B", "wxid_iso_kuke_b", "customer", self.cust_b_ctv_id)
                        if role == "customer"
                        else self._chat_obs("隔离点点经理", "wxid_iso_mgr_02", "operator", self.op_ctv_id)
                    )
                    hub.resolve_response(dev_id, {"jsonrpc": "2.0", "id": req_id, "result": {"ok": True, "executor_actual": "ocr_verified", "observation": obs}})
                    return

            hub.resolve_response(dev_id, {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32601, "message": method}})

    phone = _StaleHeartbeatDualWeChatPhone()
    await phone.attach()
    try:
        # Case 1: Dual-app chooser present during takeover of 051 -> Takeover EXECUTES, receipt FAILS with DUAL_APP_CHOOSER_VISIBLE,
        # zero chooser taps, no duplicate takeover on re-send, and operator_relay_status('receipt_status') is emitted!
        phone.active_target = "chooser"
        tk_chooser = await relay.handle_operator_message_event(
            db,
            hub,
            sub_id=sub_id,
            text="接管 051",
            sender_display_name="隔离点点经理",
            sender_wechat_id="wxid_iso_mgr_02",
            device_id=dev_id,
            clone_slot="primary",
            source_msg_id="iso_tk_051_chooser",
            stable_contact_id="wxid_iso_mgr_02",
            stable_contact_id_verified=True,
            identity_confidence="verified_device",
            from_authenticated_device_ws=True,
            deliver_receipt_to_device=True,
        )
        assert tk_chooser["ok"] is True
        assert tk_chooser["status"] == "executed"
        assert tk_chooser["business_status"] == "executed"
        assert tk_chooser["receipt"]["delivery_status"] == "failed"
        assert tk_chooser["receipt"]["error_code"] == "DUAL_APP_CHOOSER_VISIBLE"
        assert tk_chooser["notification_delivered"] is False
        assert phone.open_app_calls == 0
        assert phone.chooser_taps == 0

        # Also verify smart_open_customer_chat stops immediately on chooser without tapping chooser options
        ok_smart_chooser, code_smart_chooser, _, _ = await smart_open_customer_chat(
            hub,
            dev_id,
            "primary",
            "隔离点点经理",
            expected_wechat_id="wxid_cs_iso_02",
            expected_wechat_account_name="隔离主微信",
            expected_stable_contact_id="wxid_iso_mgr_02",
            require_verified_stable_contact=True,
        )
        assert ok_smart_chooser is False
        assert code_smart_chooser == "DUAL_APP_CHOOSER_VISIBLE"
        assert phone.chooser_taps == 0
        assert phone.open_app_calls == 0

        # Manager did not receive takeover receipt and sends '接管 051' again once back in verified chat ->
        # must NOT duplicate takeover or bump takeover_version, and receipt now succeeds via window reuse!
        phone.refresh_credentials()
        phone.active_target = "operator"
        tk_051_ver_1 = int(tk_chooser["handle"]["takeover_version"])
        tk_retry = await relay.handle_operator_message_event(
            db,
            hub,
            sub_id=sub_id,
            text="接管 051",
            sender_display_name="隔离点点经理",
            sender_wechat_id="wxid_iso_mgr_02",
            device_id=dev_id,
            clone_slot="primary",
            source_msg_id="iso_tk_051_retry_new_msg",
            stable_contact_id="wxid_iso_mgr_02",
            stable_contact_id_verified=True,
            identity_confidence="verified_device",
            from_authenticated_device_ws=True,
            deliver_receipt_to_device=True,
        )
        assert tk_retry["ok"] is True
        assert tk_retry["status"] == "executed"
        assert int(tk_retry["handle"]["takeover_version"]) == tk_051_ver_1
        assert tk_retry["receipt"]["delivery_status"] == "ui_displayed"
        assert phone.open_app_calls == 0

        # Case 2: Stale heartbeat lifecycle on 052: takeover (ui_displayed) -> reply (deliver_receipt_to_device=False -> recorded) -> release (ui_displayed)
        phone.refresh_credentials()
        phone.active_target = "operator"
        tk_052 = await relay.handle_operator_message_event(
            db,
            hub,
            sub_id=sub_id,
            text="接管 052",
            sender_display_name="隔离点点经理",
            sender_wechat_id="wxid_iso_mgr_02",
            device_id=dev_id,
            clone_slot="primary",
            source_msg_id="iso_tk_052_1",
            stable_contact_id="wxid_iso_mgr_02",
            stable_contact_id_verified=True,
            identity_confidence="verified_device",
            from_authenticated_device_ws=True,
            deliver_receipt_to_device=True,
        )
        assert tk_052["ok"] is True
        assert tk_052["status"] == "executed"
        assert tk_052["receipt"]["delivery_status"] == "ui_displayed"
        assert phone.open_app_calls == 0

        phone.active_target = "customer_b"
        rep_052 = await relay.handle_operator_message_event(
            db,
            hub,
            sub_id=sub_id,
            text="回 052 谢谢分享隔离测试",
            sender_display_name="隔离点点经理",
            sender_wechat_id="wxid_iso_mgr_02",
            device_id=dev_id,
            clone_slot="primary",
            source_msg_id="iso_rep_052_1",
            stable_contact_id="wxid_iso_mgr_02",
            stable_contact_id_verified=True,
            identity_confidence="verified_device",
            from_authenticated_device_ws=True,
            deliver_receipt_to_device=False,
        )
        assert rep_052["ok"] is True
        assert rep_052["status"] == "ui_displayed"
        assert rep_052["business_status"] == "ui_displayed"
        assert rep_052["receipt"]["delivery_status"] == "recorded"
        assert rep_052["receipt"]["delivered_to_wechat_ui"] is False
        assert rep_052["notification_delivered"] is False
        assert ("customer", "谢谢分享隔离测试") in phone.sent_by_role

        phone.refresh_credentials()
        phone.active_target = "operator"
        rel_052 = await relay.handle_operator_message_event(
            db,
            hub,
            sub_id=sub_id,
            text="交还 052",
            sender_display_name="隔离点点经理",
            sender_wechat_id="wxid_iso_mgr_02",
            device_id=dev_id,
            clone_slot="primary",
            source_msg_id="iso_rel_052_1",
            stable_contact_id="wxid_iso_mgr_02",
            stable_contact_id_verified=True,
            identity_confidence="verified_device",
            from_authenticated_device_ws=True,
            deliver_receipt_to_device=True,
        )
        assert rel_052["ok"] is True
        assert rel_052["status"] == "executed"
        assert rel_052["business_status"] == "executed"
        assert rel_052["receipt"]["delivery_status"] == "ui_displayed"
        assert rel_052["notification_delivered"] is True
        assert phone.open_app_calls == 0

        # Verify channel events include separated receipt_status events for SuperBots sync
        async with db.session_factory() as session:
            evs = list(
                (
                    await session.execute(
                        select(WeChatCsInboundEvent)
                        .where(
                            WeChatCsInboundEvent.subscription_id == sub_id,
                            WeChatCsInboundEvent.event_type == "operator_relay_status",
                        )
                        .order_by(WeChatCsInboundEvent.seq.asc())
                    )
                ).scalars().all()
            )
            rcpt_evs = [e for e in evs if (e.meta_json or {}).get("action") == "receipt_status"]
            assert any(
                (e.meta_json or {}).get("handle_code") == "051"
                and (e.meta_json or {}).get("command_kind") == "takeover"
                and (e.meta_json or {}).get("business_status") == "executed"
                and (e.meta_json or {}).get("receipt_delivery_status") == "failed"
                and (e.meta_json or {}).get("receipt_error_code") == "DUAL_APP_CHOOSER_VISIBLE"
                for e in rcpt_evs
            )
            assert any(
                (e.meta_json or {}).get("handle_code") == "052"
                and (e.meta_json or {}).get("command_kind") == "reply"
                and (e.meta_json or {}).get("business_status") == "ui_displayed"
                and (e.meta_json or {}).get("receipt_delivery_status") == "recorded"
                and (e.meta_json or {}).get("delivered_to_wechat_ui") is False
                for e in rcpt_evs
            )
            assert any(
                (e.meta_json or {}).get("handle_code") == "052"
                and (e.meta_json or {}).get("command_kind") == "release"
                and (e.meta_json or {}).get("business_status") == "executed"
                and (e.meta_json or {}).get("receipt_delivery_status") == "ui_displayed"
                and (e.meta_json or {}).get("delivered_to_wechat_ui") is True
                for e in rcpt_evs
            )

        # Case 3: Productized manager lifecycle on 053:
        # resolve before takeover (NOT_IN_TAKEOVER) -> history (ui_displayed + receipt_status) ->
        # takeover + duplicate dedupe -> resolve handle (accepted -> cust_iso_b) -> customer_followup ->
        # release -> post-release resolve & reply rejected as STALE_HANDLE!
        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            h_053 = await issue_relay_handle(
                session,
                sub=sub,
                customer_ref="stable:wxid_iso_kuke_b",
                round_seq_hint=53,
            )
            await session.commit()
            assert h_053.handle_code == "053"

        phone.refresh_credentials()
        phone.active_target = "operator"

        pre_resolve = await relay.resolve_device_operator_reply_handle(
            db,
            hub,
            device_id=dev_id,
            payload={
                "subscription_id": sub_id,
                "binding_version": 2,
                "verified_wechat_id": "wxid_cs_iso_02",
                "stable_contact_id": "wxid_iso_mgr_02",
                "contact_verification_id": phone.op_ctv_id,
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "handle_code": "053",
            },
        )
        assert pre_resolve["accepted"] is False
        assert pre_resolve["error_code"] == "NOT_IN_TAKEOVER"

        hist_053 = await relay.handle_operator_message_event(
            db,
            hub,
            sub_id=sub_id,
            text="记录 053",
            sender_display_name="隔离点点经理",
            sender_wechat_id="wxid_iso_mgr_02",
            device_id=dev_id,
            clone_slot="primary",
            source_msg_id="iso_hist_053_1",
            dedupe_key="op:iso_hist_053_1",
            stable_contact_id="wxid_iso_mgr_02",
            stable_contact_id_verified=True,
            identity_confidence="verified_device",
            from_authenticated_device_ws=True,
            deliver_receipt_to_device=True,
        )
        assert hist_053["ok"] is True
        assert hist_053["command_kind"] == "history"
        assert hist_053["business_status"] == "executed"
        assert hist_053["receipt"]["delivery_status"] == "ui_displayed"

        tk_053 = await relay.handle_operator_message_event(
            db,
            hub,
            sub_id=sub_id,
            text="接管 053",
            sender_display_name="隔离点点经理",
            sender_wechat_id="wxid_iso_mgr_02",
            device_id=dev_id,
            clone_slot="primary",
            source_msg_id="iso_tk_053_1",
            dedupe_key="op:iso_tk_053_1",
            stable_contact_id="wxid_iso_mgr_02",
            stable_contact_id_verified=True,
            identity_confidence="verified_device",
            from_authenticated_device_ws=True,
            deliver_receipt_to_device=True,
        )
        assert tk_053["ok"] is True
        assert tk_053["receipt"]["delivery_status"] == "ui_displayed"

        # Duplicate submission with same dedupe_key is cleanly deduplicated
        tk_053_dup = await relay.handle_operator_message_event(
            db,
            hub,
            sub_id=sub_id,
            text="接管 053",
            sender_display_name="隔离点点经理",
            sender_wechat_id="wxid_iso_mgr_02",
            device_id=dev_id,
            clone_slot="primary",
            source_msg_id="iso_tk_053_1",
            dedupe_key="op:iso_tk_053_1",
            stable_contact_id="wxid_iso_mgr_02",
            stable_contact_id_verified=True,
            identity_confidence="verified_device",
            from_authenticated_device_ws=True,
            deliver_receipt_to_device=True,
        )
        assert tk_053_dup.get("deduplicated") is True

        ok_resolve = await relay.resolve_device_operator_reply_handle(
            db,
            hub,
            device_id=dev_id,
            payload={
                "subscription_id": sub_id,
                "binding_version": 2,
                "verified_wechat_id": "wxid_cs_iso_02",
                "stable_contact_id": "wxid_iso_mgr_02",
                "contact_verification_id": phone.op_ctv_id,
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "handle_code": "053",
            },
        )
        assert ok_resolve["accepted"] is True
        assert ok_resolve["customer_display_name"] == "隔离酷客B"
        assert ok_resolve["customer_stable_contact_id"] == "wxid_iso_kuke_b"

        fwd_053 = await relay.send_restricted_operator_notice(
            db,
            hub,
            sub_id=sub_id,
            kind="customer_followup",
            text="[隔离主微信 · 053] 隔离酷客B 追问：请问今天能处理完吗？",
            client_request_id="fwd_053_msg_1",
            handle_code="053",
            deliver_to_device=True,
        )
        assert fwd_053["delivery_status"] == "ui_displayed"
        assert fwd_053["delivered_to_wechat_ui"] is True

        rel_053 = await relay.handle_operator_message_event(
            db,
            hub,
            sub_id=sub_id,
            text="交还 053",
            sender_display_name="隔离点点经理",
            sender_wechat_id="wxid_iso_mgr_02",
            device_id=dev_id,
            clone_slot="primary",
            source_msg_id="iso_rel_053_1",
            dedupe_key="op:iso_rel_053_1",
            stable_contact_id="wxid_iso_mgr_02",
            stable_contact_id_verified=True,
            identity_confidence="verified_device",
            from_authenticated_device_ws=True,
            deliver_receipt_to_device=True,
        )
        assert rel_053["ok"] is True
        assert rel_053["receipt"]["delivery_status"] == "ui_displayed"

        stale_resolve = await relay.resolve_device_operator_reply_handle(
            db,
            hub,
            device_id=dev_id,
            payload={
                "subscription_id": sub_id,
                "binding_version": 2,
                "verified_wechat_id": "wxid_cs_iso_02",
                "stable_contact_id": "wxid_iso_mgr_02",
                "contact_verification_id": phone.op_ctv_id,
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "handle_code": "053",
            },
        )
        assert stale_resolve["accepted"] is False
        assert stale_resolve["error_code"] == "STALE_HANDLE"

        stale_reply = await relay.handle_operator_message_event(
            db,
            hub,
            sub_id=sub_id,
            text="回 053 交还后过期指令",
            sender_display_name="隔离点点经理",
            sender_wechat_id="wxid_iso_mgr_02",
            device_id=dev_id,
            clone_slot="primary",
            source_msg_id="iso_rep_053_stale",
            dedupe_key="op:iso_rep_053_stale",
            stable_contact_id="wxid_iso_mgr_02",
            stable_contact_id_verified=True,
            identity_confidence="verified_device",
            from_authenticated_device_ws=True,
            deliver_receipt_to_device=False,
        )
        assert stale_reply["ok"] is False
        assert stale_reply["error_code"] == "STALE_HANDLE"

        async with db.session_factory() as session:
            evs_053 = list(
                (
                    await session.execute(
                        select(WeChatCsInboundEvent)
                        .where(
                            WeChatCsInboundEvent.subscription_id == sub_id,
                            WeChatCsInboundEvent.event_type == "operator_relay_status",
                        )
                        .order_by(WeChatCsInboundEvent.seq.asc())
                    )
                ).scalars().all()
            )
            assert any(
                (e.meta_json or {}).get("action") == "receipt_status"
                and (e.meta_json or {}).get("handle_code") == "053"
                and (e.meta_json or {}).get("command_kind") == "history"
                and (e.meta_json or {}).get("business_status") == "executed"
                and (e.meta_json or {}).get("receipt_delivery_status") == "ui_displayed"
                for e in evs_053
            )
    finally:
        await phone.detach()


def test_parse_operator_command_voice_punctuation():
    from app.services.wechat_operator_relay import parse_operator_command

    assert parse_operator_command("回 003，你收到我发的信息了吗？") == {
        "kind": "reply",
        "handle_code": "003",
        "body": "你收到我发的信息了吗？",
        "error_code": "",
    }
    assert parse_operator_command("回003: 您好") == {
        "kind": "reply",
        "handle_code": "003",
        "body": "您好",
        "error_code": "",
    }
    assert parse_operator_command("回 003您好") == {
        "kind": "reply",
        "handle_code": "003",
        "body": "您好",
        "error_code": "",
    }
    assert parse_operator_command("接管 003。")["kind"] == "takeover"
    assert parse_operator_command("交还003！")["kind"] == "release"
    assert parse_operator_command("记录 003。")["kind"] == "history"
    assert parse_operator_command("普通回复文本")["kind"] == "bare_text_blocked"


@pytest.mark.asyncio
async def test_sticky_operator_relay_routes_only_when_single_active_takeover(monkeypatch):
    from app.config import settings
    from app.db.models import Device, ServiceSubscription, User, WeChatCsCustomer, WeChatCsRelaySession
    from app.services.wechat_operator_relay import handle_operator_message_event
    from datetime import datetime, timedelta, timezone

    monkeypatch.setattr(settings, "wechat_cs_sticky_operator_relay", True)
    db = DatabaseManager("sqlite+aiosqlite:///:memory:")
    await db.init_db()
    now = datetime.now(timezone.utc)
    try:
        async with db.session_factory() as s:
            u = User(id="u_stk", username="stk", role="user")
            d = Device(id="dev_stk", token_hash="tok", status="offline")
            sub = ServiceSubscription(
                id="sub_stk",
                user_id="u_stk",
                service_code="wechat_cs",
                status="active",
                channel_type="device_wechat",
                bound_device_id="dev_stk",
                wechat_id="neomei",
                wechat_clone_slot="primary",
                binding_version=2,
                channel_config_json={
                    "operator_relay": {
                        "enabled": True,
                        "binding_state": "bound",
                        "operator_id": "op_mgr",
                        "operator_display_name": "点点",
                        "operator_wechat_id": "mgr_wx",
                        "identity_confidence": "verified_device",
                        "stable_contact_id_verified": True,
                        "relay_binding_version": 3,
                    }
                },
            )
            c1 = WeChatCsCustomer(
                id="c_stk_1",
                subscription_id="sub_stk",
                user_id="u_stk",
                customer_name="酷客",
                stable_contact_id="quukk2026",
                stable_contact_verified=True,
                stable_contact_binding_version=2,
                human_takeover=True,
                takeover_version=5,
                assigned_owner="human:op_mgr",
            )
            c2 = WeChatCsCustomer(
                id="c_stk_2",
                subscription_id="sub_stk",
                user_id="u_stk",
                customer_name="客户二",
                stable_contact_id="cust2",
                stable_contact_verified=True,
                stable_contact_binding_version=2,
                human_takeover=True,
                takeover_version=2,
                assigned_owner="human:op_mgr",
            )
            h1 = WeChatCsRelaySession(
                id="rlh_1",
                subscription_id="sub_stk",
                user_id="u_stk",
                round_seq=1,
                handle_code="003",
                client_request_id="req_1",
                customer_id="c_stk_1",
                customer_name="酷客",
                operator_id="op_mgr",
                binding_version=2,
                relay_binding_version=3,
                takeover_version=5,
                status="active_takeover",
                identity_confidence="verified_device",
                expires_at=now + timedelta(hours=4),
            )
            s.add_all([u, d, sub, c1, c2, h1])
            await s.commit()

        fake_hub = type("_FakeHub", (), {"get_session": lambda self, _did: None, "is_connected": lambda self, _did: False})()
        r1 = await handle_operator_message_event(
            db,
            fake_hub,
            sub_id="sub_stk",
            text="你好，请问有什么问题？",
            sender_display_name="点点",
            sender_wechat_id="mgr_wx",
            device_id="dev_stk",
            clone_slot="primary",
            source_msg_id="stk_1",
            expected_sticky_handle_code="003",
            dedupe_key="op:stk_1",
            stable_contact_id="mgr_wx",
            stable_contact_id_verified=True,
            identity_confidence="verified_device",
            from_authenticated_device_ws=True,
        )
        assert r1["error_code"] != "HANDLE_REQUIRED"
        assert r1["command"]["command_kind"] == "reply"
        assert r1["command"]["handle_code"] == "003"

        async with db.session_factory() as s:
            h2 = WeChatCsRelaySession(
                id="rlh_2",
                subscription_id="sub_stk",
                user_id="u_stk",
                round_seq=2,
                handle_code="004",
                client_request_id="req_2",
                customer_id="c_stk_2",
                customer_name="客户二",
                operator_id="op_mgr",
                binding_version=2,
                relay_binding_version=3,
                takeover_version=2,
                status="active_takeover",
                identity_confidence="verified_device",
                expires_at=now + timedelta(hours=4),
            )
            s.add(h2)
            await s.commit()

        r2 = await handle_operator_message_event(
            db,
            fake_hub,
            sub_id="sub_stk",
            text="好的马上看",
            sender_display_name="点点",
            sender_wechat_id="mgr_wx",
            device_id="dev_stk",
            clone_slot="primary",
            source_msg_id="stk_2",
            dedupe_key="op:stk_2",
            stable_contact_id="mgr_wx",
            stable_contact_id_verified=True,
            identity_confidence="verified_device",
            from_authenticated_device_ws=True,
        )
        assert r2["ok"] is False
        assert r2["error_code"] == "AMBIGUOUS_ACTIVE_HANDLES"
        assert "003" in r2["detail"] and "004" in r2["detail"]

        # Wrapped receipt tail echo `(非客户已读回执)` must be loop-suppressed!
        from app.db.models import WeChatCsOperatorMessage
        from app.services.wechat_operator_relay import is_loopback_operator_echo

        async with db.session_factory() as s:
            s.add(
                WeChatCsOperatorMessage(
                    id="opmsg_echo_test",
                    subscription_id="sub_stk",
                    user_id="u_stk",
                    direction="outbound",
                    operator_id="op_mgr",
                    handle_code="003",
                    content_text="[003] 正文已在客服微信界面显示（非客户已读回执）",
                    delivery_status="ui_displayed",
                )
            )
            await s.commit()
            assert await is_loopback_operator_echo(
                s,
                subscription_id="sub_stk",
                text="(非客户已读回执)",
            )
            assert not await is_loopback_operator_echo(
                s,
                subscription_id="sub_stk",
                text="请问还需要什么帮助吗？",
            )
    finally:
        await db.close()
