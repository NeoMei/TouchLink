from __future__ import annotations

import asyncio
import json
import logging
import random
from typing import Any

import httpx

from app.config import settings

logger = logging.getLogger("agent_server.llm_client")

_RETRYABLE_STATUS_CODES = {408, 429, 500, 502, 503, 504}


class ModelClient:
    """
    Unified async LLM / VLM client (OpenAI-compatible & Gemini):
    - Shared httpx.AsyncClient connection pool (no per-call TCP/TLS handshakes)
    - Concurrency semaphore + jittered exponential backoff retry on transient errors
    - Structured JSON output (`response_format`) with graceful provider fallback
    - Built-in call / retry / error counters for /metrics
    """

    def __init__(
        self,
        provider: str | None = None,
        base_url: str | None = None,
        api_key: str | None = None,
        model: str | None = None,
        vlm_model: str | None = None,
        reasoning_effort: str | None = None,
        max_retries: int | None = None,
        max_concurrency: int | None = None,
        timeout_sec: float | None = None,
    ) -> None:
        self.provider = (provider or settings.llm_provider).lower()
        self.base_url = (base_url or settings.llm_base_url).rstrip("/")
        self.api_key = api_key if api_key is not None else settings.llm_api_key
        self.model = model or settings.llm_model
        self.vlm_model = vlm_model or settings.vlm_model or self.model
        self.reasoning_effort = (
            reasoning_effort if reasoning_effort is not None else settings.llm_reasoning_effort
        ).strip().lower()
        self.max_retries = max_retries if max_retries is not None else settings.llm_max_retries
        self.timeout_sec = timeout_sec if timeout_sec is not None else settings.llm_timeout_sec
        self._sem = asyncio.Semaphore(max(1, max_concurrency or settings.llm_max_concurrency))
        self._client: httpx.AsyncClient | None = None
        self._supports_response_format: bool = True
        self._supports_reasoning_effort: bool = True

        self.calls_total: int = 0
        self.retries_total: int = 0
        self.errors_total: int = 0

    def _get_client(self) -> httpx.AsyncClient:
        if self._client is None or self._client.is_closed:
            self._client = httpx.AsyncClient(
                timeout=self.timeout_sec,
                limits=httpx.Limits(max_connections=32, max_keepalive_connections=16),
            )
        return self._client

    async def close(self) -> None:
        if self._client is not None and not self._client.is_closed:
            await self._client.aclose()
            self._client = None

    @property
    def is_configured(self) -> bool:
        return bool(self.api_key.strip())

    async def complete_text(
        self,
        system_prompt: str,
        user_prompt: str,
        model_override: str | None = None,
        expect_json: bool = False,
        temperature: float = 0.2,
    ) -> str:
        if not self.is_configured:
            raise RuntimeError("LLM_API_KEY is not configured")
        model = model_override or self.model
        if self.provider == "gemini":
            return await self._call_gemini(
                model=model,
                text=f"{system_prompt}\n\n{user_prompt}",
                image_b64=None,
                expect_json=expect_json,
                temperature=temperature,
            )
        return await self._call_openai_compat(
            model=model,
            system_prompt=system_prompt,
            user_prompt=user_prompt,
            image_b64=None,
            expect_json=expect_json,
            temperature=temperature,
        )

    async def complete_vision(
        self,
        system_prompt: str,
        user_prompt: str,
        screenshot_b64: str,
        model_override: str | None = None,
        expect_json: bool = True,
        temperature: float = 0.1,
    ) -> str:
        if not self.is_configured:
            raise RuntimeError("LLM_API_KEY is not configured")
        model = model_override or self.vlm_model
        if self.provider == "gemini":
            return await self._call_gemini(
                model=model,
                text=f"{system_prompt}\n\n{user_prompt}",
                image_b64=screenshot_b64,
                expect_json=expect_json,
                temperature=temperature,
            )
        return await self._call_openai_compat(
            model=model,
            system_prompt=system_prompt,
            user_prompt=user_prompt,
            image_b64=screenshot_b64,
            expect_json=expect_json,
            temperature=temperature,
        )

    async def _post_with_retry(
        self,
        url: str,
        *,
        json_body: dict[str, Any],
        headers: dict[str, str],
    ) -> httpx.Response:
        self.calls_total += 1
        attempts = max(1, self.max_retries)
        last_exc: Exception | None = None
        async with self._sem:
            client = self._get_client()
            for attempt in range(1, attempts + 1):
                try:
                    resp = await client.post(url, json=json_body, headers=headers)
                    if resp.status_code in _RETRYABLE_STATUS_CODES and attempt < attempts:
                        self.retries_total += 1
                        delay = (0.6 * (2 ** (attempt - 1))) + random.uniform(0.05, 0.35)
                        logger.warning(
                            "LLM transient HTTP %s on attempt %d/%d; retrying in %.2fs",
                            resp.status_code,
                            attempt,
                            attempts,
                            delay,
                        )
                        await asyncio.sleep(delay)
                        continue
                    resp.raise_for_status()
                    return resp
                except (httpx.TimeoutException, httpx.ConnectError, httpx.RemoteProtocolError) as exc:
                    last_exc = exc
                    if attempt < attempts:
                        self.retries_total += 1
                        delay = (0.6 * (2 ** (attempt - 1))) + random.uniform(0.05, 0.35)
                        logger.warning(
                            "LLM transport error (%s) on attempt %d/%d; retrying in %.2fs",
                            type(exc).__name__,
                            attempt,
                            attempts,
                            delay,
                        )
                        await asyncio.sleep(delay)
                        continue
                    self.errors_total += 1
                    raise
                except httpx.HTTPStatusError:
                    self.errors_total += 1
                    raise
        assert last_exc is not None
        self.errors_total += 1
        raise last_exc

    async def _call_openai_compat(
        self,
        model: str,
        system_prompt: str,
        user_prompt: str,
        image_b64: str | None,
        expect_json: bool,
        temperature: float,
    ) -> str:
        url = (
            self.base_url
            if self.base_url.endswith("/chat/completions")
            else f"{self.base_url}/chat/completions"
        )
        if image_b64:
            user_content: Any = [
                {"type": "text", "text": user_prompt},
                {"type": "image_url", "image_url": {"url": f"data:image/jpeg;base64,{image_b64}"}},
            ]
        else:
            user_content = user_prompt

        body: dict[str, Any] = {
            "model": model,
            "temperature": temperature,
            "messages": [
                {"role": "system", "content": system_prompt},
                {"role": "user", "content": user_content},
            ],
        }
        if expect_json and self._supports_response_format and image_b64 is None:
            body["response_format"] = {"type": "json_object"}
        if self.reasoning_effort and self._supports_reasoning_effort:
            is_effort_model = (
                model.lower().startswith("deepseek-")
                or model.lower().startswith("glm-")
                or "deepseek.com" in self.base_url.lower()
                or "bigmodel.cn" in self.base_url.lower()
            )
            if is_effort_model:
                body["reasoning_effort"] = self.reasoning_effort

        headers = {
            "Authorization": f"Bearer {self.api_key}",
            "Content-Type": "application/json",
        }
        try:
            resp = await self._post_with_retry(url, json_body=body, headers=headers)
        except httpx.HTTPStatusError as exc:
            if ("response_format" in body or "reasoning_effort" in body) and exc.response.status_code in (400, 422):
                # Provider rejected optional parameter -> remember and retry cleanly without them
                if "response_format" in body:
                    self._supports_response_format = False
                    body.pop("response_format", None)
                if "reasoning_effort" in body:
                    self._supports_reasoning_effort = False
                    body.pop("reasoning_effort", None)
                resp = await self._post_with_retry(url, json_body=body, headers=headers)
            else:
                raise
        data = resp.json()
        return str(data["choices"][0]["message"]["content"])

    async def _call_gemini(
        self,
        model: str,
        text: str,
        image_b64: str | None,
        expect_json: bool,
        temperature: float,
    ) -> str:
        base = self.base_url or "https://generativelanguage.googleapis.com"
        url = f"{base}/v1beta/models/{model}:generateContent"
        parts: list[dict[str, Any]] = [{"text": text}]
        if image_b64:
            parts.append({"inline_data": {"mime_type": "image/jpeg", "data": image_b64}})

        gen_cfg: dict[str, Any] = {"temperature": temperature}
        if expect_json:
            gen_cfg["responseMimeType"] = "application/json"

        body = {"contents": [{"parts": parts}], "generationConfig": gen_cfg}
        headers = {"Content-Type": "application/json", "x-goog-api-key": self.api_key}
        resp = await self._post_with_retry(url, json_body=body, headers=headers)
        data = resp.json()
        resp_parts = data["candidates"][0]["content"]["parts"]
        for p in reversed(resp_parts):
            if not p.get("thought", False) and "text" in p:
                return str(p["text"])
        return str(resp_parts[-1]["text"])

    def metrics_snapshot(self) -> dict[str, int]:
        return {
            "calls_total": self.calls_total,
            "retries_total": self.retries_total,
            "errors_total": self.errors_total,
        }


def extract_json_object(raw: str) -> dict[str, Any]:
    start = raw.find("{")
    end = raw.rfind("}")
    if start < 0 or end <= start:
        raise ValueError(f"LLM did not return JSON object: {raw[:160]}")
    return json.loads(raw[start : end + 1])
