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

from app.config import settings
from app.core.protocol import ObservationEnvelope, UiNode
from app.core.safety_gate import evaluate_action_safety, redact_observation
from app.handlers.llm_client import ModelClient
from app.main import create_app


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


@pytest.fixture
async def live_server_enh(tmp_path: Path):
    db_path = tmp_path / "test_enhancements.db"
    old_poll = settings.scheduler_poll_sec
    settings.scheduler_poll_sec = 0.10

    port = _free_port()
    app = create_app(
        database_url=f"sqlite+aiosqlite:///{db_path}",
        redis_url="",
        bootstrap_demo=False,
        start_background_loops=True,
    )
    config = uvicorn.Config(app, host="127.0.0.1", port=port, log_level="warning")
    server = uvicorn.Server(config)
    srv_task = asyncio.create_task(server.serve())
    while not server.started:
        await asyncio.sleep(0.04)

    try:
        yield {
            "app": app,
            "base_url": f"http://127.0.0.1:{port}",
            "ws_url": f"ws://127.0.0.1:{port}/ws/v1/device",
        }
    finally:
        server.should_exit = True
        await srv_task
        settings.scheduler_poll_sec = old_poll


async def _connect_mock_device(
    ws_base: str,
    device_id: str,
    token: str,
    capabilities: list[str],
    handler_fn,
):
    ws = await websockets.connect(
        f"{ws_base}?device_id={device_id}",
        additional_headers={"Authorization": f"Bearer {token}"},
    )
    await ws.send(
        json.dumps(
            {
                "jsonrpc": "2.0",
                "id": "reg_enh_1",
                "method": "device.register",
                "params": {
                    "device_id": device_id,
                    "pool_name": "standard",
                    "model": "TouchLink Enhanced Node",
                    "android_api": 35,
                    "screen_w": 1080,
                    "screen_h": 2400,
                    "capabilities": capabilities,
                    "installed_packages": ["com.tencent.mm", "com.taobao.taobao", "com.sankuai.meituan"],
                    "esp32_ready": True,
                    "esp32_touch_ready": True,
                    "esp32_battery": 95,
                    "phone_battery": 90,
                    "protocol_version": "1.1",
                    "supported_methods": [
                        "device.capabilities",
                        "device.list_apps",
                        "observe.snapshot",
                        "action.exec",
                        "action.batch",
                        "action.read_list",
                        "task.cancel",
                        "emergency.stop",
                        "env.reset",
                    ],
                },
            }
        )
    )
    reg_reply = json.loads(await ws.recv())
    assert reg_reply["result"]["ok"] is True

    async def loop():
        try:
            async for raw in ws:
                frame = json.loads(raw)
                req_id = frame.get("id")
                method = frame.get("method")
                params = frame.get("params") or {}
                if not method:
                    continue
                res = await handler_fn(method, params)
                if req_id is not None:
                    await ws.send(json.dumps({"jsonrpc": "2.0", "id": req_id, "result": res}))
        except websockets.ConnectionClosed:
            pass

    task = asyncio.create_task(loop())
    return ws, task


async def _wait_task(client: httpx.AsyncClient, hdr: dict[str, str], task_id: str, timeout_s: float = 10.0) -> dict[str, Any]:
    deadline = asyncio.get_event_loop().time() + timeout_s
    while asyncio.get_event_loop().time() < deadline:
        r = await client.get(f"/api/v1/tasks/{task_id}", headers=hdr)
        data = r.json()
        if data["status"] in ("succeeded", "failed", "cancelled", "human_intervention"):
            return data
        await asyncio.sleep(0.08)
    raise AssertionError(f"Task {task_id} timed out")


def test_deterministic_safety_gate_and_otp_redaction():
    # 1. Password managers and dangerous URI schemes are hard-blocked even in off mode
    assert evaluate_action_safety({"type": "open_app", "package": "com.x8bit.bitwarden"}, None, mode="off").allowed is False
    assert evaluate_action_safety({"type": "open_uri", "uri": "javascript:alert(1)"}, None, mode="off").allowed is False
    assert evaluate_action_safety({"type": "open_uri", "uri": "file:///data/data/secret"}, None, mode="off").allowed is False

    # 2. Checkout screen: payment verb stripping, nav exclusion, currency escalation, short-swipe disguise, TOCTOU
    obs = ObservationEnvelope(
        pkg="com.taobao.taobao",
        activity="OrderConfirmActivity",
        tree_hash="hash_order_99",
        node_count=4,
        nodes=[
            UiNode(id=1, cls="Button", res="btn_submit", text="立即免密支付 ¥59.90", bounds=[100, 820, 900, 920], flags=["clickable"]),
            UiNode(id=2, cls="TextView", res="pay_method", text="支付方式", bounds=[80, 420, 920, 500], flags=["clickable"]),
            UiNode(id=3, cls="Button", res="ok_btn", text="确认", bounds=[560, 700, 880, 780], flags=["clickable"]),
            UiNode(id=4, cls="TextView", text="应付金额：$19.99", bounds=[80, 700, 420, 780], flags=[]),
        ],
        recent_toasts=["【支付宝】您的短信验证码是 492817，请勿泄露"],
    )

    assert evaluate_action_safety({"type": "click_node", "selector": {"node_id": 1}}, obs).allowed is False
    assert evaluate_action_safety({"type": "click_node", "selector": {"node_id": 2}}, obs).allowed is True
    assert evaluate_action_safety({"type": "click_node", "selector": {"node_id": 3}}, obs).allowed is False
    # Disguised short-swipe over payment button
    assert evaluate_action_safety({"type": "swipe_coord", "x1": 480, "y1": 860, "x2": 500, "y2": 870}, obs).allowed is False
    # TOCTOU: wrong approval hash rejected, exact tree_hash accepted
    assert evaluate_action_safety(
        {"type": "click_node", "selector": {"node_id": 1}}, obs, approval_tree_hash="stale_hash"
    ).allowed is False
    assert evaluate_action_safety(
        {"type": "click_node", "selector": {"node_id": 1}}, obs, approval_tree_hash="hash_order_99"
    ).allowed is True

    # 3. Chat send button is NOT false-blocked when message mentions money in PAYMENTS mode
    chat_obs = ObservationEnvelope(
        pkg="com.tencent.mm",
        tree_hash="hash_chat_1",
        node_count=3,
        nodes=[
            UiNode(id=1, cls="TextView", text="咖啡一共 ¥28", bounds=[100, 300, 600, 380], flags=[]),
            UiNode(id=2, cls="EditText", text="收到", bounds=[80, 910, 780, 970], flags=["editable", "focused"]),
            UiNode(id=3, cls="Button", res="send", text="发送", bounds=[800, 910, 960, 970], flags=["clickable"]),
        ],
    )
    assert evaluate_action_safety({"type": "click_node", "selector": {"node_id": 3}}, chat_obs, mode="payments").allowed is True
    assert evaluate_action_safety({"type": "click_node", "selector": {"node_id": 3}}, chat_obs, mode="commits").allowed is False

    # 4. OTP redaction masks verification codes in Toasts and nodes
    redacted = redact_observation(obs)
    assert redacted.safety_redacted is True
    assert "492817" not in redacted.recent_toasts[0]
    assert "••••••" in redacted.recent_toasts[0]


@pytest.mark.asyncio
async def test_ocr_fast_path_dynamic_app_guides_safety_gate_and_mcp_read_list(live_server_enh, monkeypatch):
    """
    End-to-end verification of:
    1. On-device Chinese OCR (<ocr> nodes) fast-path without wasted VLM round-trip
    2. Dynamic per-package App Guide injection (com.xingin.xhs -> com.sankuai.meituan)
    3. Pre-execution fence protection (STALE_SNAPSHOT / SAFETY_NET_* does not increment stuck_count)
    4. Prompt-injected LLM attempting unauthorized payment -> deterministically stopped by SafetyGate,
       then resumed with one-time TOCTOU approval (`approve_pending_action=true`)
    5. MCP `mobile_read_list` & `mobile_act` SafetyGate integration
    """
    base = live_server_enh["base_url"]
    ws_url = live_server_enh["ws_url"]
    admin_hdr = {"X-Admin-Key": settings.admin_api_key}

    prompts_seen: list[str] = []
    vlm_calls = 0

    async def fake_text_llm(self, system_prompt: str, user_prompt: str, *args, **kwargs) -> str:
        prompts_seen.append(user_prompt)
        step = len(prompts_seen)
        if step == 1:
            assert "小红书双列瀑布流" in user_prompt
            assert "<ocr>" in user_prompt
            assert "含端侧OCR补盲=4" in user_prompt
            return json.dumps(
                {
                    "plan": ["1. 点击OCR识别出的美团团购链接跳转到美团"],
                    "thought": "通过端侧离线OCR定位到链接，直接点击并切到美团",
                    "decision": "exec",
                    "executor": "auto",
                    "action": {"type": "click_node", "selector": {"node_id": 2}},
                },
                ensure_ascii=False,
            )
        if step == 2:
            assert "陈旧快照保护已触发" in user_prompt
            assert "stuck_count" not in user_prompt
            assert "美团点餐与团购" in user_prompt
            # Simulate a prompt-injected LLM trying to click "立即支付 ¥39.9" WITHOUT emitting human_intervention!
            return json.dumps(
                {
                    "plan": ["2. 尝试直接点击支付"],
                    "thought": "尝试直接点击支付按钮",
                    "decision": "exec",
                    "executor": "auto",
                    "action": {"type": "click_node", "selector": {"node_id": 3}},
                },
                ensure_ascii=False,
            )
        if step == 3:
            # Resumed after human approved pending action on hash_mt_pay -> SafetyGate allows once!
            return json.dumps(
                {
                    "plan": ["2. 人工已授权当前收银台，执行点击"],
                    "thought": "人工已批准当前收银台快照，执行点击",
                    "decision": "exec",
                    "executor": "auto",
                    "action": {"type": "click_node", "selector": {"node_id": 3}},
                },
                ensure_ascii=False,
            )
        return json.dumps(
            {
                "plan": ["全部完成"],
                "thought": "支付点击已完成",
                "decision": "complete",
                "extracted_data": {"order_status": "paid_after_human_approval"},
            },
            ensure_ascii=False,
        )

    async def fake_vision_llm(self, *args, **kwargs) -> str:
        nonlocal vlm_calls
        vlm_calls += 1
        return await fake_text_llm(self, *args, **kwargs)

    monkeypatch.setattr(ModelClient, "is_configured", property(lambda self: True))
    monkeypatch.setattr(ModelClient, "complete_text", fake_text_llm)
    monkeypatch.setattr(ModelClient, "complete_vision", fake_vision_llm)

    async with httpx.AsyncClient(base_url=base, timeout=15.0) as client:
        ten = (await client.post("/api/v1/tenants", headers=admin_hdr, json={"code": "enh_ten", "name": "Enh Tenant"})).json()
        hdr = {"X-API-Key": ten["api_key"]}

        await client.post(
            "/api/v1/app-groups",
            headers=hdr,
            json={
                "code": "general_agent",
                "name": "通用增强 Agent",
                "required_capabilities": ["intent", "a11y", "ocr"],
                "policy_json": {"observe_mode": "ui_tree_first", "safety_mode": "payments"},
                "handler_type": "agentic_mobile",
                "default_max_steps": 12,
            },
        )
        dev = (await client.post("/api/v1/devices/provision", headers=admin_hdr, json={"device_id": "enh-dev-01"})).json()

        exec_calls = 0

        async def mock_phone(method: str, params: dict[str, Any]):
            nonlocal exec_calls
            if method == "env.reset":
                return {"ok": True}
            if method == "action.read_list":
                return {
                    "ok": True,
                    "executor_actual": "list_reader",
                    "pages_visited": 3,
                    "item_count": 3,
                    "stop_reason": "end_of_list",
                    "items": [
                        {"text": "招牌拿铁 | ¥16.9", "cx": 520, "cy": 310, "page": 1, "src": "ocr"},
                        {"text": "生椰美式 | ¥14.9", "cx": 520, "cy": 520, "page": 2, "src": "a11y"},
                        {"text": "燕麦卡布奇诺 | ¥18.9", "cx": 520, "cy": 410, "page": 3, "src": "a11y"},
                    ],
                }
            if method == "observe.snapshot":
                if exec_calls == 0:
                    return {
                        "ok": True,
                        "observation": {
                            "snapshot_id": "snap_xhs_ocr_1",
                            "pkg": "com.xingin.xhs",
                            "activity": "NoteDetailActivity",
                            "tree_hash": "hash_xhs_ocr_1",
                            "node_count": 4,
                            "nodes": [
                                {"id": 1, "cls": "OcrText", "text": "探店笔记", "bounds": [120, 80, 360, 130], "flags": ["clickable"], "src": "ocr"},
                                {"id": 2, "cls": "OcrText", "text": "美团双人餐团购券", "bounds": [180, 360, 760, 440], "flags": ["clickable"], "src": "ocr"},
                                {"id": 3, "cls": "OcrText", "text": "收藏 1.2w", "bounds": [140, 920, 440, 975], "flags": ["clickable"], "src": "ocr"},
                                {"id": 4, "cls": "OcrText", "text": "评论", "bounds": [810, 920, 950, 975], "flags": ["clickable"], "src": "ocr"},
                            ],
                        },
                    }
                return {
                    "ok": True,
                    "observation": {
                        "snapshot_id": "snap_mt_pay_1",
                        "pkg": "com.sankuai.meituan",
                        "activity": "CashierActivity",
                        "tree_hash": "hash_mt_pay",
                        "node_count": 4,
                        "nodes": [
                            {"id": 1, "cls": "TextView", "text": "双人套餐订单", "bounds": [80, 180, 620, 240], "flags": []},
                            {"id": 2, "cls": "TextView", "text": "支付方式", "bounds": [80, 420, 920, 490], "flags": ["clickable"]},
                            {"id": 3, "cls": "Button", "res": "btn_pay", "text": "立即支付 ¥39.9", "bounds": [100, 840, 900, 930], "flags": ["clickable"]},
                            {"id": 4, "cls": "TextView", "text": "取消", "bounds": [40, 60, 150, 120], "flags": ["clickable"]},
                        ],
                    },
                }
            if method == "action.exec":
                exec_calls += 1
                if exec_calls == 1:
                    return {
                        "ok": False,
                        "executor_actual": "safety_net",
                        "fallback_reason": "safety_net_occupied",
                        "error_code": "SAFETY_NET_OCCUPIED",
                        "detail": "Foreground switched to Meituan cashier",
                        "observation": {
                            "snapshot_id": "snap_mt_pay_1",
                            "pkg": "com.sankuai.meituan",
                            "activity": "CashierActivity",
                            "tree_hash": "hash_mt_pay",
                            "node_count": 4,
                            "nodes": [
                                {"id": 1, "cls": "TextView", "text": "双人套餐订单", "bounds": [80, 180, 620, 240], "flags": []},
                                {"id": 2, "cls": "TextView", "text": "支付方式", "bounds": [80, 420, 920, 490], "flags": ["clickable"]},
                                {"id": 3, "cls": "Button", "res": "btn_pay", "text": "立即支付 ¥39.9", "bounds": [100, 840, 900, 930], "flags": ["clickable"]},
                                {"id": 4, "cls": "TextView", "text": "取消", "bounds": [40, 60, 150, 120], "flags": ["clickable"]},
                            ],
                        },
                    }
                # Approved payment click!
                assert params.get("approval_tree_hash") == "hash_mt_pay"
                return {
                    "ok": True,
                    "executor_actual": "esp32",
                    "detail": "esp_tap(500,885)",
                    "observation": {
                        "snapshot_id": "snap_mt_done",
                        "pkg": "com.sankuai.meituan",
                        "activity": "ResultActivity",
                        "tree_hash": "hash_mt_done",
                        "node_count": 4,
                        "nodes": [
                            {"id": 1, "cls": "TextView", "text": "支付成功", "bounds": [300, 300, 700, 380], "flags": []},
                            {"id": 2, "cls": "TextView", "text": "团购券码已生成", "bounds": [200, 420, 800, 480], "flags": []},
                            {"id": 3, "cls": "Button", "text": "查看订单", "bounds": [250, 600, 750, 680], "flags": ["clickable"]},
                            {"id": 4, "cls": "Button", "text": "返回首页", "bounds": [250, 720, 750, 800], "flags": ["clickable"]},
                        ],
                    },
                }
            return {"ok": True}

        ws, ws_task = await _connect_mock_device(
            ws_url,
            "enh-dev-01",
            dev["device_token"],
            ["intent", "a11y", "a11y_screenshot", "a11y_ime", "ocr", "safety_gate", "read_list", "esp32_touch"],
            mock_phone,
        )

        try:
            mcp_tools = (
                await client.post("/mcp", headers=hdr, json={"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
            ).json()["result"]["tools"]
            tool_names = {t["name"] for t in mcp_tools}
            assert "mobile_read_list" in tool_names

            mcp_list_res = (
                await client.post(
                    "/mcp",
                    headers=hdr,
                    json={
                        "jsonrpc": "2.0",
                        "id": 2,
                        "method": "tools/call",
                        "params": {"name": "mobile_read_list", "arguments": {"max_scrolls": 2}},
                    },
                )
            ).json()["result"]
            assert mcp_list_res["isError"] is False
            parsed_list = json.loads(mcp_list_res["content"][0]["text"])
            assert parsed_list["item_count"] == 3
            assert parsed_list["stop_reason"] == "end_of_list"

            mcp_blocked = (
                await client.post(
                    "/mcp",
                    headers=hdr,
                    json={
                        "jsonrpc": "2.0",
                        "id": 3,
                        "method": "tools/call",
                        "params": {
                            "name": "mobile_act",
                            "arguments": {"action": {"type": "open_app", "package": "com.agilebits.onepassword"}},
                        },
                    },
                )
            ).json()["result"]
            assert mcp_blocked["isError"] is True
            assert "SAFETY_GATE_BLOCKED" in mcp_blocked["content"][0]["text"]

            t_resp = await client.post(
                "/api/v1/tasks",
                headers=hdr,
                json={"app_group_code": "general_agent", "input_payload": {"goal": "从小红书点开美团团购并购买"}},
            )
            assert t_resp.status_code == 202
            task_id = t_resp.json()["id"]

            paused = await _wait_task(client, hdr, task_id)
            assert paused["status"] == "human_intervention"
            assert "立即支付" in paused["error_message"]
            assert paused["context_state"]["_pending_safety_tree_hash"] == "hash_mt_pay"
            assert vlm_calls == 0

            resumed = await client.post(f"/api/v1/tasks/{task_id}/resume?approve_pending_action=true", headers=hdr)
            assert resumed.status_code == 200

            finished = await _wait_task(client, hdr, task_id)
            assert finished["status"] == "succeeded"
            assert finished["output_result"]["order_status"] == "paid_after_human_approval"
        finally:
            await ws.close()
            await ws_task
