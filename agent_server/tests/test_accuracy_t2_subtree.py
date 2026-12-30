from __future__ import annotations

import json
import pytest

from app.core.protocol import ObservationEnvelope, RpcExecutionResult, UiNode
from app.handlers.agentic_brain import AgenticMobileHandler
from app.handlers.base import AppGroupConfig, TaskRuntimeContext
from app.handlers.llm_client import ModelClient


@pytest.mark.asyncio
async def test_agentic_brain_inspect_subtree_emits_root_node_drill_directive(monkeypatch):
    async def fake_complete_text(self, system_prompt: str, user_prompt: str, *args, **kwargs) -> str:
        return json.dumps(
            {
                "thought": "页面节点被截断，下钻商品列表容器 #42 获取完整子节点",
                "decision": "inspect_subtree",
                "root_node_id": 42,
            },
            ensure_ascii=False,
        )

    monkeypatch.setattr(ModelClient, "complete_text", fake_complete_text)
    handler = AgenticMobileHandler(llm_client=ModelClient(api_key="test-key"))
    task = TaskRuntimeContext(
        task_id="t_sub_1",
        tenant_id="ten_1",
        app_group_code="general_agent",
        input_payload={"goal": "找到商品列表底部第 15 项"},
        context_state={},
        step_count=1,
        max_steps=10,
        device_id="dev_1",
        device_capabilities=["intent", "a11y"],
    )
    group = AppGroupConfig(
        code="general_agent",
        name="General",
        target_packages=["com.demo.mall"],
        policy={"observe_mode": "ui_tree_first", "max_nodes": 140},
        handler_type="agentic_mobile",
        handler_config={},
    )
    obs = ObservationEnvelope(
        snapshot_id="snap_99",
        pkg="com.demo.mall",
        activity="MallListActivity",
        tree_hash="h_mall",
        node_count=5,
        truncated_nodes=85,
        nodes=[
            UiNode(id=1, cls="TextView", text="商城首页", bounds=[40, 40, 300, 100]),
            UiNode(id=2, cls="EditText", text="搜索商品", bounds=[320, 40, 960, 100], flags=["editable"]),
            UiNode(id=3, cls="Button", text="综合", bounds=[40, 110, 240, 160], flags=["clickable"]),
            UiNode(id=4, cls="Button", text="销量", bounds=[260, 110, 460, 160], flags=["clickable"]),
            UiNode(id=42, cls="RecyclerView", res="rv_goods", bounds=[0, 170, 1000, 960], flags=["scrollable"]),
        ],
    )

    decision = await handler.on_observation(
        task,
        group,
        obs,
        RpcExecutionResult(ok=True, executor_actual="a11y"),
    )
    assert decision.kind == "observe"
    assert decision.directive["include_tree"] is True
    assert decision.directive["include_screenshot"] is False
    assert decision.directive["root_node_id"] == 42
    assert decision.directive["root_snapshot_id"] == "snap_99"
    assert decision.directive["max_nodes"] >= 300

    obs.snapshot_id = ""
    unbound = await handler.on_observation(task, group, obs, RpcExecutionResult(ok=True, executor_actual="a11y"))
    assert "root_node_id" not in unbound.directive
