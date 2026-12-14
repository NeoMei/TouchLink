from __future__ import annotations

import asyncio
import json
import logging
from typing import Any

import httpx

from app.core.security import sign_webhook

logger = logging.getLogger("agent_server.webhook")


class WebhookDispatcher:
    """Delivers HMAC-SHA256 signed callbacks to tenant business apps."""

    def __init__(self, timeout_sec: float = 10.0, max_retries: int = 3) -> None:
        self.timeout_sec = timeout_sec
        self.max_retries = max_retries
        self.delivered_log: list[dict[str, Any]] = []  # Useful for dev inspection/tests

    async def send(
        self,
        url: str,
        secret: str,
        event: str,
        payload: dict[str, Any],
    ) -> bool:
        if not url.strip():
            return False

        body_obj = {"event": event, "data": payload}
        raw_body = json.dumps(body_obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        headers = {
            "Content-Type": "application/json",
            "X-Agent-Event": event,
            "X-Agent-Signature": sign_webhook(secret, raw_body),
        }

        if url.startswith("memory://"):
            self.delivered_log.append({"url": url, "event": event, "payload": payload, "headers": headers})
            return True

        delay = 1.0
        async with httpx.AsyncClient(timeout=self.timeout_sec) as client:
            for attempt in range(1, self.max_retries + 1):
                try:
                    resp = await client.post(url, content=raw_body, headers=headers)
                    if 200 <= resp.status_code < 300:
                        self.delivered_log.append({"url": url, "event": event, "status": resp.status_code})
                        return True
                    logger.warning("Webhook %s returned HTTP %s (attempt %d)", url, resp.status_code, attempt)
                except Exception as exc:
                    logger.warning("Webhook %s error on attempt %d: %s", url, attempt, exc)
                if attempt < self.max_retries:
                    await asyncio.sleep(delay)
                    delay *= 2.0
        return False
