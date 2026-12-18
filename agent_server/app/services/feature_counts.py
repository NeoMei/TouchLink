"""Bounded counts and completed foreground intervals from registered devices."""
import asyncio
import hmac
import random
import re
import time
import uuid
from dataclasses import dataclass, field

import httpx

from app.gateway.ws_hub import DeviceSession, DeviceWsHub
from app.services.monitor import APP_ID, ORIGIN, VERSION

FEATURES = frozenset({
    "task_started", "task_succeeded", "mobile_observed",
    "mobile_action_succeeded", "mobile_batch_succeeded",
})


@dataclass
class Pending:
    due: float
    events: list[dict] = field(default_factory=list)
    retries: int = 0
    retry_size: int = 0


class FeatureCounts:
    def __init__(self, write_key: str, salt: str):
        self.write_key = write_key
        self.salt = salt.encode()
        self.batches: dict[tuple[str, str, str], Pending] = {}
        self.size = 0
        self.wake = asyncio.Event()
        self.next_send = 0.0

    def add(self, session: DeviceSession, name: str) -> None:
        if name in FEATURES:
            self._append(session, {"name": name, "at": int(time.time() * 1000)})

    def lifecycle(self, session: DeviceSession, events: object) -> None:
        if (not session.registered or session.monitor_platform != "android"
                or not isinstance(events, list) or len(events) > 20):
            return
        now = int(time.time() * 1000)
        for item in events:
            if not isinstance(item, dict):
                continue
            at = item.get("at")
            if type(at) is not int or abs(now - at) > 300000:
                continue
            name = item.get("name")
            if name not in ("app_started", "app_foreground") or at <= session.usage_last_at.get(name, 0):
                continue
            event = {"name": name, "at": at}
            if name == "app_foreground":
                seconds = item.get("seconds")
                if type(seconds) is not int or not 1 <= seconds <= 86400:
                    continue
                event["seconds"] = seconds
            if event == item:
                session.usage_last_at[name] = at
                self._append(session, event)

    def _append(self, session: DeviceSession, event: dict) -> None:
        if not session.registered or session.monitor_platform not in ("android", "esp32") or self.size >= 2000:
            return
        # Separate the usage pseudonym from authenticated status and device IDs.
        digest = hmac.digest(self.salt, b"feature:v1:" + session.device_id.encode(), "sha256")
        version = session.monitor_version
        key = (str(uuid.UUID(bytes=digest[:16], version=4)), session.monitor_platform,
               version if VERSION.fullmatch(version) else "0.0-unknown")
        batch = self.batches.get(key)
        if batch is None:
            batch = self.batches[key] = Pending(time.monotonic() + random.uniform(30, 45))
        if len(batch.events) >= 100:
            return
        batch.events.append({**event, "id": str(uuid.uuid4())})
        self.size += 1
        self.wake.set()

    async def tick(self, client: httpx.AsyncClient) -> None:
        now = time.monotonic()
        if now < self.next_send or not self.batches:
            return
        key, batch = min(self.batches.items(), key=lambda pair: pair[1].due)
        if batch.due > now:
            return
        anonymous, platform, version = key
        events = batch.events[:batch.retry_size or 20]
        payload = {"appId": APP_ID, "key": self.write_key, "platform": platform,
                   "version": version, "anonymousId": anonymous, "events": events}
        hint = 0
        try:
            result = await client.post("/api/monitoring/events", json=payload)
            status = result.status_code
            value = result.headers.get("retry-after", "")
            if re.fullmatch(r"[0-9]{1,9}", value):
                hint = int(value)
        except httpx.HTTPError:
            status = 503
        now = time.monotonic()
        # One sender across the gateway. Retry a frozen slice with stable IDs.
        self.next_send = now + 2
        if status == 429 or status >= 500:
            delay = max(hint, 60 if status == 429 else 0, 15 * 2 ** batch.retries)
            self.next_send = now + delay + random.uniform(0, min(delay, 60))
            if batch.retries < 3:
                batch.retries += 1
                batch.retry_size = len(events)
                batch.due = self.next_send
                return
        elif status in (401, 403):
            self.batches.clear()
            self.size = 0
            self.next_send = now + 60
            return
        del batch.events[:len(events)]
        self.size -= len(events)
        if batch.events:
            batch.retries = batch.retry_size = 0
            batch.due = now + random.uniform(30, 45)
        else:
            del self.batches[key]

    async def run(self) -> None:
        async with httpx.AsyncClient(base_url=ORIGIN, timeout=5, trust_env=False) as client:
            while True:
                if not self.batches:
                    self.wake.clear()
                    await self.wake.wait()
                await self.tick(client)
                await asyncio.sleep(1)


def start_feature_counts(hub: DeviceWsHub, settings) -> asyncio.Task | None:
    if (settings.unihub_origin.rstrip("/") != ORIGIN or settings.unihub_app_id != APP_ID
            or len(settings.monitor_installation_salt) < 32
            or not re.fullmatch(r"uaw_[A-Za-z0-9_-]{43}", settings.monitor_feature_write_key)):
        return None
    counts = FeatureCounts(settings.monitor_feature_write_key, settings.monitor_installation_salt)
    hub.on_feature = counts.add
    if settings.monitor_app_usage:
        hub.on_usage = counts.lifecycle
    return asyncio.create_task(counts.run(), name="touchlink-feature-counts")
