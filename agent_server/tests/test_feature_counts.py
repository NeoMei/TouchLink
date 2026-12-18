import json
import time
import uuid

import httpx
import pytest

from app.gateway.ws_hub import DeviceWsHub
from app.services.feature_counts import FeatureCounts, start_feature_counts
from app.services.monitor import APP_ID, ORIGIN
from app.config import Settings


@pytest.mark.asyncio
async def test_counts_are_batched_bounded_and_scoped_to_registered_devices():
    counts = FeatureCounts("public-test", "salt" * 10)
    hub = DeviceWsHub()
    hub.on_feature = counts.add
    for platform in ["android", "esp32"]:
        device = "private-" + platform
        session = await hub.attach(device, None)
        session.monitor_platform = platform
        session.monitor_version = "0.5.1" if platform == "android" else "private value"
        hub.record_feature(device, "task_started")
        hub.mark_registered(device)
        hub.record_feature(device, "private-event")
        for _ in range(110):
            hub.record_feature(device, "mobile_observed")
    assert counts.size == 200
    calls = []

    def capture(request):
        assert request.url == ORIGIN + "/api/monitoring/events"
        assert not request.headers.get("authorization")
        assert b"private" not in request.content
        calls.append(json.loads(request.content))
        return httpx.Response(204)

    async with httpx.AsyncClient(base_url=ORIGIN, transport=httpx.MockTransport(capture)) as api:
        await counts.tick(api)
        assert not calls
        for batch in counts.batches.values():
            batch.due = 0
        await counts.tick(api)
        await counts.tick(api)
        assert len(calls) == 1
        counts.next_send = 0
        await counts.tick(api)
    assert [(r["platform"], r["version"]) for r in calls] == [("android", "0.5.1"), ("esp32", "0.0-unknown")]
    assert len({r["anonymousId"] for r in calls}) == 2
    for body in calls:
        assert set(body) == {"appId", "key", "anonymousId", "platform", "version", "events"}
        assert body["appId"] == APP_ID and body["key"] == "public-test"
        assert uuid.UUID(body["anonymousId"]).version == 4
        assert len(body["events"]) == 20
        assert all(set(e) == {"id", "name", "at"} and e["name"] == "mobile_observed" for e in body["events"])
    assert counts.size == 160


@pytest.mark.asyncio
async def test_backoff_preserves_original_ids_and_new_events_until_accepted():
    hub = DeviceWsHub()
    session = await hub.attach("private", None)
    session.monitor_platform = "android"
    hub.mark_registered("private")
    counts = FeatureCounts("test", "salt")
    counts.add(session, "task_started")
    batch = next(iter(counts.batches.values()))
    batch.due = 0
    requests = []

    def respond(request):
        requests.append(request.content)
        if len(requests) == 1:
            counts.add(session, "task_succeeded")
            return httpx.Response(429, headers={"Retry-After": "120"})
        if len(requests) == 2:
            return httpx.Response(204)
        return httpx.Response(403)

    async with httpx.AsyncClient(base_url=ORIGIN, transport=httpx.MockTransport(respond)) as api:
        now = time.monotonic()
        await counts.tick(api)
        assert counts.next_send >= now + 120
        await counts.tick(api)
        assert len(requests) == 1
        counts.next_send = batch.due = 0
        await counts.tick(api)
        assert requests[0] == requests[1]
        assert counts.size == 1
        counts.next_send = batch.due = 0
        await counts.tick(api)
        assert json.loads(requests[2])["events"][0]["name"] == "task_succeeded"
        assert not counts.batches and counts.size == 0


def test_disabled_or_misconfigured_monitor_never_installs_listener():
    hub = DeviceWsHub()
    settings = Settings(_env_file=None, unihub_origin=ORIGIN, unihub_app_id=APP_ID,
                        monitor_installation_salt="salt" * 10)
    assert start_feature_counts(hub, settings) is None
    settings.monitor_feature_write_key = "uaw_" + "a" * 43
    settings.unihub_app_id = "other"
    assert start_feature_counts(hub, settings) is None
    assert hub.on_feature is None


@pytest.mark.asyncio
async def test_android_lifecycle_rejects_other_platforms_duplicates_and_unbounded_content():
    hub = DeviceWsHub()
    session = await hub.attach("test-phone", None)
    counts = FeatureCounts("test", "a"*40)
    now = int(time.time() * 1000)
    events = [{"name": "app_started", "at": now-60000},
              {"name": "app_foreground", "seconds": 60, "at": now}]
    session.monitor_platform = "android"
    counts.lifecycle(session, events)
    hub.mark_registered("test-phone")
    session.monitor_platform = "esp32"
    counts.lifecycle(session, events)
    session.monitor_platform = "android"
    for invalid in [None, {}, events*11, [{**events[1], "seconds": True}],
                    [{**events[1], "seconds": 86401}], [{**events[1], "seconds": 0}],
                    [{**events[0], "at": now-400000}], [{**events[1], "content": "hidden"}],
                    [{"name": "task_started", "at": now}]]:
        counts.lifecycle(session, invalid)
    assert counts.size == 0
    counts.lifecycle(session, events)
    counts.lifecycle(session, events)
    assert counts.size == 2
    batch = next(iter(counts.batches.values()))
    assert [{k:v for k,v in e.items() if k != "id"} for e in batch.events] == events
