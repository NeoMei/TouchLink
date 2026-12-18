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
from app.handlers.llm_client import ModelClient
from app.main import create_app


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


@pytest.fixture
async def live_server(tmp_path: Path):
    db_path = tmp_path / "test_brain_mcp.db"
    old_poll = settings.scheduler_poll_sec
    settings.scheduler_poll_sec = 0.12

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
        await asyncio.sleep(0.05)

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
    installed_packages: list[str],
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
                "id": "reg_1",
                "method": "device.register",
                "params": {
                    "device_id": device_id,
                    "pool_name": "standard",
                    "model": "TouchLink Bench Phone",
                    "android_api": 35,
                    "screen_w": 1080,
                    "screen_h": 2400,
                    "capabilities": capabilities,
                    "installed_packages": installed_packages,
                    "esp32_ready": "esp32_touch" in capabilities,
                    "esp32_touch_ready": "esp32_touch" in capabilities,
                    "esp32_battery": 91,
                    "phone_battery": 87,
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
        await asyncio.sleep(0.1)
    raise AssertionError(f"Task {task_id} timed out")


async def test_agentic_brain_cross_app_memory_and_skill_injection(live_server, monkeypatch):
    """
    Benchmark Scenario 1:
    - Cross-app information transfer (Notes -> Amap navigation search) using Working Memory
    - AppSkill tips injected into prompt
    - Plan + History + Reflection verified across steps
    """
    base = live_server["base_url"]
    features = []
    live_server["app"].state.ws_hub.on_feature = lambda _, name: features.append(name)
    ws_url = live_server["ws_url"]
    admin_hdr = {"X-Admin-Key": settings.admin_api_key}

    prompts_seen: list[str] = []

    async def fake_llm(self, system_prompt: str, user_prompt: str, *args, **kwargs) -> str:
        prompts_seen.append(user_prompt)
        call_no = len(prompts_seen)
        if call_no == 1:
            # Verify skill tip & installed apps were injected on Step 1
            assert "优先直达目标包名" in user_prompt
            assert "com.autonavi.minimap" in user_prompt
            return json.dumps(
                {
                    "reflection": "",
                    "plan": ["1. 从备忘录提取目的地 [done]", "2. 打开高德地图搜索 [in_progress]"],
                    "memory_patch": {"destination": "杭州西湖断桥残雪"},
                    "thought": "已在备忘录读取到目的地，写入工作记忆并 L1 拉起高德地图",
                    "expected_outcome": "前台切换到高德地图首页",
                    "decision": "exec",
                    "executor": "intent",
                    "action": {"type": "open_app", "package": "com.autonavi.minimap"},
                },
                ensure_ascii=False,
            )
        if call_no == 2:
            # Verify Working Memory + Action History + Plan are carried forward!
            assert "杭州西湖断桥残雪" in user_prompt
            assert "open_app" in user_prompt
            return json.dumps(
                {
                    "reflection": "高德地图已成功打开",
                    "plan": ["1. 从备忘录提取目的地 [done]", "2. 输入地址搜索 [in_progress]"],
                    "memory_patch": {},
                    "thought": "在搜索框注入工作记忆中的地址并提交",
                    "expected_outcome": "出现西湖断桥残雪搜索结果",
                    "decision": "exec",
                    "executor": "auto",
                    "action": {
                        "type": "set_text",
                        "selector": {"node_id": 2},
                        "text": "杭州西湖断桥残雪",
                        "clear_first": True,
                        "submit": True,
                    },
                },
                ensure_ascii=False,
            )
        return json.dumps(
            {
                "reflection": "已展示导航路线结果",
                "plan": ["1. 提取目的地 [done]", "2. 地图搜索 [done]"],
                "memory_patch": {"distance": "4.2公里"},
                "thought": "已成功查到路线信息，完成任务",
                "decision": "complete",
                "extracted_data": {"destination": "杭州西湖断桥残雪", "distance": "4.2公里"},
            },
            ensure_ascii=False,
        )

    monkeypatch.setattr(ModelClient, "is_configured", property(lambda self: True))
    monkeypatch.setattr(ModelClient, "complete_text", fake_llm)
    monkeypatch.setattr(ModelClient, "complete_vision", fake_llm)

    async with httpx.AsyncClient(base_url=base, timeout=15.0) as client:
        ten = (await client.post("/api/v1/tenants", headers=admin_hdr, json={"code": "bench1", "name": "Bench 1"})).json()
        hdr = {"X-API-Key": ten["api_key"]}

        # Add a tenant-specific AppSkill tip via /api/v1/skills
        sk = await client.post(
            "/api/v1/skills",
            headers=hdr,
            json={
                "app_package": "*",
                "title": "跨App效率规范",
                "tip_content": "优先直达目标包名并用 working_memory 传递跨应用字段。",
                "priority": 10,
            },
        )
        assert sk.status_code == 200
        skills_list = (await client.get("/api/v1/skills", headers=hdr)).json()
        assert len(skills_list) == 1

        await client.post(
            "/api/v1/app-groups",
            headers=hdr,
            json={
                "code": "general_agent",
                "name": "通用自主 Agent",
                "required_capabilities": ["intent", "a11y"],
                "policy_json": {"observe_mode": "som_hybrid", "auto_fallback_to_esp32": True},
                "handler_type": "agentic_mobile",
                "default_max_steps": 12,
            },
        )
        dev = (await client.post("/api/v1/devices/provision", headers=admin_hdr, json={"device_id": "bench-dev-1"})).json()

        screen = {"state": "notes"}

        async def mock_phone(method: str, params: dict[str, Any]):
            if method == "env.reset":
                return {"ok": True}
            if method == "observe.snapshot":
                return {
                    "ok": True,
                    "executor_actual": "a11y",
                    "observation": {
                        "pkg": "com.android.notes",
                        "activity": "NoteDetailActivity",
                        "tree_hash": "hash_notes_1",
                        "node_count": 6,
                        "nodes": [
                            {"id": 1, "cls": "TextView", "text": "周末出行地点：杭州西湖断桥残雪", "bounds": [40, 200, 960, 280], "flags": []},
                            {"id": 2, "cls": "TextView", "text": "返回", "bounds": [20, 40, 140, 100], "flags": ["clickable"]},
                            {"id": 3, "cls": "TextView", "text": "编辑", "bounds": [820, 40, 960, 100], "flags": ["clickable"]},
                            {"id": 4, "cls": "TextView", "text": "分享", "bounds": [700, 40, 810, 100], "flags": ["clickable"]},
                            {"id": 5, "cls": "TextView", "text": "备注：上午10点集合", "bounds": [40, 300, 960, 360], "flags": []},
                            {"id": 6, "cls": "TextView", "text": "收藏", "bounds": [40, 900, 200, 960], "flags": ["clickable"]},
                        ],
                        "screenshot_b64": "ZmFrZV9zb21famVn",
                        "screenshot_source": "a11y",
                        "som_overlay": bool(params.get("som_overlay")),
                    },
                }
            if method == "action.exec":
                act = params.get("action") or {}
                if act.get("type") == "open_app" and act.get("package") == "com.autonavi.minimap":
                    screen["state"] = "amap_home"
                    return {
                        "ok": True,
                        "executor_actual": "intent",
                        "observation": {
                            "pkg": "com.autonavi.minimap",
                            "activity": "MapActivity",
                            "tree_hash": "hash_amap_home",
                            "node_count": 5,
                            "nodes": [
                                {"id": 1, "cls": "TextView", "text": "高德地图", "bounds": [40, 40, 300, 90], "flags": []},
                                {"id": 2, "cls": "EditText", "text": "查找地点、公交、地铁", "bounds": [60, 120, 940, 190], "flags": ["clickable", "editable"]},
                                {"id": 3, "cls": "TextView", "text": "路线", "bounds": [100, 910, 260, 970], "flags": ["clickable"]},
                                {"id": 4, "cls": "TextView", "text": "附近", "bounds": [400, 910, 560, 970], "flags": ["clickable"]},
                                {"id": 5, "cls": "TextView", "text": "我的", "bounds": [740, 910, 900, 970], "flags": ["clickable"]},
                            ],
                        },
                    }
                if act.get("type") == "set_text":
                    assert act.get("clear_first") is True
                    assert act.get("text") == "杭州西湖断桥残雪"
                    screen["state"] = "amap_result"
                    return {
                        "ok": True,
                        "executor_actual": "a11y",
                        "observation": {
                            "pkg": "com.autonavi.minimap",
                            "activity": "SearchResultActivity",
                            "tree_hash": "hash_amap_result",
                            "node_count": 5,
                            "nodes": [
                                {"id": 1, "cls": "TextView", "text": "杭州西湖断桥残雪", "bounds": [60, 160, 800, 220], "flags": []},
                                {"id": 2, "cls": "TextView", "text": "距您 4.2公里", "bounds": [60, 230, 500, 280], "flags": []},
                                {"id": 3, "cls": "Button", "text": "导航", "bounds": [700, 200, 940, 270], "flags": ["clickable"]},
                                {"id": 4, "cls": "Button", "text": "路线", "bounds": [450, 200, 680, 270], "flags": ["clickable"]},
                                {"id": 5, "cls": "Button", "text": "收藏", "bounds": [200, 200, 420, 270], "flags": ["clickable"]},
                            ],
                        },
                    }
            return {"ok": True, "executor_actual": "a11y"}

        ws, wt = await _connect_mock_device(
            ws_url,
            "bench-dev-1",
            dev["device_token"],
            capabilities=["intent", "a11y", "esp32_touch"],
            installed_packages=["com.android.notes", "com.autonavi.minimap"],
            handler_fn=mock_phone,
        )
        try:
            created = (
                await client.post(
                    "/api/v1/tasks",
                    headers=hdr,
                    json={"app_group_code": "general_agent", "input_payload": {"goal": "看备忘录里的目的地并用高德查距离"}},
                )
            ).json()
            final_task = await _wait_task(client, hdr, created["id"])
            assert final_task["status"] == "succeeded"
            assert features == ["task_started", "task_succeeded"]
            assert final_task["output_result"]["destination"] == "杭州西湖断桥残雪"
            assert final_task["output_result"]["distance"] == "4.2公里"
            assert final_task["output_result"]["working_memory"]["destination"] == "杭州西湖断桥残雪"
            assert len(prompts_seen) == 3
        finally:
            await ws.close()
            await wt


async def test_agentic_brain_stuck_self_recovery_som_and_esp32_escalation(live_server, monkeypatch):
    """
    Benchmark Scenario 2:
    - Screen stays unchanged (same tree_hash) after L2 click (simulating anti-injection / obscured UI)
    - Stage 1 recovery automatically triggers SoM screenshot observation
    - Stage 2 recovery automatically escalates executor to ESP32 physical HID -> unlocks screen -> completes!
    """
    base = live_server["base_url"]
    ws_url = live_server["ws_url"]
    admin_hdr = {"X-Admin-Key": settings.admin_api_key}

    call_idx = {"n": 0}

    async def fake_llm(self, system_prompt: str, user_prompt: str, *args, **kwargs) -> str:
        call_idx["n"] += 1
        if "已解锁目标页" in user_prompt:
            return json.dumps(
                {
                    "reflection": "ESP32 物理点击成功穿透拦截并进入目标页",
                    "thought": "目标已达成",
                    "decision": "complete",
                    "extracted_data": {"unlocked": True},
                },
                ensure_ascii=False,
            )
        return json.dumps(
            {
                "reflection": "尝试点击确认按钮",
                "thought": "点击确认按钮",
                "expected_outcome": "进入目标页",
                "decision": "exec",
                "executor": "auto",
                "action": {"type": "click_node", "selector": {"node_id": 1}, "x": 500, "y": 500},
            },
            ensure_ascii=False,
        )

    monkeypatch.setattr(ModelClient, "is_configured", property(lambda self: True))
    monkeypatch.setattr(ModelClient, "complete_text", fake_llm)
    monkeypatch.setattr(ModelClient, "complete_vision", fake_llm)

    async with httpx.AsyncClient(base_url=base, timeout=15.0) as client:
        ten = (await client.post("/api/v1/tenants", headers=admin_hdr, json={"code": "bench2", "name": "Bench 2"})).json()
        hdr = {"X-API-Key": ten["api_key"]}
        await client.post(
            "/api/v1/app-groups",
            headers=hdr,
            json={
                "code": "stuck_test",
                "name": "自愈测试组",
                "required_capabilities": ["intent", "a11y"],
                "policy_json": {"observe_mode": "ui_tree_first", "auto_fallback_to_esp32": True},
                "handler_type": "agentic_mobile",
                "default_max_steps": 12,
            },
        )
        dev = (await client.post("/api/v1/devices/provision", headers=admin_hdr, json={"device_id": "bench-dev-2"})).json()

        seen_som_observe = {"flag": False}
        seen_esp32_exec = {"flag": False}

        def stuck_obs(with_shot: bool = False, som: bool = False):
            return {
                "pkg": "com.hard.app",
                "activity": "ProtectedActivity",
                "tree_hash": "stuck_hash_same",
                "node_count": 5,
                "nodes": [
                    {"id": 1, "cls": "Button", "text": "确认", "bounds": [300, 450, 700, 550], "flags": ["clickable"]},
                    {"id": 2, "cls": "TextView", "text": "标题", "bounds": [100, 80, 900, 140], "flags": []},
                    {"id": 3, "cls": "TextView", "text": "说明1", "bounds": [100, 160, 900, 220], "flags": []},
                    {"id": 4, "cls": "TextView", "text": "说明2", "bounds": [100, 240, 900, 300], "flags": []},
                    {"id": 5, "cls": "TextView", "text": "取消", "bounds": [300, 600, 700, 680], "flags": ["clickable"]},
                ],
                "screenshot_b64": "ZmFrZV9zb20=" if with_shot else None,
                "screenshot_source": "a11y" if with_shot else "none",
                "som_overlay": som,
            }

        async def mock_phone(method: str, params: dict[str, Any]):
            if method == "env.reset":
                return {"ok": True}
            if method == "observe.snapshot":
                if params.get("include_screenshot") and params.get("som_overlay"):
                    seen_som_observe["flag"] = True
                return {
                    "ok": True,
                    "executor_actual": "a11y",
                    "observation": stuck_obs(bool(params.get("include_screenshot")), bool(params.get("som_overlay"))),
                }
            if method == "action.exec":
                if params.get("executor") == "esp32":
                    seen_esp32_exec["flag"] = True
                    return {
                        "ok": True,
                        "executor_actual": "esp32",
                        "observation": {
                            "pkg": "com.hard.app",
                            "activity": "UnlockedActivity",
                            "tree_hash": "unlocked_hash_new",
                            "node_count": 5,
                            "nodes": [
                                {"id": 1, "cls": "TextView", "text": "已解锁目标页", "bounds": [100, 200, 900, 280], "flags": []},
                                {"id": 2, "cls": "TextView", "text": "完成", "bounds": [100, 300, 900, 360], "flags": []},
                                {"id": 3, "cls": "TextView", "text": "返回", "bounds": [100, 400, 300, 460], "flags": ["clickable"]},
                                {"id": 4, "cls": "TextView", "text": "更多", "bounds": [400, 400, 600, 460], "flags": ["clickable"]},
                                {"id": 5, "cls": "TextView", "text": "详情", "bounds": [700, 400, 900, 460], "flags": ["clickable"]},
                            ],
                        },
                    }
                # Software click succeeds nominally, but screen does not change!
                return {
                    "ok": True,
                    "executor_actual": "a11y",
                    "observation": stuck_obs(bool(params.get("include_screenshot")), bool(params.get("som_overlay"))),
                }
            return {"ok": True}

        ws, wt = await _connect_mock_device(
            ws_url,
            "bench-dev-2",
            dev["device_token"],
            capabilities=["intent", "a11y", "esp32_touch"],
            installed_packages=["com.hard.app"],
            handler_fn=mock_phone,
        )
        try:
            created = (
                await client.post(
                    "/api/v1/tasks",
                    headers=hdr,
                    json={"app_group_code": "stuck_test", "input_payload": {"goal": "点击确认进入目标页"}},
                )
            ).json()
            final_task = await _wait_task(client, hdr, created["id"])
            assert final_task["status"] == "succeeded"
            assert final_task["output_result"]["unlocked"] is True
            assert seen_som_observe["flag"] is True, "Stage 1 SoM vision escalation must trigger on stuck screen"
            assert seen_esp32_exec["flag"] is True, "Stage 2 ESP32 physical HID escalation must trigger on repeated stuck"
        finally:
            await ws.close()
            await wt


async def test_mcp_streamable_http_full_protocol_and_isolation(live_server):
    """
    Benchmark Scenario 3:
    Verifies MCP Streamable HTTP endpoint (POST /mcp):
    - initialize, notifications/initialized, tools/list
    - mobile_list_devices, mobile_list_apps, mobile_observe (text + SoM image), mobile_act
    - strict multi-tenant device isolation
    """
    base = live_server["base_url"]
    features = []
    live_server["app"].state.ws_hub.on_feature = lambda _, name: features.append(name)
    ws_url = live_server["ws_url"]
    admin_hdr = {"X-Admin-Key": settings.admin_api_key}

    async with httpx.AsyncClient(base_url=base, timeout=15.0) as client:
        ten_a = (await client.post("/api/v1/tenants", headers=admin_hdr, json={"code": "mcp_a", "name": "MCP A"})).json()
        ten_b = (await client.post("/api/v1/tenants", headers=admin_hdr, json={"code": "mcp_b", "name": "MCP B"})).json()
        hdr_a = {"X-API-Key": ten_a["api_key"]}
        hdr_b = {"X-API-Key": ten_b["api_key"]}

        dev_a = (
            await client.post(
                "/api/v1/devices/provision",
                headers=admin_hdr,
                json={"device_id": "mcp-phone-a", "tenant_id": ten_a["id"], "pool_name": "standard"},
            )
        ).json()

        async def mock_phone(method: str, params: dict[str, Any]):
            if method == "device.list_apps":
                return {
                    "ok": True,
                    "count": 2,
                    "apps": [
                        {"package": "com.tencent.mm", "label": "微信"},
                        {"package": "com.autonavi.minimap", "label": "高德地图"},
                    ],
                }
            if method == "observe.snapshot":
                return {
                    "ok": True,
                    "observation": {
                        "pkg": "com.android.settings",
                        "activity": "Settings",
                        "tree_hash": "mcp_obs_1",
                        "node_count": 1,
                        "ime_visible": False,
                        "window_count": 1,
                        "nodes": [
                            {"id": 1, "cls": "TextView", "text": "电池", "bounds": [40, 300, 960, 380], "flags": ["clickable"]}
                        ],
                        "screenshot_b64": "ZmFrZV9zb21faW1hZ2U=",
                        "screenshot_source": "a11y",
                        "som_overlay": bool(params.get("som_overlay")),
                    },
                }
            if method == "action.exec":
                return {
                    "ok": True,
                    "executor_actual": "a11y",
                    "latency_ms": 42,
                    "observation": {"pkg": "com.android.settings", "node_count": 1, "nodes": []},
                }
            if method == "action.batch":
                return {"ok": len(params["steps"]) == 2}
            return {"ok": True}

        ws, wt = await _connect_mock_device(
            ws_url,
            "mcp-phone-a",
            dev_a["device_token"],
            capabilities=["intent", "a11y", "esp32_touch"],
            installed_packages=["com.tencent.mm", "com.autonavi.minimap"],
            handler_fn=mock_phone,
        )
        try:
            # 1. MCP initialize
            init_r = (
                await client.post(
                    "/mcp",
                    headers=hdr_a,
                    json={"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}},
                )
            ).json()
            assert init_r["result"]["serverInfo"]["name"] == "touchlink-mobile-mcp"

            # 2. notifications/initialized -> 202
            notif_r = await client.post(
                "/mcp",
                headers=hdr_a,
                json={"jsonrpc": "2.0", "method": "notifications/initialized"},
            )
            assert notif_r.status_code == 202

            # 3. tools/list
            tools_r = (
                await client.post(
                    "/mcp",
                    headers=hdr_a,
                    json={"jsonrpc": "2.0", "id": 2, "method": "tools/list"},
                )
            ).json()
            tool_names = {t["name"] for t in tools_r["result"]["tools"]}
            assert {"mobile_list_devices", "mobile_list_apps", "mobile_observe", "mobile_act", "mobile_batch", "mobile_run_task"}.issubset(tool_names)

            # 4. mobile_list_devices (Tenant A sees phone, Tenant B does NOT)
            devs_a = (
                await client.post(
                    "/mcp",
                    headers=hdr_a,
                    json={"jsonrpc": "2.0", "id": 3, "method": "tools/call", "params": {"name": "mobile_list_devices", "arguments": {}}},
                )
            ).json()
            assert "mcp-phone-a" in devs_a["result"]["content"][0]["text"]

            forbid_b = (
                await client.post(
                    "/mcp",
                    headers=hdr_b,
                    json={"jsonrpc": "2.0", "id": 4, "method": "tools/call", "params": {"name": "mobile_observe", "arguments": {"device_id": "mcp-phone-a"}}},
                )
            ).json()
            assert forbid_b["result"]["isError"] is True

            # 5. mobile_list_apps
            apps_r = (
                await client.post(
                    "/mcp",
                    headers=hdr_a,
                    json={"jsonrpc": "2.0", "id": 5, "method": "tools/call", "params": {"name": "mobile_list_apps", "arguments": {"device_id": "mcp-phone-a"}}},
                )
            ).json()
            assert "高德地图" in apps_r["result"]["content"][0]["text"]

            # 6. mobile_observe -> returns text UI tree + SoM image block!
            obs_r = (
                await client.post(
                    "/mcp",
                    headers=hdr_a,
                    json={"jsonrpc": "2.0", "id": 6, "method": "tools/call", "params": {"name": "mobile_observe", "arguments": {"include_screenshot": True, "som_overlay": True}}},
                )
            ).json()
            contents = obs_r["result"]["content"]
            assert len(contents) == 2
            assert "som_overlay=True" in contents[0]["text"]
            assert "#1 TextView" in contents[0]["text"]
            assert contents[1]["type"] == "image"
            assert contents[1]["data"] == "ZmFrZV9zb21faW1hZ2U="

            # 7. mobile_act (with stealth anti-risk-control humanize profile)
            act_r = (
                await client.post(
                    "/mcp",
                    headers=hdr_a,
                    json={
                        "jsonrpc": "2.0",
                        "id": 7,
                        "method": "tools/call",
                        "params": {
                            "name": "mobile_act",
                            "arguments": {"action": {"type": "click_node", "selector": {"node_id": 1}}, "humanize": "stealth"},
                        },
                    },
                )
            ).json()
            assert act_r["result"]["isError"] is False
            for n in (1, 2):
                batch = (await client.post("/mcp", headers=hdr_a, json={
                    "jsonrpc": "2.0", "id": 7 + n, "method": "tools/call",
                    "params": {"name": "mobile_batch", "arguments": {"steps": [{"type": "home"}] * n}},
                })).json()
                assert batch["result"]["isError"] is (n == 1)
            assert features == ["mobile_observed", "mobile_action_succeeded", "mobile_batch_succeeded"]
        finally:
            await ws.close()
            await wt


@pytest.mark.asyncio
async def test_authenticated_phone_piggybacks_usage_without_new_rpc(live_server):
    from app.services.feature_counts import FeatureCounts
    import time

    counts = FeatureCounts("mock", "x"*40)
    hub = live_server["app"].state.ws_hub
    hub.on_usage = counts.lifecycle
    async with httpx.AsyncClient(base_url=live_server["base_url"]) as client:
        dev = (await client.post("/api/v1/devices/provision",
                                 headers={"X-Admin-Key": settings.admin_api_key},
                                 json={"device_id": "test-lifecycle"})).json()
        async def reply(method, params):
            return {"ok": True}

        ws, task = await _connect_mock_device(live_server["ws_url"], "test-lifecycle", dev["device_token"], [], [], reply)
        try:
            start = int(time.time() * 1000)
            events = [{"name": "app_started", "at": start-5000},
                      {"name": "app_foreground", "at": start, "seconds": 5}]
            for params in [{}, {"app_usage": events}, {"app_usage": events}, {"app_usage": "invalid"}]:
                await ws.send(json.dumps({"jsonrpc": "2.0", "method": "device.heartbeat", "params": params}))
            for _ in range(50):
                if counts.size >= 2:
                    break
                await asyncio.sleep(.02)
            assert (await client.get("/readyz")).json()["online_devices"] == 1
            assert counts.size == 2
        finally:
            await ws.close()
            await task
