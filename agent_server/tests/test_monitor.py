import json
import uuid
from datetime import timedelta

import httpx
import pytest

from app.gateway.ws_hub import DeviceWsHub
from app.services.monitor import APP_ID, ORIGIN, DeviceMonitor


@pytest.mark.asyncio
async def test_monitor_is_scoped_and_only_reports_current_sessions():
    log = []

    def handle(req):
        log.append(req)
        if req.url.path.endswith("/token"):
            return httpx.Response(200, json={"appId": APP_ID, "token": "short-grant"})
        assert req.headers["authorization"] == "Bearer short-grant"
        return httpx.Response(204)

    hub = DeviceWsHub()
    client = DeviceMonitor(hub, "test-secret", "private-salt", 45)
    async with httpx.AsyncClient(base_url=ORIGIN, transport=httpx.MockTransport(handle)) as api:
        for key, platform in [("private-a", "android"), ("private-b", "esp32")]:
            s = await hub.attach(key, None)
            s.monitor_platform = platform
            s.monitor_version = "0.5.0"
            if platform == "esp32":
                s.monitor_battery = 8
        await client.tick(api)
        assert not log
        for key in ["private-a", "private-b"]:
            hub.mark_registered(key)
        await client.tick(api)
        await client.tick(api)
        assert len(log) == 3
        first, second = [json.loads(r.content) for r in log[1:]]
        assert first["platform"] == "android" and first["fault"] is None
        assert second["platform"] == "esp32" and second["fault"] == "BATTERY_LOW"
        assert first["installationId"] != second["installationId"]
        assert uuid.UUID(first["installationId"]).version == 4
        assert all(b"private-" not in r.content for r in log)
        s.monitor_battery = 30
        s.monitor_due = 0
        s.monitor_version = "sensitive string"
        await client.tick(api)
        assert json.loads(log[-1].content) == {**second, "fault": None, "version": "0.0-unknown"}
        s.monitor_due = 0
        s.last_seen -= timedelta(seconds=100)
        await client.tick(api)
        assert len(log) == 4


@pytest.mark.asyncio
async def test_recovery_during_report_is_sent_on_next_tick():
    hub = DeviceWsHub()
    session = await hub.attach("test", None)
    session.monitor_platform = "esp32"
    session.monitor_battery = 7
    hub.mark_registered("test")
    monitor = DeviceMonitor(hub, "secret", "salt", 45)
    sent = []

    def handle(req):
        if req.url.path.endswith("/token"):
            return httpx.Response(200, json={"appId": APP_ID, "token": "grant"})
        sent.append(json.loads(req.content)["fault"])
        session.monitor_battery = 60
        session.monitor_due = 0
        return httpx.Response(204)

    async with httpx.AsyncClient(base_url=ORIGIN, transport=httpx.MockTransport(handle)) as api:
        for _ in range(3):
            await monitor.tick(api)
        assert sent == ["BATTERY_LOW", None]
