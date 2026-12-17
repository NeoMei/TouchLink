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
from app.main import create_app


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


def _wechat_tree(rows: list[tuple[str, str, str, int]]) -> dict[str, Any]:
    """Builds a realistic compact Android Accessibility UI tree for WeChat chat list."""
    nodes: list[dict[str, Any]] = [
        {"id": 1, "cls": "TextView", "text": "微信", "bounds": [40, 40, 200, 95], "flags": []},
        {"id": 2, "cls": "TextView", "text": "微信", "bounds": [60, 930, 190, 985], "flags": ["clickable", "selected"]},
        {"id": 3, "cls": "TextView", "text": "通讯录", "bounds": [300, 930, 440, 985], "flags": ["clickable"]},
    ]
    nid = 10
    for idx, (conv, preview, tlabel, unread) in enumerate(rows):
        y1 = 150 + idx * 120
        y2 = y1 + 90
        if unread > 0:
            nodes.append(
                {
                    "id": nid,
                    "cls": "TextView",
                    "res": "unread_badge",
                    "text": str(unread),
                    "desc": f"{unread}条未读",
                    "bounds": [120, y1, 170, y1 + 40],
                    "flags": [],
                }
            )
            nid += 1
        nodes.append(
            {
                "id": nid,
                "cls": "TextView",
                "res": "nick",
                "text": conv,
                "bounds": [200, y1 + 5, 650, y1 + 42],
                "flags": ["clickable"],
            }
        )
        nid += 1
        nodes.append(
            {
                "id": nid,
                "cls": "TextView",
                "res": "time",
                "text": tlabel,
                "bounds": [820, y1 + 5, 960, y1 + 40],
                "flags": [],
            }
        )
        nid += 1
        nodes.append(
            {
                "id": nid,
                "cls": "TextView",
                "res": "preview",
                "text": preview,
                "bounds": [200, y1 + 48, 860, y2],
                "flags": [],
            }
        )
        nid += 1

    return {
        "ts_ms": 1797254400000,
        "pkg": "com.tencent.mm",
        "activity": "com.tencent.mm.ui.LauncherUI",
        "screen_w": 1080,
        "screen_h": 2400,
        "tree_hash": f"wx_{len(rows)}_{nid}",
        "node_count": len(nodes),
        "nodes": nodes,
        "screenshot_b64": None,
        "screenshot_source": "none",
        "screenshot_blocked": False,
    }


def _douyin_tree(rows: list[tuple[str, str, str, int]]) -> dict[str, Any]:
    """Builds a realistic compact UI tree for Douyin Messages tab."""
    nodes: list[dict[str, Any]] = [
        {"id": 1, "cls": "TextView", "text": "消息", "bounds": [440, 42, 560, 95], "flags": []},
        {"id": 2, "cls": "TextView", "text": "消息", "bounds": [640, 930, 760, 985], "flags": ["clickable", "selected"]},
    ]
    nid = 10
    for idx, (conv, preview, tlabel, unread) in enumerate(rows):
        y1 = 160 + idx * 125
        y2 = y1 + 92
        if unread > 0:
            nodes.append(
                {
                    "id": nid,
                    "cls": "TextView",
                    "text": str(unread),
                    "desc": f"{unread}条未读",
                    "bounds": [890, y1 + 45, 945, y1 + 85],
                    "flags": [],
                }
            )
            nid += 1
        nodes.append(
            {
                "id": nid,
                "cls": "TextView",
                "text": conv,
                "bounds": [190, y1 + 6, 680, y1 + 44],
                "flags": ["clickable"],
            }
        )
        nid += 1
        nodes.append(
            {
                "id": nid,
                "cls": "TextView",
                "text": tlabel,
                "bounds": [810, y1 + 6, 955, y1 + 40],
                "flags": [],
            }
        )
        nid += 1
        nodes.append(
            {
                "id": nid,
                "cls": "TextView",
                "text": preview,
                "bounds": [190, y1 + 48, 840, y2],
                "flags": [],
            }
        )
        nid += 1

    return {
        "ts_ms": 1797254405000,
        "pkg": "com.ss.android.ugc.aweme",
        "activity": "com.ss.android.ugc.aweme.main.MainActivity",
        "screen_w": 1080,
        "screen_h": 2400,
        "tree_hash": f"dy_{len(rows)}_{nid}",
        "node_count": len(nodes),
        "nodes": nodes,
        "screenshot_b64": None,
        "screenshot_source": "none",
        "screenshot_blocked": False,
    }


@pytest.fixture
async def live_server(tmp_path: Path):
    db_path = tmp_path / "test_agent.db"
    outbox_dir = tmp_path / "outbox"
    old_outbox = settings.outbox_dir
    old_dry_run = settings.email_dry_run
    old_poll = settings.scheduler_poll_sec
    settings.outbox_dir = str(outbox_dir)
    settings.email_dry_run = True
    settings.scheduler_poll_sec = 0.15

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
            "outbox_dir": outbox_dir,
        }
    finally:
        server.should_exit = True
        await srv_task
        settings.outbox_dir = old_outbox
        settings.email_dry_run = old_dry_run
        settings.scheduler_poll_sec = old_poll


async def _start_mock_device(
    ws_base: str,
    device_id: str,
    token: str,
    capabilities: list[str],
    installed_packages: list[str],
    handler_fn,
    pool_name: str = "standard",
):
    url = f"{ws_base}?device_id={device_id}"
    ws = await websockets.connect(url, additional_headers={"Authorization": f"Bearer {token}"})
    await ws.send(
        json.dumps(
            {
                "jsonrpc": "2.0",
                "id": "reg_1",
                "method": "device.register",
                "params": {
                    "device_id": device_id,
                    "pool_name": pool_name,
                    "model": "Pixel 9 Mock",
                    "android_api": 35,
                    "screen_w": 1080,
                    "screen_h": 2400,
                    "capabilities": capabilities,
                    "installed_packages": installed_packages,
                    "esp32_ready": "esp32_touch" in capabilities,
                    "esp32_touch_ready": "esp32_touch" in capabilities,
                    "esp32_battery": 88,
                    "phone_battery": 92,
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
                res = await handler_fn(method, params, ws)
                if req_id is not None:
                    await ws.send(json.dumps({"jsonrpc": "2.0", "id": req_id, "result": res}))
        except websockets.ConnectionClosed:
            pass

    task = asyncio.create_task(loop())
    return ws, task


async def test_wechat_douyin_patrol_dedup_fallback_and_email(live_server):
    base = live_server["base_url"]
    ws_url = live_server["ws_url"]
    app = live_server["app"]
    admin_hdr = {"X-Admin-Key": settings.admin_api_key}

    async with httpx.AsyncClient(base_url=base, timeout=15.0) as client:
        # 1. Create Tenant with memory webhook & email recipient
        t_resp = await client.post(
            "/api/v1/tenants",
            headers=admin_hdr,
            json={
                "code": "acme_personal",
                "name": "测试租户",
                "default_callback_url": "memory://tenant-hook",
                "default_email_to": "owner@example.com",
                "max_concurrency": 2,
            },
        )
        assert t_resp.status_code == 200
        tenant = t_resp.json()
        t_hdr = {"X-API-Key": tenant["api_key"]}

        # 2. Configure WeChat & Douyin AppGroups
        for grp in [
            {
                "code": "wechat_msg_check",
                "name": "微信新消息巡检",
                "target_packages": ["com.tencent.mm"],
                "required_capabilities": ["intent", "a11y"],
                "policy_json": {"auto_fallback_to_esp32": True},
                "handler_type": "wechat_msg_check",
                "handler_config_json": {"only_unread": True},
            },
            {
                "code": "douyin_msg_check",
                "name": "抖音新消息巡检",
                "target_packages": ["com.ss.android.ugc.aweme"],
                "required_capabilities": ["intent", "a11y"],
                "policy_json": {"auto_fallback_to_esp32": True},
                "handler_type": "douyin_msg_check",
                "handler_config_json": {"only_unread": True},
            },
        ]:
            r = await client.post("/api/v1/app-groups", headers=t_hdr, json=grp)
            assert r.status_code == 200

        # 3. Provision Android phone & connect via Reverse WS
        prov = (
            await client.post(
                "/api/v1/devices/provision",
                headers=admin_hdr,
                json={"device_id": "phone-std-01", "pool_name": "standard"},
            )
        ).json()

        state = {
            "wechat_rows": [
                ("产品群", "今晚8点上线评审记得参加", "21:05", 3),
                ("张三", "合同已经发你邮箱了", "21:10", 1),
                ("订阅号消息", "普通已读推送", "19:00", 0),
            ],
            "douyin_rows": [
                ("合作达人小李", "明天拍摄脚本发你确认一下", "20:58", 2),
            ],
            "reset_count": 0,
        }

        async def mock_phone_handler(method: str, params: dict[str, Any], _ws):
            if method == "env.reset":
                state["reset_count"] += 1
                return {"ok": True}
            if method == "action.batch":
                steps = params.get("steps") or []
                opened_pkg = ""
                for st in steps:
                    act = st.get("action") or {}
                    if act.get("type") == "open_app":
                        opened_pkg = act.get("package", "")
                if opened_pkg == "com.tencent.mm":
                    return {
                        "ok": True,
                        "executor_actual": "a11y",
                        "latency_ms": 620,
                        "observation": _wechat_tree(state["wechat_rows"]),
                    }
                if opened_pkg == "com.ss.android.ugc.aweme":
                    # Simulate L2 A11y click blocked on Douyin full-screen feed -> auto-fallback to ESP32!
                    return {
                        "ok": True,
                        "executor_actual": "esp32",
                        "fallback_reason": "a11y_no_ui_change",
                        "latency_ms": 980,
                        "observation": _douyin_tree(state["douyin_rows"]),
                    }
            if method == "action.exec":
                act = params.get("action") or {}
                if act.get("type") == "tap_coord":
                    return {
                        "ok": True,
                        "executor_actual": "a11y",
                        "latency_ms": 180,
                        "observation": _wechat_tree(state["wechat_rows"]),
                    }
            return {"ok": True, "executor_actual": "a11y"}

        ws, ws_task = await _start_mock_device(
            ws_url,
            "phone-std-01",
            prov["device_token"],
            capabilities=["intent", "a11y", "esp32_hid", "esp32_touch"],
            installed_packages=["com.tencent.mm", "com.ss.android.ugc.aweme"],
            handler_fn=mock_phone_handler,
        )

        try:
            # 4. Create periodic patrol job (WeChat + Douyin -> Email)
            sched = (
                await client.post(
                    "/api/v1/schedules",
                    headers=t_hdr,
                    json={
                        "name": "每10分钟微信抖音巡检",
                        "app_group_codes": ["wechat_msg_check", "douyin_msg_check"],
                        "interval_seconds": 600,
                        "email_to": "owner@example.com",
                    },
                )
            ).json()

            # === Round 1: First patrol finds 3 new messages (2 WeChat + 1 Douyin) and sends 1 consolidated email ===
            batch1 = (await client.post(f"/api/v1/schedules/{sched['id']}/trigger", headers=t_hdr)).json()
            digest1 = await _wait_digest_done(client, t_hdr, batch1["id"])
            assert digest1["status"] == "emailed"
            assert digest1["new_message_count"] == 3
            assert digest1["email_delivery_status"] == "dry_run_saved"
            html_content = Path(digest1["outbox_path"]).read_text(encoding="utf-8")
            assert "产品群" in html_content
            assert "合同已经发你邮箱了" in html_content
            assert "合作达人小李" in html_content
            assert "普通已读推送" not in html_content  # Read chat excluded!

            # Verify TaskStep recorded L2 -> L3 ESP32 fallback audit on Douyin task
            tasks_list = (await client.get("/api/v1/tasks", headers=t_hdr)).json()
            assert len(tasks_list) == 2
            fallback_recorded = False
            for t in tasks_list:
                detail = (await client.get(f"/api/v1/tasks/{t['id']}", headers=t_hdr)).json()
                assert detail["status"] == "succeeded"
                if any(s["executor_actual"] == "esp32" and s["fallback_reason"] == "a11y_no_ui_change" for s in detail["steps"]):
                    fallback_recorded = True
            assert fallback_recorded is True
            assert state["reset_count"] == 2
            assert len(app.state.webhooks.delivered_log) == 2

            # === Round 2: Same messages on screen -> deduplicated -> NO duplicate email ===
            batch2 = (await client.post(f"/api/v1/schedules/{sched['id']}/trigger", headers=t_hdr)).json()
            digest2 = await _wait_digest_done(client, t_hdr, batch2["id"])
            assert digest2["status"] == "no_new_messages"
            assert digest2["new_message_count"] == 0
            assert digest2["email_delivery_status"] == "skipped_no_new"

            # === Round 3: 1 brand-new WeChat message arrives -> email contains ONLY the 1 new message ===
            state["wechat_rows"].insert(0, ("老板", "明天上午10点碰一下进度", "21:20", 1))
            batch3 = (await client.post(f"/api/v1/schedules/{sched['id']}/trigger", headers=t_hdr)).json()
            digest3 = await _wait_digest_done(client, t_hdr, batch3["id"])
            assert digest3["status"] == "emailed"
            assert digest3["new_message_count"] == 1
            assert len(digest3["messages"]) == 1
            assert digest3["messages"][0]["conversation"] == "老板"
        finally:
            await ws.close()
            await ws_task


async def test_multi_tenant_isolation_and_clean_os_pool_routing(live_server):
    base = live_server["base_url"]
    ws_url = live_server["ws_url"]
    admin_hdr = {"X-Admin-Key": settings.admin_api_key}

    async with httpx.AsyncClient(base_url=base, timeout=15.0) as client:
        ten_a = (await client.post("/api/v1/tenants", headers=admin_hdr, json={"code": "ten_a", "name": "Tenant A"})).json()
        ten_b = (await client.post("/api/v1/tenants", headers=admin_hdr, json={"code": "ten_b", "name": "Tenant B"})).json()
        hdr_a = {"X-API-Key": ten_a["api_key"]}
        hdr_b = {"X-API-Key": ten_b["api_key"]}

        # Provision a shared standard device (with A11y) AND a dedicated Clean-OS ESP32-only device for Tenant B
        dev_std = (
            await client.post(
                "/api/v1/devices/provision",
                headers=admin_hdr,
                json={"device_id": "shared-std", "pool_name": "standard"},
            )
        ).json()
        dev_clean = (
            await client.post(
                "/api/v1/devices/provision",
                headers=admin_hdr,
                json={"device_id": "tenb-clean-hw", "tenant_id": ten_b["id"], "pool_name": "clean_hw"},
            )
        ).json()

        # Tenant A must NOT see Tenant B's dedicated device
        devs_a = (await client.get("/api/v1/devices", headers=hdr_a)).json()
        assert [d["device_id"] for d in devs_a] == ["shared-std"]

        # Register strict clean-OS group under Tenant B
        await client.post(
            "/api/v1/app-groups",
            headers=hdr_b,
            json={
                "code": "bank_clean_ops",
                "name": "纯净硬件风控组",
                "required_capabilities": ["clean_os", "esp32_touch"],
                "policy_json": {"executor_priority": ["esp32"], "observe_mode": "vision_only"},
                "handler_type": "rule_fsm",
                "handler_config_json": {
                    "initial_batch": [{"action": {"type": "esp_tap", "x": 500, "y": 500}}]
                },
            },
        )

        async def simple_handler(method: str, params: dict[str, Any], _ws):
            if method == "env.reset":
                return {"ok": True}
            return {
                "ok": True,
                "executor_actual": "esp32",
                "observation": {"pkg": "com.bank.app", "node_count": 0, "nodes": []},
            }

        ws1, t1 = await _start_mock_device(
            ws_url, "shared-std", dev_std["device_token"],
            capabilities=["intent", "a11y", "esp32_touch"],
            installed_packages=[],
            handler_fn=simple_handler,
        )
        ws2, t2 = await _start_mock_device(
            ws_url, "tenb-clean-hw", dev_clean["device_token"],
            capabilities=["intent", "clean_os", "esp32_touch", "media_projection"],
            installed_packages=[],
            handler_fn=simple_handler,
            pool_name="clean_hw",
        )

        try:
            created = (
                await client.post("/api/v1/tasks", headers=hdr_b, json={"app_group_code": "bank_clean_ops"})
            ).json()
            # Tenant A cannot access Tenant B's task
            forbidden = await client.get(f"/api/v1/tasks/{created['id']}", headers=hdr_a)
            assert forbidden.status_code == 404

            # Wait for completion and verify it routed ONLY to the Clean-OS hardware device
            final_task = await _wait_task_done(client, hdr_b, created["id"])
            assert final_task["status"] == "succeeded"
            assert final_task["assigned_device_id"] == "tenb-clean-hw"
        finally:
            await ws1.close()
            await ws2.close()
            await t1
            await t2


async def test_flag_secure_human_intervention_and_emergency_stop(live_server):
    base = live_server["base_url"]
    ws_url = live_server["ws_url"]
    admin_hdr = {"X-Admin-Key": settings.admin_api_key}

    async with httpx.AsyncClient(base_url=base, timeout=15.0) as client:
        ten = (await client.post("/api/v1/tenants", headers=admin_hdr, json={"code": "sec_ten", "name": "Sec"})).json()
        hdr = {"X-API-Key": ten["api_key"]}
        await client.post(
            "/api/v1/app-groups",
            headers=hdr,
            json={
                "code": "wechat_msg_check",
                "name": "微信巡检",
                "target_packages": ["com.tencent.mm"],
                "required_capabilities": ["intent", "a11y"],
                "handler_type": "wechat_msg_check",
                "handler_config_json": {"only_unread": True, "open_unread_chats": True, "max_open_chats": 3},
            },
        )
        dev = (
            await client.post("/api/v1/devices/provision", headers=admin_hdr, json={"device_id": "phone-sec"})
        ).json()

        mode = {"flag_secure": True}

        async def sec_handler(method: str, params: dict[str, Any], ws):
            if method == "env.reset":
                return {"ok": True}
            if mode["flag_secure"]:
                return {
                    "ok": True,
                    "executor_actual": "a11y",
                    "observation": {
                        "pkg": "com.tencent.mm",
                        "node_count": 0,
                        "nodes": [],
                        "screenshot_blocked": True,
                    },
                }
            # On second task, simulate user pressing Floating Ball emergency stop mid-task!
            await ws.send(
                json.dumps(
                    {
                        "jsonrpc": "2.0",
                        "method": "event.push",
                        "params": {"type": "HUMAN_STOP_TRIGGERED", "payload": {"reason": "悬浮球急停"}},
                    }
                )
            )
            await asyncio.sleep(2.0)
            return {"ok": False}

        ws, wt = await _start_mock_device(
            ws_url, "phone-sec", dev["device_token"],
            capabilities=["intent", "a11y", "esp32_touch"],
            installed_packages=["com.tencent.mm"],
            handler_fn=sec_handler,
        )

        try:
            # 1. FLAG_SECURE -> transitions cleanly to human_intervention
            t1 = (await client.post("/api/v1/tasks", headers=hdr, json={"app_group_code": "wechat_msg_check"})).json()
            res1 = await _wait_task_done(client, hdr, t1["id"], terminal={"human_intervention", "succeeded", "failed"})
            assert res1["status"] == "human_intervention"

            # 2. Resume after user resolves, then test physical emergency stop event
            mode["flag_secure"] = False
            await client.post(f"/api/v1/tasks/{t1['id']}/resume", headers=hdr)
            res2 = await _wait_task_done(client, hdr, t1["id"], terminal={"cancelled", "succeeded", "failed"})
            assert res2["status"] == "cancelled"
        finally:
            await ws.close()
            await wt


async def test_bootstrap_and_cron_scheduler_tick(tmp_path: Path):
    """Verifies first-boot demo bootstrap and automatic CronScheduler due-job triggering."""
    db_path = tmp_path / "boot_test.db"
    app = create_app(
        database_url=f"sqlite+aiosqlite:///{db_path}",
        redis_url="",
        bootstrap_demo=True,
        start_background_loops=False,
    )
    async with app.router.lifespan_context(app):
        # Verify demo tenant, 3 AppGroups, demo device, and scheduled patrol job were created
        async with app.state.db.session_factory() as session:
            from sqlalchemy import select
            from app.db.models import AppGroup, Device, DigestBatch, ScheduledJob, Task, utcnow

            groups = list((await session.execute(select(AppGroup))).scalars().all())
            assert {g.code for g in groups} == {
                "wechat_msg_check",
                "wechat_video_archive",
                "douyin_msg_check",
                "strict_hw_only",
                "general_agent",
            }

            dev = await session.get(Device, "touchlink-demo-01")
            assert dev is not None
            esp_dev = await session.get(Device, "touchlink-esp-01")
            assert esp_dev is not None
            assert esp_dev.pool_name == "clean_hw"

            jobs = list((await session.execute(select(ScheduledJob))).scalars().all())
            assert len(jobs) == 1
            # Force job due now and run cron.tick_once()
            jobs[0].next_run_at = utcnow()
            await session.commit()

        batch_ids = await app.state.cron.tick_once()
        assert len(batch_ids) == 1

        async with app.state.db.session_factory() as session:
            batch = await session.get(DigestBatch, batch_ids[0])
            assert batch is not None
            assert batch.app_group_codes == ["wechat_msg_check", "douyin_msg_check"]
            tasks = list((await session.execute(select(Task).where(Task.digest_batch_id == batch.id))).scalars().all())
            assert len(tasks) == 2


async def test_wechat_multiapp_and_empty_a11y_1shot_vlm_fallback(live_server, monkeypatch):
    """
    Verifies two real-world Android 15 / ColorOS WeChat behaviors:
    1. MultiAppResolverActivity dual-app popup -> automatically taps Primary WeChat (微信).
    2. WeChat hides Accessibility tree (node_count == 0) -> triggers 1-shot observe.snapshot
       with include_screenshot=True -> VLM extracts unread messages -> digest email delivered.
    """
    from app.handlers.llm_client import ModelClient

    base = live_server["base_url"]
    ws_url = live_server["ws_url"]
    admin_hdr = {"X-Admin-Key": settings.admin_api_key}

    vlm_calls: list[dict[str, Any]] = []

    async def fake_complete_vision(
        self,
        system_prompt: str,
        user_prompt: str,
        screenshot_b64: str,
        model_override: str | None = None,
        expect_json: bool = True,
        temperature: float = 0.1,
    ) -> str:
        vlm_calls.append({"user_prompt": user_prompt, "b64_len": len(screenshot_b64)})
        return json.dumps(
            {
                "messages": [
                    {
                        "conversation": "架构讨论群",
                        "content": "TouchLink VLM 兜底测试通过！",
                        "unread_count": 2,
                        "msg_time_label": "00:15",
                        "tap_x": 460,
                        "tap_y": 240,
                    }
                ]
            },
            ensure_ascii=False,
        )

    async def fake_complete_vision_router(
        self,
        system_prompt: str,
        user_prompt: str,
        screenshot_b64: str,
        model_override: str | None = None,
        expect_json: bool = True,
        temperature: float = 0.1,
    ) -> str:
        if "聊天详情页" in system_prompt:
            vlm_calls.append({"stage": "detail", "b64_len": len(screenshot_b64)})
            return json.dumps(
                {
                    "chat_title": "架构讨论群",
                    "messages": [
                        {
                            "sender": "王工",
                            "content": "TouchLink VLM 兜底测试通过！明天上午10点同步生产发布计划。",
                            "msg_time_label": "00:15",
                        }
                    ],
                },
                ensure_ascii=False,
            )
        return await fake_complete_vision(
            self, system_prompt, user_prompt, screenshot_b64, model_override, expect_json, temperature
        )

    monkeypatch.setattr(ModelClient, "is_configured", property(lambda self: True))
    monkeypatch.setattr(ModelClient, "complete_vision", fake_complete_vision_router)

    async with httpx.AsyncClient(base_url=base, timeout=15.0) as client:
        ten = (
            await client.post(
                "/api/v1/tenants",
                headers=admin_hdr,
                json={"code": "vlm_ten", "name": "VLM Test", "default_email_to": "vlm@example.com"},
            )
        ).json()
        hdr = {"X-API-Key": ten["api_key"]}
        await client.post(
            "/api/v1/app-groups",
            headers=hdr,
            json={
                "code": "wechat_msg_check",
                "name": "微信巡检",
                "target_packages": ["com.tencent.mm"],
                "required_capabilities": ["intent", "a11y"],
                "handler_type": "wechat_msg_check",
                "handler_config_json": {"only_unread": True, "open_unread_chats": True, "max_open_chats": 3},
            },
        )
        dev = (
            await client.post("/api/v1/devices/provision", headers=admin_hdr, json={"device_id": "phone-vlm-01"})
        ).json()

        rpc_trace: list[str] = []

        async def coloros_wechat_mock(method: str, params: dict[str, Any], _ws):
            rpc_trace.append(method)
            if method == "env.reset":
                return {"ok": True}
            if method == "action.batch":
                steps = params.get("steps") or []
                act_types = [(s.get("action") or {}).get("type") for s in steps]
                # Step 1: open_app pops up ColorOS MultiAppResolverActivity
                if "open_app" in act_types:
                    return {
                        "ok": True,
                        "executor_actual": "intent",
                        "latency_ms": 320,
                        "observation": {
                            "pkg": "com.android.launcher",
                            "activity": "com.oplus.multiapp.chooser.MultiAppResolverActivity",
                            "node_count": 2,
                            "nodes": [
                                {"id": 1, "cls": "TextView", "text": "微信", "bounds": [210, 810, 410, 860], "flags": ["clickable"]},
                                {"id": 2, "cls": "TextView", "text": "微信分身", "bounds": [590, 810, 820, 860], "flags": ["clickable"]},
                            ],
                        },
                    }
                # Step 2: handler selected primary WeChat -> WeChat opens with hidden A11y tree (node_count=0)
                if "click_node" in act_types:
                    return {
                        "ok": True,
                        "executor_actual": "a11y",
                        "latency_ms": 480,
                        "observation": {
                            "pkg": "com.tencent.mm",
                            "activity": "com.tencent.mm.ui.LauncherUI",
                            "node_count": 0,
                            "nodes": [],
                            "screenshot_b64": None,
                            "screenshot_source": "none",
                            "screenshot_blocked": False,
                        },
                    }
                # Step 4: handler tapped into unread chat -> returns HD screenshot of chat detail
                return {
                    "ok": True,
                    "executor_actual": "a11y",
                    "latency_ms": 620,
                    "observation": {
                        "pkg": "com.tencent.mm",
                        "activity": "com.tencent.mm.ui.chatting.ChattingUI",
                        "node_count": 0,
                        "nodes": [],
                        "screenshot_b64": "ZmFrZV9jaGF0X2RldGFpbF9qcGVn",
                        "screenshot_source": "a11y",
                        "screenshot_blocked": False,
                    },
                }
            if method == "observe.snapshot":
                assert params.get("include_screenshot") is True
                return {
                    "ok": True,
                    "executor_actual": "a11y",
                    "latency_ms": 210,
                    "observation": {
                        "pkg": "com.tencent.mm",
                        "activity": "com.tencent.mm.ui.LauncherUI",
                        "node_count": 0,
                        "nodes": [],
                        "screenshot_b64": "ZmFrZV9qcGVnX2J5dGVz",
                        "screenshot_source": "a11y_screenshot",
                        "screenshot_blocked": False,
                    },
                }
            return {"ok": True, "executor_actual": "a11y"}

        ws, wt = await _start_mock_device(
            ws_url,
            "phone-vlm-01",
            dev["device_token"],
            capabilities=["intent", "a11y", "esp32_touch"],
            installed_packages=["com.tencent.mm"],
            handler_fn=coloros_wechat_mock,
        )

        try:
            sched = (
                await client.post(
                    "/api/v1/schedules",
                    headers=hdr,
                    json={
                        "name": "微信 VLM 兜底巡检",
                        "app_group_codes": ["wechat_msg_check"],
                        "interval_seconds": 600,
                        "email_to": "vlm@example.com",
                    },
                )
            ).json()
            batch = (await client.post(f"/api/v1/schedules/{sched['id']}/trigger", headers=hdr)).json()
            digest = await _wait_digest_done(client, hdr, batch["id"])
            assert digest["status"] == "emailed"
            assert digest["new_message_count"] == 1
            assert digest["messages"][0]["conversation"] == "架构讨论群"
            assert "明天上午10点同步生产发布计划" in digest["messages"][0]["content"]
            assert len(vlm_calls) == 2  # 1 chat list + 1 chat detail
            assert "observe.snapshot" in rpc_trace

            # Verify execution channel audit & sender are rendered in HTML email
            html_out = Path(digest["outbox_path"]).read_text(encoding="utf-8")
            assert "王工" in html_out
            assert "本次操作方式与内容获取通道" in html_out
            assert "L1 Intent 系统直达" in html_out
            assert "按需高清截屏 + DeepSeek-Flash 视觉解析" in html_out

            tasks = (await client.get("/api/v1/tasks", headers=hdr)).json()
            assert len(tasks) == 1
            detail = (await client.get(f"/api/v1/tasks/{tasks[0]['id']}", headers=hdr)).json()
            assert detail["output_result"]["extraction_mode"] == "vision_extracted"
            assert detail["output_result"]["opened_chats_count"] == 1
        finally:
            await ws.close()
            await wt


async def _wait_digest_done(client: httpx.AsyncClient, headers: dict[str, str], batch_id: str) -> dict[str, Any]:
    for _ in range(60):
        r = await client.get(f"/api/v1/digests/{batch_id}", headers=headers)
        data = r.json()
        if data["status"] != "running":
            return data
        await asyncio.sleep(0.1)
    raise AssertionError(f"Digest {batch_id} did not finish in time")


async def _wait_task_done(
    client: httpx.AsyncClient,
    headers: dict[str, str],
    task_id: str,
    terminal: set[str] | None = None,
) -> dict[str, Any]:
    term = terminal or {"succeeded", "failed", "cancelled", "human_intervention"}
    for _ in range(60):
        r = await client.get(f"/api/v1/tasks/{task_id}", headers=headers)
        data = r.json()
        if data["status"] in term:
            return data
        await asyncio.sleep(0.1)
    raise AssertionError(f"Task {task_id} did not reach {term} in time")
