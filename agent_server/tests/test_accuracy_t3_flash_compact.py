from __future__ import annotations

import json
import pytest

from app.core.protocol import ObservationEnvelope, RpcExecutionResult, UiNode
from app.handlers.agentic_brain import AgenticMobileHandler
from app.handlers.base import AppGroupConfig, TaskRuntimeContext
from app.handlers.llm_client import ModelClient


def _sample_obs() -> ObservationEnvelope:
    return ObservationEnvelope(
        snapshot_id="snap_flash_1",
        pkg="com.demo.settings",
        activity="SettingsActivity",
        tree_hash="h_settings",
        node_count=5,
        nodes=[
            UiNode(id=1, cls="TextView", text="设置", bounds=[40, 40, 300, 100]),
            UiNode(id=2, cls="Button", text="通知", bounds=[40, 140, 960, 220], flags=["clickable"]),
            UiNode(id=3, cls="Button", text="隐私", bounds=[40, 240, 960, 320], flags=["clickable"]),
            UiNode(id=4, cls="Button", text="通用", bounds=[40, 340, 960, 420], flags=["clickable"]),
            UiNode(id=5, cls="Button", text="关于本机", bounds=[40, 440, 960, 520], flags=["clickable"]),
        ],
    )


@pytest.mark.asyncio
async def test_flash_compact_prompt_activates_on_clean_flash_and_disables_on_pro_or_incident(monkeypatch):
    captured_sys_prompts: list[str] = []

    async def fake_complete_text(self, system_prompt: str, user_prompt: str, *args, **kwargs) -> str:
        captured_sys_prompts.append(system_prompt)
        return json.dumps(
            {
                "thought": "点通知",
                "decision": "exec",
                "action": {"type": "click_node", "selector": {"node_id": 2, "text": "通知"}},
            },
            ensure_ascii=False,
        )

    monkeypatch.setattr(ModelClient, "complete_text", fake_complete_text)
    handler = AgenticMobileHandler(llm_client=ModelClient(api_key="test-key"))

    # 1. Clean flash turn -> compact appendix enabled
    group_flash = AppGroupConfig(
        code="general_agent",
        name="General",
        target_packages=["com.demo.settings"],
        policy={"observe_mode": "ui_tree_first", "profile": "flash"},
        handler_type="agentic_mobile",
        handler_config={},
    )
    task_flash = TaskRuntimeContext(
        task_id="t_f1",
        tenant_id="ten_1",
        app_group_code="general_agent",
        input_payload={"goal": "打开通知设置"},
        context_state={},
        step_count=1,
        max_steps=10,
        device_id="dev_1",
        device_capabilities=["intent", "a11y"],
    )
    dec1 = await handler.on_observation(task_flash, group_flash, _sample_obs(), RpcExecutionResult(ok=True, executor_actual="a11y"))
    assert dec1.kind == "exec"
    assert "Flash 紧凑输出模式" in captured_sys_prompts[-1]

    # 2. Pro profile -> full reasoning prompt (no compact appendix)
    group_pro = AppGroupConfig(
        code="general_agent",
        name="General",
        target_packages=["com.demo.settings"],
        policy={"observe_mode": "ui_tree_first", "profile": "pro"},
        handler_type="agentic_mobile",
        handler_config={},
    )
    await handler.on_observation(task_flash, group_pro, _sample_obs(), RpcExecutionResult(ok=True, executor_actual="a11y"))
    assert "Flash 紧凑输出模式" not in captured_sys_prompts[-1]

    # 3. Flash profile with active incident (e.g. STALE_REF) -> falls back to full reasoning prompt
    await handler.on_observation(
        task_flash,
        group_flash,
        _sample_obs(),
        RpcExecutionResult(ok=False, executor_actual="a11y", error_code="STALE_REF", detail="stale"),
    )
    assert "Flash 紧凑输出模式" not in captured_sys_prompts[-1]
