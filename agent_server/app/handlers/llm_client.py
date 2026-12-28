from __future__ import annotations

import asyncio
import contextlib
import contextvars
import json
import logging
import random
import re
import time
from typing import Any, Iterator

import httpx

from app.config import settings

logger = logging.getLogger("agent_server.llm_client")

_RETRYABLE_STATUS_CODES = {408, 429, 500, 502, 503, 504}
_MODEL_FALLBACK_STATUS_CODES = {403, 404}
_VALID_ROLES = {"fast", "planner", "grounder", "text"}

# Async-safe active role carrier so legacy monkeypatched fakes with fixed signatures keep working.
_current_llm_role: contextvars.ContextVar[str | None] = contextvars.ContextVar("touchlink_llm_role", default=None)

_KIMI_DEFAULT_TEMP_RE = re.compile(r"^(?:k3(?:\.\d|-|$)|kimi-k3|kimi-k2\.7|kimi-for-coding)", re.IGNORECASE)
_DISABLE_THINKING_RE = re.compile(r"^(?:deepseek-flash|glm-5\.\d+-flash)", re.IGNORECASE)
_DOUBAO_SEED2_RE = re.compile(r"^(?:doubao-seed-2|coze-2)", re.IGNORECASE)
_DOUBAO_FAST_VARIANT_RE = re.compile(r"(?:turbo|lite)", re.IGNORECASE)
_QWEN_EFFORT_RE = re.compile(r"^(?:qwen3\.[6-9]|qwen4)", re.IGNORECASE)
_DEEPSEEK_GLM_RE = re.compile(r"^(?:deepseek-|glm-)", re.IGNORECASE)
_THINK_TAG_RE = re.compile(r"<think>[\s\S]*?</think>", re.IGNORECASE)
_TOOL_CALL_RE = re.compile(r"<tool_call>\s*([\s\S]*?)\s*</tool_call>", re.IGNORECASE)
_CODE_FENCE_RE = re.compile(r"```(?:json)?|```", re.IGNORECASE)
_MISSING_BRACKET_RE = re.compile(
    r'"(point|point_2d|coordinate|box_2d|bbox)"\s*:\s*(-?\d+(?:\.\d+)?(?:\s*,\s*-?\d+(?:\.\d+)?)+)\s*\]'
)
_PAIR_KEY_XY_RE = re.compile(r'"x"\s*:\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)(?=\s*[,}])')
_PAIR_KEY_NX_RE = re.compile(r'"nx"\s*:\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)(?=\s*[,}])')
_TRAILING_COMMA_RE = re.compile(r",\s*([}\]])")


@contextlib.contextmanager
def llm_role_scope(role: str | None) -> Iterator[None]:
    """Sets the routing role (`fast` | `planner` | `grounder` | `text`) for nested ModelClient calls."""
    norm = role.strip().lower() if isinstance(role, str) and role.strip() else None
    if norm not in _VALID_ROLES:
        norm = None
    token = _current_llm_role.set(norm)
    try:
        yield
    finally:
        _current_llm_role.reset(token)


def model_requires_default_temperature(model: str) -> bool:
    return bool(_KIMI_DEFAULT_TEMP_RE.match((model or "").strip()))


def model_supports_disabled_thinking(model: str) -> bool:
    return bool(_DISABLE_THINKING_RE.match((model or "").strip()))


def _parse_csv_models(raw: str | list[str] | None) -> list[str]:
    if not raw:
        return []
    items = raw if isinstance(raw, list) else str(raw).split(",")
    out: list[str] = []
    seen: set[str] = set()
    for item in items:
        mid = str(item or "").strip()
        key = mid.lower()
        if mid and key not in seen:
            seen.add(key)
            out.append(mid)
    return out


class ModelClient:
    """
    Unified async LLM / VLM client (OpenAI-compatible & Gemini) with:
    - Role-based routing (`fast` / `planner` / `grounder` / `text`)
    - Domestic model parameter compatibility (`thinking`, `reasoning_effort`, default `temperature`)
    - 403/404 short-term denial cache and automatic fallback chain for gateway jitter resilience
    - Shared httpx.AsyncClient connection pool, retry/backoff, and /metrics counters
    """

    def __init__(
        self,
        provider: str | None = None,
        base_url: str | None = None,
        api_key: str | None = None,
        model: str | None = None,
        vlm_model: str | None = None,
        fast_model: str | None = None,
        planner_model: str | None = None,
        grounder_model: str | None = None,
        fallback_models: str | list[str] | None = None,
        fast_disable_thinking: bool | None = None,
        model_denial_ttl_sec: float | None = None,
        reasoning_effort: str | None = None,
        max_tokens: int | None = None,
        max_retries: int | None = None,
        max_concurrency: int | None = None,
        timeout_sec: float | None = None,
    ) -> None:
        self.provider = (provider or settings.llm_provider).lower()
        self.base_url = (base_url or settings.llm_base_url).rstrip("/")
        self.api_key = api_key if api_key is not None else settings.llm_api_key
        self.model = model or settings.llm_model
        self.vlm_model = vlm_model or settings.vlm_model or self.model
        self.fast_model = (fast_model if fast_model is not None else settings.llm_fast_model).strip()
        self.planner_model = (planner_model if planner_model is not None else settings.llm_planner_model).strip()
        self.grounder_model = (grounder_model if grounder_model is not None else settings.llm_grounder_model).strip()
        self.fallback_models = _parse_csv_models(
            fallback_models if fallback_models is not None else settings.llm_fallback_models
        )
        self.fast_disable_thinking = (
            settings.llm_fast_disable_thinking if fast_disable_thinking is None else bool(fast_disable_thinking)
        )
        self.model_denial_ttl_sec = (
            settings.llm_model_denial_ttl_sec if model_denial_ttl_sec is None else max(0.0, float(model_denial_ttl_sec))
        )
        self.reasoning_effort = (
            reasoning_effort if reasoning_effort is not None else settings.llm_reasoning_effort
        ).strip().lower()
        self.max_tokens = settings.llm_max_tokens if max_tokens is None else max(0, int(max_tokens))
        self.max_retries = max_retries if max_retries is not None else settings.llm_max_retries
        self.timeout_sec = timeout_sec if timeout_sec is not None else settings.llm_timeout_sec
        self._sem = asyncio.Semaphore(max(1, max_concurrency or settings.llm_max_concurrency))
        self._client: httpx.AsyncClient | None = None
        self._supports_response_format: bool = True
        self._supports_reasoning_effort: bool = True
        self._no_thinking_models: set[str] = set()
        self._no_temp_models: set[str] = set()
        self._denied_models: dict[str, float] = {}

        self.calls_total: int = 0
        self.retries_total: int = 0
        self.fallbacks_total: int = 0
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

    def resolve_role_candidates(
        self,
        role: str | None,
        *,
        is_vision: bool,
        model_override: str | None = None,
    ) -> list[str]:
        if model_override:
            return [model_override]

        eff_role = (role or _current_llm_role.get() or ("planner" if is_vision else "text")).strip().lower()
        if eff_role == "fast":
            primary = self.fast_model or (self.vlm_model if is_vision else self.model)
        elif eff_role == "grounder":
            primary = self.grounder_model or self.planner_model or self.vlm_model or self.model
        elif eff_role == "planner":
            primary = self.planner_model or (self.vlm_model if is_vision else self.model)
        else:
            primary = self.model

        raw_chain = [primary, *self.fallback_models]
        if is_vision and self.vlm_model:
            raw_chain.append(self.vlm_model)

        deduped: list[str] = []
        seen: set[str] = set()
        for mid in raw_chain:
            clean = (mid or "").strip()
            low = clean.lower()
            if clean and low not in seen:
                seen.add(low)
                deduped.append(clean)

        now = time.monotonic()
        active = [m for m in deduped if self._denied_models.get(m.lower(), 0.0) <= now]
        return active if active else deduped

    def _record_denied_model(self, model: str) -> None:
        if self.model_denial_ttl_sec > 0:
            self._denied_models[model.lower()] = time.monotonic() + self.model_denial_ttl_sec

    def _needs_external_grounder(self) -> bool:
        """True only when a dedicated grounder model is explicitly configured distinct from the planner."""
        if not self.grounder_model:
            return False
        planner = self.planner_model or self.vlm_model or self.model
        return self.grounder_model.lower() != planner.lower()

    def _apply_model_params(
        self,
        body: dict[str, Any],
        *,
        model: str,
        role: str,
        temperature: float,
        disable_thinking: bool | None,
    ) -> None:
        ml = model.lower()
        if ml in self._no_temp_models or model_requires_default_temperature(model):
            body.pop("temperature", None)
        else:
            body["temperature"] = temperature

        want_disable = (
            bool(disable_thinking)
            if disable_thinking is not None
            else (role == "fast" and self.fast_disable_thinking)
        )
        if want_disable and model_supports_disabled_thinking(model) and ml not in self._no_thinking_models:
            body["thinking"] = {"type": "disabled"}
            body.pop("reasoning_effort", None)
            return

        body.pop("thinking", None)
        if _DOUBAO_SEED2_RE.match(model):
            effort = "none" if (role in ("fast", "grounder") or _DOUBAO_FAST_VARIANT_RE.search(model)) else "low"
            if self._supports_reasoning_effort:
                body["reasoning_effort"] = effort
        elif _QWEN_EFFORT_RE.match(model):
            if self._supports_reasoning_effort:
                body["reasoning_effort"] = "low"
        elif self.reasoning_effort and self._supports_reasoning_effort:
            is_effort_model = (
                bool(_DEEPSEEK_GLM_RE.match(model))
                or "deepseek.com" in self.base_url.lower()
                or "bigmodel.cn" in self.base_url.lower()
            )
            if is_effort_model:
                body["reasoning_effort"] = self.reasoning_effort

    async def complete_text(
        self,
        system_prompt: str,
        user_prompt: str,
        model_override: str | None = None,
        expect_json: bool = False,
        temperature: float = 0.2,
        *,
        role: str | None = None,
        disable_thinking: bool | None = None,
    ) -> str:
        if not self.is_configured:
            raise RuntimeError("LLM_API_KEY is not configured")
        eff_role = (role or _current_llm_role.get() or "text").strip().lower()
        candidates = self.resolve_role_candidates(eff_role, is_vision=False, model_override=model_override)
        if self.provider == "gemini":
            return await self._call_gemini(
                model=candidates[0],
                text=f"{system_prompt}\n\n{user_prompt}",
                image_b64=None,
                expect_json=expect_json,
                temperature=temperature,
            )
        return await self._call_openai_compat(
            candidates=candidates,
            role=eff_role,
            system_prompt=system_prompt,
            user_prompt=user_prompt,
            image_b64=None,
            expect_json=expect_json,
            temperature=temperature,
            disable_thinking=disable_thinking,
        )

    async def complete_vision(
        self,
        system_prompt: str,
        user_prompt: str,
        screenshot_b64: str,
        model_override: str | None = None,
        expect_json: bool = True,
        temperature: float = 0.1,
        *,
        role: str | None = None,
        disable_thinking: bool | None = None,
    ) -> str:
        if not self.is_configured:
            raise RuntimeError("LLM_API_KEY is not configured")
        eff_role = (role or _current_llm_role.get() or "planner").strip().lower()
        candidates = self.resolve_role_candidates(eff_role, is_vision=True, model_override=model_override)
        if self.provider == "gemini":
            return await self._call_gemini(
                model=candidates[0],
                text=f"{system_prompt}\n\n{user_prompt}",
                image_b64=screenshot_b64,
                expect_json=expect_json,
                temperature=temperature,
            )
        return await self._call_openai_compat(
            candidates=candidates,
            role=eff_role,
            system_prompt=system_prompt,
            user_prompt=user_prompt,
            image_b64=screenshot_b64,
            expect_json=expect_json,
            temperature=temperature,
            disable_thinking=disable_thinking,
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
        candidates: list[str],
        role: str,
        system_prompt: str,
        user_prompt: str,
        image_b64: str | None,
        expect_json: bool,
        temperature: float,
        disable_thinking: bool | None = None,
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

        headers = {
            "Authorization": f"Bearer {self.api_key}",
            "Content-Type": "application/json",
        }
        last_exc: httpx.HTTPStatusError | None = None
        for idx, model in enumerate(candidates):
            body: dict[str, Any] = {
                "model": model,
                "messages": [
                    {"role": "system", "content": system_prompt},
                    {"role": "user", "content": user_content},
                ],
            }
            if self.max_tokens > 0:
                body["max_tokens"] = self.max_tokens
            if expect_json and self._supports_response_format and image_b64 is None:
                body["response_format"] = {"type": "json_object"}
            self._apply_model_params(
                body,
                model=model,
                role=role,
                temperature=temperature,
                disable_thinking=disable_thinking,
            )

            try:
                resp = await self._post_with_retry(url, json_body=body, headers=headers)
            except httpx.HTTPStatusError as exc:
                status = exc.response.status_code
                if status in _MODEL_FALLBACK_STATUS_CODES and idx + 1 < len(candidates):
                    self._record_denied_model(model)
                    self.fallbacks_total += 1
                    logger.warning(
                        "LLM model %s returned HTTP %s (role=%s); caching denial and falling back to %s",
                        model,
                        status,
                        role,
                        candidates[idx + 1],
                    )
                    last_exc = exc
                    continue

                if status in (400, 422):
                    changed = False
                    err_text = (exc.response.text or "").lower()
                    if "temperature" in body and "temperature" in err_text:
                        self._no_temp_models.add(model.lower())
                        body.pop("temperature", None)
                        changed = True
                    if "thinking" in body:
                        self._no_thinking_models.add(model.lower())
                        body.pop("thinking", None)
                        changed = True
                    if "response_format" in body and ("response_format" in err_text or not changed):
                        self._supports_response_format = False
                        body.pop("response_format", None)
                        changed = True
                    if "reasoning_effort" in body and ("reasoning_effort" in err_text or not changed):
                        self._supports_reasoning_effort = False
                        body.pop("reasoning_effort", None)
                        changed = True
                    if changed:
                        resp = await self._post_with_retry(url, json_body=body, headers=headers)
                    else:
                        raise
                else:
                    raise

            data = resp.json()
            return str(data["choices"][0]["message"]["content"])

        assert last_exc is not None
        raise last_exc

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
            "fallbacks_total": self.fallbacks_total,
            "errors_total": self.errors_total,
        }


def _repair_vlm_json_text(raw: str) -> str:
    cleaned = _THINK_TAG_RE.sub("", raw or "")
    cleaned = _CODE_FENCE_RE.sub("", cleaned).strip()
    cleaned = _PAIR_KEY_NX_RE.sub(r'"nx":\1,"ny":\2', cleaned)
    cleaned = _PAIR_KEY_XY_RE.sub(r'"x":\1,"y":\2', cleaned)
    cleaned = _MISSING_BRACKET_RE.sub(r'"\1":[\2]', cleaned)
    cleaned = _TRAILING_COMMA_RE.sub(r"\1", cleaned)
    return cleaned


def _try_parse_json_dict(text: str) -> dict[str, Any] | None:
    try:
        parsed = json.loads(text)
    except (ValueError, json.JSONDecodeError):
        return None
    return parsed if isinstance(parsed, dict) else None


def extract_json_object(raw: str) -> dict[str, Any]:
    """Extracts a JSON object while tolerating `<think>` blocks, `<tool_call>` XML, and minor VLM quirks."""
    if not isinstance(raw, str) or not raw.strip():
        raise ValueError("LLM did not return JSON object: (empty)")

    tc_match = _TOOL_CALL_RE.search(raw)
    if tc_match:
        tc_obj = _try_parse_json_dict(_repair_vlm_json_text(tc_match.group(1)))
        if tc_obj is not None:
            return tc_obj

    cleaned = _repair_vlm_json_text(raw)
    direct = _try_parse_json_dict(cleaned)
    if direct is not None:
        return direct

    start = cleaned.find("{")
    if start < 0:
        raise ValueError(f"LLM did not return JSON object: {raw[:160]}")

    # Prefer balanced closing brace first (handles extra trailing `}` observed on gui-plus-2026-02-26).
    depth = 0
    in_str = False
    escaped = False
    for idx in range(start, len(cleaned)):
        ch = cleaned[idx]
        if in_str:
            if escaped:
                escaped = False
            elif ch == "\\":
                escaped = True
            elif ch == '"':
                in_str = False
            continue
        if ch == '"':
            in_str = True
        elif ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                balanced = _try_parse_json_dict(cleaned[start : idx + 1])
                if balanced is not None:
                    return balanced
                break

    end = cleaned.rfind("}")
    if end > start:
        sub = _try_parse_json_dict(cleaned[start : end + 1])
        if sub is not None:
            return sub

    if depth > 0:
        closed = _try_parse_json_dict(cleaned[start:] + ("}" * depth))
        if closed is not None:
            return closed

    raise ValueError(f"LLM did not return JSON object: {raw[:160]}")
