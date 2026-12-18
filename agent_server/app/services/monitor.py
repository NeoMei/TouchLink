"""Report only live, authenticated gateway registrations. No socket IDs leave this process."""
import asyncio
import hmac
import logging
import random
import re
import time
import uuid
from datetime import datetime, timezone

import httpx

from app.gateway.ws_hub import DeviceWsHub

logger = logging.getLogger(__name__)
APP_ID = "d68c0fb2-2465-4d8d-bb69-8db65d921602"
ORIGIN = "https://unihub.quukk.com"
VERSION = re.compile(r"[0-9]{1,5}(?:\.[0-9]{1,5}){1,3}(?:[-+][A-Za-z0-9.-]{1,16})?")


class DeviceMonitor:
    def __init__(self, hub: DeviceWsHub, secret: str, salt: str, timeout: int):
        self.hub = hub
        self.secret = secret
        self.salt = salt.encode()
        self.timeout = timeout
        self.grant = ""
        self.renew = 0.0
        self.backoff = 0.0

    def snapshot(self, session):
        version = session.monitor_version
        if not VERSION.fullmatch(version):
            version = "0.0-unknown"
        digest = hmac.digest(self.salt, session.device_id.encode(), "sha256")
        return {
            "installationId": str(uuid.UUID(bytes=digest[:16], version=4)),
            "platform": session.monitor_platform,
            "version": version,
            "fault": "BATTERY_LOW" if 0 <= session.monitor_battery <= 10 else None,
        }

    async def tick(self, client: httpx.AsyncClient):
        now = time.monotonic()
        if now < self.backoff:
            return
        due = []
        for device_id in self.hub.connected_device_ids():
            session = self.hub.get_session(device_id)
            if session and session.monitor_platform and session.monitor_due <= now:
                due.append(session)
        if not due:
            return
        if now >= self.renew:
            response = await client.post("/api/apps/monitoring/token", auth=(APP_ID, self.secret))
            response.raise_for_status()
            lease = response.json()
            if lease["appId"] != APP_ID or not lease["token"]:
                raise ValueError("Invalid monitoring grant")
            self.grant = lease["token"]
            self.renew = now + random.uniform(3000, 3300)
        # Cap the burst during mass reconnects. Never replay an offline snapshot.
        for session in sorted(due, key=lambda s: s.monitor_due)[:12]:
            if self.hub.get_session(session.device_id) is not session:
                continue
            if (datetime.now(timezone.utc) - session.last_seen).total_seconds() > self.timeout:
                session.monitor_due = now + 10
                continue
            payload = self.snapshot(session)
            response = await client.post("/api/apps/monitoring/report", json=payload,
                                         headers={"Authorization": "Bearer " + self.grant})
            if response.status_code == 401:
                self.renew = 0
            if response.status_code == 429:
                self.backoff = time.monotonic() + max(60, int(response.headers.get("retry-after", "60")))
                return
            if response.status_code != 204:
                raise ValueError("Device report rejected")
            # A battery or firmware change may have arrived during the POST.
            session.monitor_due = (time.monotonic() + random.uniform(270, 330)
                                   if self.snapshot(session) == payload else 0)

    async def run(self):
        async with httpx.AsyncClient(base_url=ORIGIN, timeout=5, trust_env=False) as client:
            while True:
                try:
                    await self.tick(client)
                except Exception:
                    logger.warning("Device monitoring unavailable, retrying with current state")
                    self.backoff = time.monotonic() + random.uniform(40, 70)
                await asyncio.sleep(1)


def start_monitor(hub, settings):
    secret = settings.monitor_app_secret
    salt = settings.monitor_installation_salt
    if not secret or len(salt) < 32 or salt == secret:
        return None
    if settings.unihub_origin.rstrip("/") != ORIGIN or settings.unihub_app_id != APP_ID:
        return None
    return asyncio.create_task(DeviceMonitor(hub, secret, salt, settings.heartbeat_timeout_sec).run())
