from __future__ import annotations

import json
from typing import Any

import httpx

from app.config import settings


class ModelClient:
    """Unified async LLM / VLM client (OpenAI-compatible & Gemini)."""

    def __init__(
        self,
        provider: str | None = None,
        base_url: str | None = None,
        api_key: str | None = None,
        model: str | None = None,
        vlm_model: str | None = None,
    ) -> None:
        self.provider = (provider or settings.llm_provider).lower()
        self.base_url = (base_url or settings.llm_base_url).rstrip("/")
        self.api_key = api_key if api_key is not None else settings.llm_api_key
        self.model = model or settings.llm_model
        self.vlm_model = vlm_model or settings.vlm_model or self.model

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
            temperature=temperature,
        )

    async def _call_openai_compat(
        self,
        model: str,
        system_prompt: str,
        user_prompt: str,
        image_b64: str | None,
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
        headers = {
            "Authorization": f"Bearer {self.api_key}",
            "Content-Type": "application/json",
        }
        async with httpx.AsyncClient(timeout=40.0) as client:
            resp = await client.post(url, json=body, headers=headers)
            resp.raise_for_status()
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
        async with httpx.AsyncClient(timeout=40.0) as client:
            resp = await client.post(url, json=body, headers=headers)
            resp.raise_for_status()
            data = resp.json()
            resp_parts = data["candidates"][0]["content"]["parts"]
            for p in reversed(resp_parts):
                if not p.get("thought", False) and "text" in p:
                    return str(p["text"])
            return str(resp_parts[-1]["text"])


def extract_json_object(raw: str) -> dict[str, Any]:
    start = raw.find("{")
    end = raw.rfind("}")
    if start < 0 or end <= start:
        raise ValueError(f"LLM did not return JSON object: {raw[:160]}")
    return json.loads(raw[start : end + 1])
