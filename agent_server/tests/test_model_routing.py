from __future__ import annotations

import json
from typing import Any

import httpx
import pytest

from app.handlers.llm_client import (
    ModelClient,
    extract_json_object,
    llm_role_scope,
    model_requires_default_temperature,
    model_supports_disabled_thinking,
)


def _mock_transport(handler):
    return httpx.MockTransport(handler)


@pytest.mark.asyncio
async def test_role_routing_and_parameter_adaptation() -> None:
    seen: list[dict[str, Any]] = []

    def handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        seen.append(body)
        return httpx.Response(200, json={"choices": [{"message": {"content": '{"ok": true}'}}]})

    client = ModelClient(
        base_url="https://llmrouter-test.quukk.com/v1",
        api_key="test-key",
        model="deepseek-flash",
        vlm_model="deepseek-flash",
        fast_model="deepseek-flash",
        planner_model="doubao-seed-2-2-turbo-261215",
        grounder_model="gui-plus-2026-02-26",
        fallback_models="qwen4-max,deepseek-flash,doubao-seed-2-1-lite-260915",
        reasoning_effort="low",
    )
    client._client = httpx.AsyncClient(transport=_mock_transport(handler))
    try:
        # 1. Fast perception disables thinking on deepseek-flash
        with llm_role_scope("fast"):
            await client.complete_vision("sys", "usr", "AA==")
        # 2. Planner uses doubao-seed-2-2-turbo with reasoning_effort="none"
        with llm_role_scope("planner"):
            await client.complete_vision("sys", "usr", "AA==")
        # 3. Grounder uses gui-plus-2026-02-26 without reasoning_effort/thinking
        with llm_role_scope("grounder"):
            await client.complete_vision("sys", "usr", "AA==")
        # 4. Explicit kimi-k3.2-flash omits temperature
        await client.complete_vision("sys", "usr", "AA==", model_override="kimi-k3.2-flash")
        # 5. qwen4-max uses reasoning_effort="low"
        await client.complete_vision("sys", "usr", "AA==", model_override="qwen4-max")
    finally:
        await client.close()

    assert seen[0]["model"] == "deepseek-flash"
    assert seen[0]["thinking"] == {"type": "disabled"}
    assert "reasoning_effort" not in seen[0]
    assert seen[0]["max_tokens"] == 2048

    assert seen[1]["model"] == "doubao-seed-2-2-turbo-261215"
    assert seen[1]["reasoning_effort"] == "none"
    assert "thinking" not in seen[1]

    assert seen[2]["model"] == "gui-plus-2026-02-26"
    assert "thinking" not in seen[2]
    assert "reasoning_effort" not in seen[2]

    assert seen[3]["model"] == "kimi-k3.2-flash"
    assert "temperature" not in seen[3]

    assert seen[4]["model"] == "qwen4-max"
    assert seen[4]["reasoning_effort"] == "low"


@pytest.mark.asyncio
async def test_single_provider_deepseek_keeps_planner_effort_low() -> None:
    seen: list[dict[str, Any]] = []

    def handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        seen.append(body)
        return httpx.Response(200, json={"choices": [{"message": {"content": '{"ok": true}'}}]})

    client = ModelClient(
        base_url="https://api.deepseek.com",
        api_key="test-key",
        model="deepseek-flash",
        vlm_model="deepseek-flash",
        fast_model="",
        planner_model="",
        grounder_model="",
        reasoning_effort="low",
    )
    client._client = httpx.AsyncClient(transport=_mock_transport(handler))
    try:
        with llm_role_scope("fast"):
            await client.complete_vision("sys", "usr", "AA==")
        with llm_role_scope("planner"):
            await client.complete_vision("sys", "usr", "AA==")
    finally:
        await client.close()

    assert seen[0]["thinking"] == {"type": "disabled"}
    assert "reasoning_effort" not in seen[0]
    assert seen[1]["reasoning_effort"] == "low"
    assert "thinking" not in seen[1]


@pytest.mark.asyncio
async def test_403_denial_cache_and_fallback_chain() -> None:
    seen_models: list[str] = []

    def handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        mid = body["model"]
        seen_models.append(mid)
        if mid == "doubao-seed-2-2-turbo-261215":
            return httpx.Response(403, json={"error": "model_not_allowed"})
        return httpx.Response(200, json={"choices": [{"message": {"content": '{"ok": true}'}}]})

    client = ModelClient(
        base_url="https://llmrouter-test.quukk.com/v1",
        api_key="test-key",
        planner_model="doubao-seed-2-2-turbo-261215",
        fallback_models=["qwen4-max", "deepseek-flash"],
        model_denial_ttl_sec=300.0,
        max_retries=1,
    )
    client._client = httpx.AsyncClient(transport=_mock_transport(handler))
    try:
        await client.complete_vision("sys", "usr", "AA==", role="planner")
        await client.complete_vision("sys", "usr", "AA==", role="planner")
    finally:
        await client.close()

    assert seen_models == ["doubao-seed-2-2-turbo-261215", "qwen4-max", "qwen4-max"]
    assert client.metrics_snapshot()["fallbacks_total"] == 1


@pytest.mark.asyncio
async def test_400_thinking_rejection_does_not_disable_response_format() -> None:
    calls: list[dict[str, Any]] = []

    def handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        calls.append(body)
        if "thinking" in body:
            return httpx.Response(400, json={"error": "thinking parameter is not supported"})
        return httpx.Response(200, json={"choices": [{"message": {"content": '{"ok": true}'}}]})

    client = ModelClient(
        base_url="https://llmrouter-test.quukk.com/v1",
        api_key="test-key",
        fast_model="deepseek-flash",
        max_retries=1,
    )
    client._client = httpx.AsyncClient(transport=_mock_transport(handler))
    try:
        await client.complete_text("sys", "usr", expect_json=True, role="fast")
        await client.complete_text("sys", "usr", expect_json=True, role="fast")
    finally:
        await client.close()

    assert "thinking" in calls[0]
    assert "thinking" not in calls[1]
    assert calls[1]["response_format"] == {"type": "json_object"}
    assert "thinking" not in calls[2]
    assert calls[2]["response_format"] == {"type": "json_object"}


@pytest.mark.asyncio
async def test_400_temperature_rejection_retries_without_temperature() -> None:
    calls: list[dict[str, Any]] = []

    def handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        calls.append(body)
        if "temperature" in body:
            return httpx.Response(400, json={"error": "invalid temperature: only 1 is allowed"})
        return httpx.Response(200, json={"choices": [{"message": {"content": '{"ok": true}'}}]})

    client = ModelClient(
        base_url="https://llmrouter-test.quukk.com/v1",
        api_key="test-key",
        model="custom-strict-temp-model",
        max_retries=1,
    )
    client._client = httpx.AsyncClient(transport=_mock_transport(handler))
    try:
        await client.complete_text("sys", "usr", expect_json=True, temperature=0.1)
    finally:
        await client.close()

    assert "temperature" in calls[0]
    assert "temperature" not in calls[1]


def test_extract_json_object_repairs_domestic_vlm_quirks() -> None:
    # MiniMax-M3 <think> wrapper
    assert extract_json_object('<think>let me check\n{not json}</think>\n{"decision": "complete"}') == {
        "decision": "complete"
    }
    # gui-plus-2026-02-26 extra trailing brace
    assert extract_json_object('{"found":true,"point":[868, 38]}}') == {"found": True, "point": [868, 38]}
    # gui-plus-2026-02-26 missing `[`
    assert extract_json_object('{"found":true,"point":93, 323]}') == {"found": True, "point": [93, 323]}
    # <tool_call> wrapper
    assert extract_json_object('Action: click\n<tool_call>\n{"name": "click", "x": 100,200,}\n</tool_call>') == {
        "name": "click",
        "x": 100,
        "y": 200,
    }
    # Unclosed brace recovery
    assert extract_json_object('```json\n{"verdict": "incomplete", "missing": "发送"') == {
        "verdict": "incomplete",
        "missing": "发送",
    }
    # Still rejects empty / non-JSON
    with pytest.raises(ValueError):
        extract_json_object("")
    with pytest.raises(ValueError):
        extract_json_object("no json here")


def test_model_capability_helpers() -> None:
    assert model_requires_default_temperature("kimi-k3.2-flash")
    assert model_requires_default_temperature("k3.1-pro-highspeed")
    assert not model_requires_default_temperature("doubao-seed-2-2-turbo-261215")
    assert model_supports_disabled_thinking("deepseek-flash")
    assert model_supports_disabled_thinking("glm-5.3-flash")
    assert not model_supports_disabled_thinking("qwen4-max")


@pytest.mark.asyncio
async def test_dedicated_grounder_refinement_only_when_distinct() -> None:
    from app.handlers.agentic_brain import AgenticMobileHandler

    same_client = ModelClient(
        base_url="https://llmrouter-test.quukk.com/v1",
        api_key="test-key",
        planner_model="doubao-seed-2-2-turbo-261215",
        grounder_model="doubao-seed-2-2-turbo-261215",
    )
    assert not same_client._needs_external_grounder()

    seen_models: list[str] = []

    def handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        seen_models.append(body["model"])
        return httpx.Response(200, json={"choices": [{"message": {"content": '{"found":true,"point":[924,55]}'}}]})

    split_client = ModelClient(
        base_url="https://llmrouter-test.quukk.com/v1",
        api_key="test-key",
        planner_model="deepseek-flash",
        grounder_model="gui-plus-2026-02-26",
    )
    assert split_client._needs_external_grounder()
    split_client._client = httpx.AsyncClient(transport=_mock_transport(handler))
    try:
        brain = AgenticMobileHandler(llm_client=split_client)
        refined = await brain._refine_unnumbered_coord_with_grounder(
            action={"type": "tap_coord", "x": 925, "y": 70},
            goal="点击右上角设置齿轮",
            thought="点击右上角齿轮图标",
            screenshot_b64="AA==",
        )
    finally:
        await split_client.close()

    assert seen_models == ["gui-plus-2026-02-26"]
    assert refined["x"] == 924
    assert refined["y"] == 55
