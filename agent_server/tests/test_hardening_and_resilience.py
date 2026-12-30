from __future__ import annotations

import asyncio
import json
import socket
import threading
import time
from pathlib import Path
from typing import Any

import httpx
import pytest
import uvicorn
import websockets

from app.callbacks.webhook import WebhookDispatcher
from app.config import Settings, settings
from app.core.security import validate_webhook_url
from app.db.models import AppGroup, Device, Task, Tenant
from app.db.session import DatabaseManager
from app.gateway.ws_hub import DeviceSession, DeviceWsHub
from app.handlers.agentic_brain import AgenticMobileHandler
from app.handlers.base import AppGroupConfig, TaskRuntimeContext
from app.handlers.llm_client import ModelClient
from app.handlers.registry import HandlerRegistry
from app.main import create_app
from app.scheduler.backend import InMemoryLeaseBackend
from app.scheduler.dispatcher import TaskDispatcher
from app.services.digest_email import DigestEmailService


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


@pytest.fixture
def live_server_hardening(tmp_path: Path, monkeypatch):
    port = _free_port()
    db_file = tmp_path / "hardening.db"
    monkeypatch.setattr(settings, "disconnect_grace_sec", 4.0)
    monkeypatch.setattr(settings, "ws_handshake_timeout_sec", 1.2)
    app = create_app(
        database_url=f"sqlite+aiosqlite:///{db_file}",
        redis_url="",
        bootstrap_demo=False,
        start_background_loops=True,
    )
    config = uvicorn.Config(app, host="127.0.0.1", port=port, log_level="warning")
    server = uvicorn.Server(config)
    thread = threading.Thread(target=server.run, daemon=True)
    thread.start()

    deadline = time.time() + 10.0
    while time.time() < deadline:
        try:
            r = httpx.get(f"http://127.0.0.1:{port}/healthz", timeout=1.0)
            if r.status_code == 200:
                break
        except Exception:
            time.sleep(0.1)
    else:
        raise RuntimeError("Hardening test server failed to start")

    yield {
        "app": app,
        "base_url": f"http://127.0.0.1:{port}",
        "ws_url": f"ws://127.0.0.1:{port}/ws/v1/device",
    }

    server.should_exit = True
    thread.join(timeout=5.0)


@pytest.mark.asyncio
async def test_concurrent_dispatch_never_duplicates_task():
    db = DatabaseManager("sqlite+aiosqlite:///:memory:")
    await db.init_db()
    hub = DeviceWsHub()
    dispatcher = TaskDispatcher(
        db=db,
        ws_hub=hub,
        lease_backend=InMemoryLeaseBackend(),
        handlers=HandlerRegistry(),
        webhooks=WebhookDispatcher(),
        digest_service=DigestEmailService(),
    )

    launches: list[tuple[str, str]] = []

    async def fake_run(task_id: str, device_id: str) -> None:
        launches.append((task_id, device_id))
        await asyncio.sleep(0.2)

    dispatcher._run_task = fake_run  # type: ignore[method-assign]

    async with db.session_factory() as s:
        t = Tenant(code="c_ten", name="Conc", api_key_hash="h_conc", webhook_secret="w", max_concurrency=10)
        s.add(t)
        await s.flush()
        g = AppGroup(tenant_id=t.id, code="g1", name="G1", required_capabilities=[])
        s.add(g)
        await s.flush()
        for i in range(4):
            s.add(Device(id=f"dev-{i}", token_hash=f"tok-{i}", status="idle"))
            hub._sessions[f"dev-{i}"] = DeviceSession(device_id=f"dev-{i}", websocket=None, registered=True)  # type: ignore[arg-type]
        s.add(Task(tenant_id=t.id, app_group_id=g.id, status="queued"))
        await s.commit()

    await asyncio.gather(*(dispatcher.dispatch_once() for _ in range(8)))
    await asyncio.sleep(0.05)
    assert len(launches) == 1
    await db.close()


@pytest.mark.asyncio
async def test_startup_orphan_reaper_recovers_running_tasks_and_busy_devices():
    db = DatabaseManager("sqlite+aiosqlite:///:memory:")
    await db.init_db()
    dispatcher = TaskDispatcher(
        db=db,
        ws_hub=DeviceWsHub(),
        lease_backend=InMemoryLeaseBackend(),
        handlers=HandlerRegistry(),
        webhooks=WebhookDispatcher(),
        digest_service=DigestEmailService(),
    )

    async with db.session_factory() as s:
        t = Tenant(code="r_ten", name="Reap", api_key_hash="h_reap", webhook_secret="w")
        s.add(t)
        await s.flush()
        g = AppGroup(tenant_id=t.id, code="g_reap", name="GR", required_capabilities=[])
        s.add(g)
        await s.flush()
        d = Device(id="dev-stuck", token_hash="tok", status="busy")
        s.add(d)
        task = Task(tenant_id=t.id, app_group_id=g.id, status="running", assigned_device_id="dev-stuck")
        s.add(task)
        await s.commit()
        task_id = task.id

    recovered = await dispatcher.reconcile_orphaned_tasks()
    assert recovered == 1

    async with db.session_factory() as s:
        reloaded_task = await s.get(Task, task_id)
        reloaded_dev = await s.get(Device, "dev-stuck")
        assert reloaded_task is not None and reloaded_task.status == "failed"
        assert reloaded_task.error_code == "SERVER_RESTARTED"
        assert reloaded_dev is not None and reloaded_dev.status == "offline"
    await db.close()


@pytest.mark.asyncio
async def test_webhook_ssrf_guard_v2_signature_and_bounded_log():
    # Blocked private/metadata targets when allow_private=False
    for bad_url in [
        "http://127.0.0.1:8000/hook",
        "http://169.254.169.254/latest/meta-data/",
        "http://10.0.0.5/internal",
        "http://localhost/admin",
        "file:///etc/passwd",
    ]:
        with pytest.raises(ValueError):
            validate_webhook_url(bad_url, allow_private=False)

    # Allowed memory:// test scheme + bounded deque + V2 replay-resistant headers
    wh = WebhookDispatcher(allow_private=False)
    for i in range(250):
        ok = await wh.send("memory://tenant-cb", "sec_123", "task.succeeded", {"n": i})
        assert ok is True
    assert len(wh.delivered_log) == 200
    last = wh.delivered_log[-1]
    assert "X-Agent-Signature-V2" in last["headers"]
    assert "X-Agent-Timestamp" in last["headers"]
    assert "X-Agent-Event-Id" in last["headers"]

    # Blocked SSRF URL returns False without hitting network
    assert await wh.send("http://169.254.169.254/latest/meta-data/", "sec", "task.failed", {}) is False
    await wh.close()


def test_prod_config_guard_rejects_weak_defaults():
    bad_key = Settings(app_env="prod", admin_api_key="dev-admin-key", bootstrap_demo_data=False)
    with pytest.raises(RuntimeError):
        bad_key.validate_runtime_config()

    bad_demo = Settings(app_env="prod", admin_api_key="super-strong-prod-key-123456", bootstrap_demo_data=True)
    with pytest.raises(RuntimeError):
        bad_demo.validate_runtime_config()

    good = Settings(app_env="prod", admin_api_key="super-strong-prod-key-123456", bootstrap_demo_data=False)
    good.validate_runtime_config()


@pytest.mark.asyncio
async def test_ws_resilience_malformed_frame_handshake_timeout_paused_and_mcp_lease(live_server_hardening):
    base = live_server_hardening["base_url"]
    ws_url = live_server_hardening["ws_url"]
    app = live_server_hardening["app"]
    admin_hdr = {"X-Admin-Key": settings.admin_api_key}

    async with httpx.AsyncClient(base_url=base, timeout=15.0) as client:
        ten_a = (await client.post("/api/v1/tenants", headers=admin_hdr, json={"code": "hard_a", "name": "A"})).json()
        ten_b = (await client.post("/api/v1/tenants", headers=admin_hdr, json={"code": "hard_b", "name": "B"})).json()
        hdr_a = {"X-API-Key": ten_a["api_key"]}
        hdr_b = {"X-API-Key": ten_b["api_key"]}

        dev = (
            await client.post("/api/v1/devices/provision", headers=admin_hdr, json={"device_id": "phone-res"})
        ).json()

        # 1. Handshake timeout: connecting without sending device.register gets closed with 4408
        async with websockets.connect(
            f"{ws_url}?device_id=phone-res",
            additional_headers={"Authorization": f"Bearer {dev['device_token']}"},
        ) as silent_ws:
            with pytest.raises(websockets.exceptions.ConnectionClosed) as exc_info:
                await asyncio.wait_for(silent_ws.recv(), timeout=3.0)
            assert (exc_info.value.rcvd.code if exc_info.value.rcvd else None) == 4408

        # 2. Malformed frame isolation: bad JSON and unknown method do NOT drop WS connection!
        async with websockets.connect(
            f"{ws_url}?device_id=phone-res",
            additional_headers={"Authorization": f"Bearer {dev['device_token']}"},
        ) as ws:
            await ws.send(
                json.dumps(
                    {
                        "jsonrpc": "2.0",
                        "id": "reg1",
                        "method": "device.register",
                        "params": {
                            "device_id": "phone-res",
                            "capabilities": ["intent", "a11y"],
                            "protocol_version": "1.1",
                        },
                    }
                )
            )
            reg_ack = json.loads(await ws.recv())
            assert reg_ack["result"]["ok"] is True
            assert reg_ack["result"]["server_protocol_version"] == "1.1"

            # Send invalid JSON -> connection stays alive
            await ws.send("{not valid json")
            # Send unknown method with id -> gets -32601 error, connection stays alive
            await ws.send(json.dumps({"jsonrpc": "2.0", "id": "u1", "method": "no.such.method", "params": {}}))
            err_reply = json.loads(await ws.recv())
            assert err_reply["id"] == "u1"
            assert err_reply["error"]["code"] == -32601

            # Follow-up device.ping still succeeds on the SAME socket!
            await ws.send(json.dumps({"jsonrpc": "2.0", "id": "p1", "method": "device.ping", "params": {}}))
            ping_reply = json.loads(await ws.recv())
            assert ping_reply["result"]["ok"] is True

            # 3. MCP Lease isolation: when Tenant A holds a lease on phone-res, Tenant B's MCP observe is rejected!
            acquired = await app.state.lease.acquire("phone-res", "tsk_tenant_a_active", 30)
            assert acquired is True
            try:
                mcp_resp = await client.post(
                    "/mcp",
                    headers=hdr_b,
                    json={
                        "jsonrpc": "2.0",
                        "id": 1,
                        "method": "tools/call",
                        "params": {"name": "mobile_observe", "arguments": {"device_id": "phone-res"}},
                    },
                )
                body = mcp_resp.json()
                assert body["result"]["isError"] is True
                assert "busy" in body["result"]["content"][0]["text"].lower()
            finally:
                await app.state.lease.release("phone-res", "tsk_tenant_a_active")

            # 4. Paused device is respected by MCP & scheduler
            await client.post("/api/v1/devices/phone-res/pause", headers=hdr_a)
            mcp_paused = await client.post(
                "/mcp",
                headers=hdr_a,
                json={
                    "jsonrpc": "2.0",
                    "id": 2,
                    "method": "tools/call",
                    "params": {"name": "mobile_observe", "arguments": {"device_id": "phone-res"}},
                },
            )
            assert mcp_paused.json()["result"]["isError"] is True
            assert "paused" in mcp_paused.json()["result"]["content"][0]["text"].lower()
            await client.post("/api/v1/devices/phone-res/resume", headers=hdr_a)

        # 5. Readiness & metrics endpoints
        r_ready = await client.get("/readyz")
        assert r_ready.status_code == 200 and r_ready.json()["ready"] is True
        r_metrics = await client.get("/metrics")
        assert r_metrics.status_code == 200
        m = r_metrics.json()
        assert m["ws"]["frames_rejected"] >= 2


@pytest.mark.asyncio
@pytest.mark.parametrize("lose_observation", [False, True])
async def test_disconnect_grace_reconnect_and_cancel_webhook(live_server_hardening, lose_observation):
    base = live_server_hardening["base_url"]
    ws_url = live_server_hardening["ws_url"]
    app = live_server_hardening["app"]
    admin_hdr = {"X-Admin-Key": settings.admin_api_key}

    async with httpx.AsyncClient(base_url=base, timeout=15.0) as client:
        ten = (
            await client.post(
                "/api/v1/tenants",
                headers=admin_hdr,
                json={"code": "grace_ten", "name": "Grace", "default_callback_url": "memory://grace-cb"},
            )
        ).json()
        hdr = {"X-API-Key": ten["api_key"]}
        await client.post(
            "/api/v1/app-groups",
            headers=hdr,
            json={
                "code": "grace_rule",
                "name": "Grace Rule",
                "required_capabilities": ["intent", "a11y"],
                "handler_type": "rule_fsm",
                "handler_config_json": {
                    "initial_batch": [{"action": {"type": "open_app", "package": "com.demo"}}],
                },
            },
        )
        dev = (
            await client.post("/api/v1/devices/provision", headers=admin_hdr, json={"device_id": "phone-grace"})
        ).json()

        # First connection drops right when action.batch arrives; second connection reconnects within grace and finishes!
        seen_step_ids: list[int] = []
        observations = []

        async def run_flaky_device():
            # Connection 1: drop mid-RPC
            async with websockets.connect(
                f"{ws_url}?device_id=phone-grace",
                additional_headers={"Authorization": f"Bearer {dev['device_token']}"},
            ) as ws1:
                await ws1.send(
                    json.dumps(
                        {
                            "jsonrpc": "2.0",
                            "id": "r1",
                            "method": "device.register",
                            "params": {"device_id": "phone-grace", "capabilities": ["intent", "a11y"]},
                        }
                    )
                )
                await ws1.recv()
                msg = json.loads(await ws1.recv())
                seen_step_ids.append(int(msg["params"]["step_id"]))
                # Simulate sudden network drop without replying!
                await ws1.close()

            await asyncio.sleep(0.35)

            # Connection 2: re-observe without replaying the interrupted batch.
            async with websockets.connect(
                f"{ws_url}?device_id=phone-grace",
                additional_headers={"Authorization": f"Bearer {dev['device_token']}"},
            ) as ws2:
                await ws2.send(
                    json.dumps(
                        {
                            "jsonrpc": "2.0",
                            "id": "r2",
                            "method": "device.register",
                            "params": {"device_id": "phone-grace", "capabilities": ["intent", "a11y"]},
                        }
                    )
                )
                await ws2.recv()
                while True:
                    try:
                        raw = await asyncio.wait_for(ws2.recv(), timeout=4.0)
                    except asyncio.TimeoutError:
                        break
                    req = json.loads(raw)
                    method = req.get("method")
                    if method == "observe.snapshot":
                        observations.append(method)
                        if lose_observation:
                            await ws2.send(json.dumps({"jsonrpc": "2.0", "id": req["id"],
                                                       "error": {"code": -32008, "message": "timeout"}}))
                            continue
                        await ws2.send(json.dumps({"jsonrpc": "2.0", "id": req["id"], "result": {
                            "ok": True, "observation": {"pkg": "com.demo", "nodes": []}}}))
                    elif method == "action.batch":
                        seen_step_ids.append(int(req["params"]["step_id"]))
                        await ws2.send(
                            json.dumps(
                                {
                                    "jsonrpc": "2.0",
                                    "id": req["id"],
                                    "result": {
                                        "ok": True,
                                        "executor_actual": "intent",
                                        "observation": {"pkg": "com.demo", "node_count": 1, "nodes": []},
                                    },
                                }
                            )
                        )
                    elif method == "env.reset":
                        pytest.fail("Do not reset an uncertain device")

        dev_task = asyncio.create_task(run_flaky_device())
        await asyncio.sleep(0.3)

        created = (await client.post("/api/v1/tasks", headers=hdr, json={"app_group_code": "grace_rule"})).json()
        # Wait for task to pause after the reconnect!
        final_status = ""
        for _ in range(60):
            detail = (await client.get(f"/api/v1/tasks/{created['id']}", headers=hdr)).json()
            if detail["status"] in ("human_intervention", "succeeded", "failed", "cancelled"):
                final_status = detail["status"]
                break
            await asyncio.sleep(0.1)
        await dev_task

        assert final_status == "human_intervention"
        assert len(seen_step_ids) == 1
        assert observations == ["observe.snapshot"]

        # Test cancel emits task.cancelled webhook
        app.state.webhooks.delivered_log.clear()
        t_cancel = (await client.post("/api/v1/tasks", headers=hdr, json={"app_group_code": "grace_rule"})).json()
        await client.post(f"/api/v1/tasks/{t_cancel['id']}/cancel", headers=hdr)
        events = [e["event"] for e in app.state.webhooks.delivered_log]
        assert "task.cancelled" in events


@pytest.mark.asyncio
async def test_brain_resume_preserves_memory_and_json_repair():
    class FakeRepairLlm(ModelClient):
        def __init__(self) -> None:
            super().__init__(api_key="fake-key")
            self.calls = 0

        async def complete_text(self, system_prompt: str, user_prompt: str, **kwargs) -> str:
            self.calls += 1
            if self.calls == 1:
                return "Oops I forgot braces: decision=complete"
            return json.dumps(
                {
                    "reflection": "已修复输出格式",
                    "plan": ["1. 完成 [done]"],
                    "memory_patch": {"repaired": True},
                    "thought": "完成任务",
                    "decision": "complete",
                    "extracted_data": {"ok": True},
                }
            )

    llm = FakeRepairLlm()
    brain = AgenticMobileHandler(llm_client=llm)
    grp = AppGroupConfig(
        code="gen",
        name="Gen",
        target_packages=[],
        policy={"observe_mode": "ui_tree_first"},
        handler_type="agentic_mobile",
        handler_config={},
    )
    # Resuming a task with existing plan/history must NOT wipe working_memory!
    ctx = TaskRuntimeContext(
        task_id="tsk_resume",
        tenant_id="ten_1",
        app_group_code="gen",
        input_payload={"goal": "恢复继续", "package": "com.demo"},
        context_state={
            "plan": ["1. 登录 [done]", "2. 提交 [in_progress]"],
            "history": [{"step": 1, "pkg": "com.demo", "action": {"type": "open_app"}, "ok": True}],
            "working_memory": {"order_id": "ORD-99"},
        },
        step_count=2,
        max_steps=10,
        device_capabilities=["intent", "a11y"],
    )
    start_dec = await brain.on_start(ctx, grp)
    assert start_dec.kind == "observe"
    assert "working_memory" not in start_dec.context_patch
    assert "plan" not in start_dec.context_patch

    # Malformed JSON triggers automatic 1x repair call instead of crashing
    from app.core.protocol import ObservationEnvelope, RpcExecutionResult

    obs = ObservationEnvelope(
        snapshot_id="snap_7",
        pkg="com.demo",
        node_count=6,
        recent_toasts=["操作成功"],
        last_action_events=["VIEW_CLICKED"],
    )
    dec = await brain.on_observation(ctx, grp, obs, RpcExecutionResult(ok=True, executor_actual="a11y"))
    assert dec.kind == "complete"
    assert llm.calls == 2
    assert dec.output_result is not None and dec.output_result["working_memory"]["order_id"] == "ORD-99"
