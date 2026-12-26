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
from app.core.protocol import ObservationEnvelope
from app.handlers.agentic_memory import (
    compress_history_into_capsules,
    format_capsules_for_prompt,
    sanitize_neutral_text,
    update_screen_ledger_and_detect_revisit,
)
from app.handlers.llm_client import ModelClient
from app.main import create_app


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


@pytest.fixture
async def live_server(tmp_path: Path):
    db_path = tmp_path / "test_artemis_opt.db"
    old_poll = settings.scheduler_poll_sec
    settings.scheduler_poll_sec = 0.1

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


def test_segment_capsule_compression_neutral_wording_and_scroll_merging():
    """
    Verifies ARTEMIS 3-Band Segment Capsule compression:
    - Enforces Neutral-Wording Contract (strips subjective verdict words, raw coordinates, and stale `#id`s)
    - Merges consecutive homogeneous scrolls into a single interval
    - Preserves concrete entities & failed paths while retaining active tail steps
    """
    cleaned = sanitize_neutral_text("已成功点击 #14 (520, 880) 完成登录，但支付彻底失败 [100,200]")
    assert "成功" not in cleaned
    assert "已完成" not in cleaned
    assert "彻底失败" not in cleaned
    assert "#14" not in cleaned
    assert "520" not in cleaned
    assert "100" not in cleaned

    raw_history: list[dict[str, Any]] = [
        {
            "step": 1,
            "pkg": "com.shop.app",
            "action": {"type": "open_app", "package": "com.shop.app"},
            "executor_actual": "intent",
            "ok": True,
            "screen_changed": True,
            "reflection": "已成功打开商城首页 #2 (500, 120)",
            "verified": True,
        },
        {
            "step": 2,
            "pkg": "com.shop.app",
            "action": {"type": "click_node", "selector": {"node_id": 5, "text": "优惠券"}, "x": 300, "y": 400},
            "executor_actual": "safety_net",
            "error_code": "SAFETY_NET_OCCUPIED",
            "ok": False,
            "screen_changed": False,
            "reflection": "操作失败，弹窗遮挡",
            "verified": True,
        },
    ]
    # Steps 3..6: 4 consecutive homogeneous scrolls
    for s in range(3, 7):
        raw_history.append(
            {
                "step": s,
                "pkg": "com.shop.app",
                "action": {"type": "scroll_node", "direction": "down"},
                "executor_actual": "a11y",
                "ok": True,
                "screen_changed": True,
                "reflection": "下滑列表",
                "verified": True,
            }
        )
    # Steps 7..14: active recent steps
    for s in range(7, 15):
        raw_history.append(
            {
                "step": s,
                "pkg": "com.shop.app",
                "action": {"type": "set_text", "text": f"query_{s}"},
                "executor_actual": "a11y",
                "ok": True,
                "screen_changed": True,
                "reflection": "输入查询词",
                "verified": True,
            }
        )

    active, capsules = compress_history_into_capsules(
        raw_history,
        [],
        active_keep=6,
        min_chunk_steps=4,
    )
    assert len(active) == 6
    assert active[0]["step"] == 9
    assert len(capsules) == 1

    cap = capsules[0]
    assert cap["start_step"] == 1
    assert cap["end_step"] == 8
    assert "com.shop.app" in cap["entities"]
    assert any("SAFETY_NET_OCCUPIED" in fp for fp in cap["failed_paths"])
    # Verify the 4 consecutive scrolls (Steps 3..6) were merged into a single interval!
    merged_scroll = [iv for iv in cap["intervals"] if iv["start_step"] == 3 and iv["end_step"] == 6]
    assert len(merged_scroll) == 1
    assert "连续执行 4 次" in merged_scroll[0]["text"]

    prompt_text = format_capsules_for_prompt(capsules)
    assert "520" not in prompt_text
    assert "#2" not in prompt_text
    assert "SAFETY_NET_OCCUPIED" in prompt_text


def test_perceptual_dhash_and_tree_hash_revisit_loop_detection():
    """
    Verifies full-history perceptual loop detection across A -> B -> A' transitions,
    even when the app hides its A11y tree (`node_count == 0`) and only 64-bit `visual_hash` (dHash) exists.
    """
    ledger: list[dict[str, Any]] = []
    obs_a1 = ObservationEnvelope(pkg="com.custom.canvas", node_count=0, visual_hash="f0f0f0f00f0f0f0f")
    ledger, hint1 = update_screen_ledger_and_detect_revisit(
        ledger,
        step_no=1,
        obs=obs_a1,
        last_history_entry=None,
    )
    assert hint1 == ""

    obs_b = ObservationEnvelope(pkg="com.custom.canvas", node_count=0, visual_hash="0000ffff0000ffff")
    ledger, hint2 = update_screen_ledger_and_detect_revisit(
        ledger,
        step_no=2,
        obs=obs_b,
        last_history_entry={
            "action": {"type": "click_node", "selector": {"text": "设置"}},
            "ok": True,
            "screen_changed": True,
        },
    )
    assert hint2 == ""

    # Step 3 returns to Screen A with 1-bit dHash noise (0xf0f0f0f00f0f0f0e -> distance 1 <= 4)
    obs_a2 = ObservationEnvelope(pkg="com.custom.canvas", node_count=0, visual_hash="f0f0f0f00f0f0f0e")
    ledger, hint3 = update_screen_ledger_and_detect_revisit(
        ledger,
        step_no=3,
        obs=obs_a2,
        last_history_entry={
            "action": {"type": "global_action", "act": "back"},
            "ok": True,
            "screen_changed": True,
        },
    )
    assert "第 1 步" in hint3
    assert "dHash高度相似(距离=1)" in hint3
    assert "click_node '设置'" in hint3


async def test_e2e_pro_profile_inspect_region_safety_net_burst_and_exit_checker(live_server, monkeypatch):
    """
    End-to-end verification of ARTEMIS-inspired closed loop in `pro` mode:
    1. `inspect_region` requests cropped zoom `[600, 800, 1000, 1000]`;
    2. Crop-local coordinates (`coord_space='crop'`, x=500, y=500) remap to full-screen `(800, 900)`;
    3. Device Safety Net blocks unexpected popup (`SAFETY_NET_OCCUPIED`) -> opens Execution Incident in prompt;
    4. Operator fires Fast-Action Burst (`decision='batch'`, `burst=True`) to dismiss popup & fill draft;
    5. Operator prematurely claims `decision='complete'` before tapping Send -> independent Exit Checker rejects;
    6. Operator taps Send -> Exit Checker audits and approves (`verdict='pass'`) -> task succeeds!
    """
    base = live_server["base_url"]
    ws_url = live_server["ws_url"]
    admin_hdr = {"X-Admin-Key": settings.admin_api_key}

    operator_prompts: list[str] = []
    checker_prompts: list[str] = []
    rpc_log: list[tuple[str, dict[str, Any]]] = []
    phone_state = {"popup": True, "draft_filled": False, "sent": False}

    async def fake_llm(self, system_prompt: str, user_prompt: str, *args, **kwargs) -> str:
        # Distinguish Read-Only Exit Checker vs Operator by system prompt
        if "Read-Only Exit Checker" in system_prompt:
            checker_prompts.append(user_prompt)
            if not phone_state["sent"]:
                return json.dumps(
                    {
                        "verdict": "incomplete",
                        "reason": "消息仍在输入框草稿中，尚未点击发送按钮",
                        "missing": "点击右下角『发送』按钮确认发出",
                    },
                    ensure_ascii=False,
                )
            return json.dumps(
                {
                    "verdict": "pass",
                    "reason": "页面已显示『已发送：明天上午十点开会』且输入框已清空",
                    "missing": "",
                },
                ensure_ascii=False,
            )

        operator_prompts.append(user_prompt)
        turn = len(operator_prompts)
        if turn == 1:
            return json.dumps(
                {
                    "thought": "右下角图标密集，先申请局部放大观察",
                    "decision": "inspect_region",
                    "crop_box": [600, 800, 1000, 1000],
                },
                ensure_ascii=False,
            )
        if turn == 2:
            assert "crop_box=[600, 800, 1000, 1000]" in user_prompt
            return json.dumps(
                {
                    "thought": "在放大图中心点击输入框",
                    "expected_outcome": "聚焦输入框",
                    "decision": "exec",
                    "coord_space": "crop",
                    "action": {"type": "tap_coord", "x": 500, "y": 500},
                },
                ensure_ascii=False,
            )
        if turn == 3:
            # Must surface the SAFETY_NET_OCCUPIED execution incident from Step 2!
            assert "Execution Incident" in user_prompt
            assert "SAFETY_NET_OCCUPIED" in user_prompt
            return json.dumps(
                {
                    "reflection": "端侧安全网拦截了突发广告弹窗，用瞬态连发关弹窗并填好消息",
                    "thought": "执行快速动作连发：关闭弹窗并填入会议通知",
                    "expected_outcome": "弹窗关闭且文字填入输入框",
                    "decision": "batch",
                    "burst": True,
                    "batch_actions": [
                        {"type": "click_node", "selector": {"node_id": 1, "text": "关闭广告"}, "wait_after_ms": 120},
                        {"type": "set_text", "selector": {"node_id": 2}, "text": "明天上午十点开会", "clear_first": True},
                    ],
                },
                ensure_ascii=False,
            )
        if turn == 4:
            # Active incident must be cleared once Step 3 batch succeeded and changed screen!
            assert "SAFETY_NET_OCCUPIED" not in user_prompt.split("【近期操作轨迹】")[0]
            # Prematurely claim complete before tapping Send!
            return json.dumps(
                {
                    "reflection": "文字已输入",
                    "thought": "已经输入完通知内容，完成任务",
                    "decision": "complete",
                    "extracted_data": {"sent_text": "明天上午十点开会"},
                },
                ensure_ascii=False,
            )
        # Turn 5: after Exit Checker rejected premature completion!
        if turn == 5:
            assert "CHECKER_INCOMPLETE" in user_prompt
            return json.dumps(
                {
                    "reflection": "终审提醒尚未点击发送按钮",
                    "thought": "立即点击发送按钮",
                    "expected_outcome": "消息发出",
                    "decision": "exec",
                    "idempotent": False,
                    "action": {"type": "click_node", "selector": {"node_id": 3, "text": "发送"}, "x": 900, "y": 920},
                },
                ensure_ascii=False,
            )
        # Turn 6: after tapping Send succeeded, the CHECKER_INCOMPLETE incident auto-resolved!
        assert "CHECKER_INCOMPLETE" not in user_prompt
        return json.dumps(
            {
                "reflection": "消息气泡已出现在会话中",
                "thought": "消息已确认发出，任务闭环",
                "decision": "complete",
                "extracted_data": {"sent_text": "明天上午十点开会", "confirmed": True},
            },
            ensure_ascii=False,
        )

    monkeypatch.setattr(ModelClient, "is_configured", property(lambda self: True))
    monkeypatch.setattr(ModelClient, "complete_text", fake_llm)
    monkeypatch.setattr(ModelClient, "complete_vision", fake_llm)

    async with httpx.AsyncClient(base_url=base, timeout=15.0) as client:
        ten = (await client.post("/api/v1/tenants", headers=admin_hdr, json={"code": "artemis_t", "name": "Artemis Tenant"})).json()
        hdr = {"X-API-Key": ten["api_key"]}
        await client.post(
            "/api/v1/app-groups",
            headers=hdr,
            json={
                "code": "pro_chat_agent",
                "name": "Pro 终审消息助手",
                "required_capabilities": ["intent", "a11y"],
                "policy_json": {"observe_mode": "som_hybrid", "profile": "pro"},
                "handler_type": "agentic_mobile",
                "default_max_steps": 14,
            },
        )
        dev = (await client.post("/api/v1/devices/provision", headers=admin_hdr, json={"device_id": "artemis-dev-1"})).json()

        def current_obs(crop_box: list[int] | None = None) -> dict[str, Any]:
            if phone_state["sent"]:
                return {
                    "snapshot_id": "s_sent",
                    "pkg": "com.team.im",
                    "activity": "ChatActivity",
                    "tree_hash": "h_sent",
                    "node_count": 3,
                    "nodes": [
                        {"id": 1, "cls": "TextView", "text": "已发送：明天上午十点开会", "bounds": [200, 500, 920, 580], "flags": []},
                        {"id": 2, "cls": "EditText", "text": "", "hint": "输入消息", "bounds": [60, 880, 820, 960], "flags": ["editable", "clickable"]},
                        {"id": 3, "cls": "OcrText", "src": "ocr", "text": "语音", "bounds": [840, 880, 960, 960], "flags": ["clickable"]},
                    ],
                    "screenshot_b64": "ZmFrZV9qcGVn",
                    "crop_box": crop_box,
                }
            if phone_state["draft_filled"]:
                return {
                    "snapshot_id": "s_draft",
                    "pkg": "com.team.im",
                    "activity": "ChatActivity",
                    "tree_hash": "h_draft",
                    "node_count": 3,
                    "nodes": [
                        {"id": 1, "cls": "TextView", "text": "研发群", "bounds": [300, 50, 700, 110], "flags": []},
                        {"id": 2, "cls": "EditText", "text": "明天上午十点开会", "bounds": [60, 880, 820, 960], "flags": ["editable", "clickable"]},
                        {"id": 3, "cls": "Button", "text": "发送", "bounds": [840, 880, 960, 960], "flags": ["clickable"]},
                    ],
                    "screenshot_b64": "ZmFrZV9qcGVn",
                    "crop_box": crop_box,
                }
            return {
                "snapshot_id": "s_init",
                "pkg": "com.team.im",
                "activity": "ChatActivity",
                "tree_hash": "h_init",
                "node_count": 3,
                "nodes": [
                    {"id": 1, "cls": "Button", "win": "dialog", "text": "关闭广告", "bounds": [700, 200, 900, 280], "flags": ["clickable"]},
                    {"id": 2, "cls": "EditText", "text": "", "bounds": [60, 880, 820, 960], "flags": ["editable", "clickable"]},
                    {"id": 3, "cls": "OcrText", "src": "ocr", "text": "更多", "bounds": [840, 880, 960, 960], "flags": ["clickable"]},
                ],
                "screenshot_b64": "ZmFrZV9qcGVn",
                "crop_box": crop_box,
            }

        async def mock_phone(method: str, params: dict[str, Any]):
            rpc_log.append((method, params))
            if method == "env.reset":
                return {"ok": True}
            if method == "observe.snapshot":
                return {
                    "ok": True,
                    "executor_actual": "a11y",
                    "observation": current_obs(params.get("crop_box")),
                }
            if method == "action.exec":
                act = params.get("action") or {}
                if act.get("type") == "tap_coord":
                    # Verify crop_box=[600,800,1000,1000] + (500,500) remapped to (800,900)!
                    assert act.get("x") == 800
                    assert act.get("y") == 900
                    # Simulate PreExecutionSafetyNet blocking unexpected popup
                    return {
                        "ok": False,
                        "executor_actual": "safety_net",
                        "fallback_reason": "safety_net_occupied",
                        "error_code": "SAFETY_NET_OCCUPIED",
                        "detail": "Unexpected modal dialog now covers target area (关闭广告)",
                        "observation": current_obs(),
                    }
                if act.get("type") == "click_node":
                    phone_state["sent"] = True
                    return {
                        "ok": True,
                        "executor_actual": "a11y",
                        "observation": current_obs(),
                    }
            if method == "action.batch":
                assert params.get("burst") is True
                assert len(params.get("steps") or []) == 2
                phone_state["popup"] = False
                phone_state["draft_filled"] = True
                return {
                    "ok": True,
                    "executor_actual": "a11y",
                    "observation": current_obs(),
                }
            return {"ok": True, "executor_actual": "a11y", "observation": current_obs()}

        ws = await websockets.connect(
            f"{ws_url}?device_id=artemis-dev-1",
            additional_headers={"Authorization": f"Bearer {dev['device_token']}"},
        )
        await ws.send(
            json.dumps(
                {
                    "jsonrpc": "2.0",
                    "id": "reg_artemis",
                    "method": "device.register",
                    "params": {
                        "device_id": "artemis-dev-1",
                        "pool_name": "standard",
                        "model": "TouchLink Pro Phone",
                        "android_api": 35,
                        "screen_w": 1080,
                        "screen_h": 2400,
                        "capabilities": ["intent", "a11y", "esp32_touch"],
                        "installed_packages": ["com.team.im"],
                        "esp32_ready": True,
                        "esp32_touch_ready": True,
                    },
                }
            )
        )
        await ws.recv()

        async def phone_loop():
            try:
                async for raw in ws:
                    frame = json.loads(raw)
                    method = frame.get("method")
                    if not method:
                        continue
                    res = await mock_phone(method, frame.get("params") or {})
                    if frame.get("id") is not None:
                        await ws.send(json.dumps({"jsonrpc": "2.0", "id": frame["id"], "result": res}))
            except websockets.ConnectionClosed:
                pass

        loop_task = asyncio.create_task(phone_loop())
        try:
            created = (
                await client.post(
                    "/api/v1/tasks",
                    headers=hdr,
                    json={
                        "app_group_code": "pro_chat_agent",
                        "input_payload": {"goal": "在研发群发送『明天上午十点开会』"},
                    },
                )
            ).json()

            deadline = asyncio.get_event_loop().time() + 12.0
            final_task = None
            while asyncio.get_event_loop().time() < deadline:
                r = await client.get(f"/api/v1/tasks/{created['id']}", headers=hdr)
                data = r.json()
                if data["status"] in ("succeeded", "failed", "cancelled", "human_intervention"):
                    final_task = data
                    break
                await asyncio.sleep(0.08)

            assert final_task is not None
            assert final_task["status"] == "succeeded"
            assert final_task["output_result"]["confirmed"] is True
            # Exit Checker ran twice: once rejecting premature draft, once approving sent message
            assert len(checker_prompts) == 2
            assert any(m == "action.batch" for m, _ in rpc_log)
        finally:
            await ws.close()
            await loop_task
