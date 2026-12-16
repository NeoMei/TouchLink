from __future__ import annotations

import asyncio
from collections import deque
import json
import logging
import time
import uuid
from typing import Any

import httpx

from app.config import settings
from app.core.security import sign_webhook, sign_webhook_v2, validate_webhook_url

logger = logging.getLogger("agent_server.webhook")


class WebhookDispatcher:
    """Delivers HMAC-SHA256 signed callbacks to tenant business apps with SSRF protection & bounded audit ring."""

    def __init__(
        self,
        timeout_sec: float = 10.0,
        max_retries: int = 3,
        allow_private: bool | None = None,
    ) -> None:
        self.timeout_sec = timeout_sec
        self.max_retries = max_retries
        self._allow_private = allow_private
        self.delivered_log: deque[dict[str, Any]] = deque(maxlen=200)
        self._client: httpx.AsyncClient | None = None

    def _get_client(self) -> httpx.AsyncClient:
        if self._client is None or self._client.is_closed:
            self._client = httpx.AsyncClient(
                timeout=self.timeout_sec,
                follow_redirects=False,
                limits=httpx.Limits(max_connections=50, max_keepalive_connections=20),
            )
        return self._client

    async def close(self) -> None:
        if self._client is not None and not self._client.is_closed:
            await self._client.aclose()
            self._client = None

    async def send(
        self,
        url: str,
        secret: str,
        event: str,
        payload: dict[str, Any],
    ) -> bool:
        if not url.strip():
            return False

        allow_priv = (
            self._allow_private
            if self._allow_private is not None
            else settings.effective_allow_private_webhooks
        )
        try:
            validate_webhook_url(url, allow_private=allow_priv)
        except ValueError as exc:
            logger.warning("Blocked webhook URL %s: %s", url, exc)
            return False

        event_id = f"evt_{uuid.uuid4().hex[:16]}"
        ts = str(int(time.time()))
        body_obj = {"event_id": event_id, "timestamp": int(ts), "event": event, "data": payload}
        raw_body = json.dumps(body_obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        headers = {
            "Content-Type": "application/json",
            "X-Agent-Event": event,
            "X-Agent-Event-Id": event_id,
            "X-Agent-Timestamp": ts,
            "X-Agent-Signature": sign_webhook(secret, raw_body),
            "X-Agent-Signature-V2": sign_webhook_v2(secret, ts, event_id, raw_body),
        }

        if url.startswith("memory://"):
            self.delivered_log.append({"url": url, "event": event, "event_id": event_id, "payload": payload, "headers": headers})
            return True

        delay = 1.0
        client = self._get_client()
        for attempt in range(1, self.max_retries + 1):
            try:
                resp = await client.post(url, content=raw_body, headers=headers)
                if 200 <= resp.status_code < 300:
                    self.delivered_log.append({"url": url, "event": event, "event_id": event_id, "status": resp.status_code})
                    return True
                logger.warning("Webhook %s returned HTTP %s (attempt %d)", url, resp.status_code, attempt)
            except Exception as exc:
                logger.warning("Webhook %s error on attempt %d: %s", url, attempt, exc)
            if attempt < self.max_retries:
                await asyncio.sleep(delay)
                delay *= 2.0
        return False
