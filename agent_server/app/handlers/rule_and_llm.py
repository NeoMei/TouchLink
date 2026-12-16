from __future__ import annotations

from app.core.protocol import ObservationEnvelope, RpcExecutionResult
from app.handlers.agentic_brain import AgenticMobileHandler
from app.handlers.base import AppGroupConfig, BaseAppGroupHandler, HandlerDecision, TaskRuntimeContext


class RuleFsmHandler(BaseAppGroupHandler):
    """
    Deterministic multi-step rule / batch handler configured via AppGroup.handler_config_json.
    Example handler_config_json:
    {
      "initial_batch": [ {"action": {"type": "open_app", "package": "com.android.settings"}, "wait_after_ms": 1000} ],
      "extract_keywords": ["电池", "电量"]
    }
    """

    async def on_start(self, task: TaskRuntimeContext, group: AppGroupConfig) -> HandlerDecision:
        cfg = group.handler_config or {}
        steps = task.input_payload.get("steps") or cfg.get("initial_batch") or []
        if not steps:
            return HandlerDecision(
                kind="observe",
                directive={"include_tree": True, "include_screenshot": False},
                reason="采集初始屏幕状态",
            )
        return HandlerDecision(
            kind="batch",
            directive={
                "task_id": task.task_id,
                "stop_on_error": bool(cfg.get("stop_on_error", True)),
                "return_final_observe": True,
                "include_screenshot": bool(cfg.get("include_screenshot", False)),
                "policy": group.policy or {},
                "steps": steps,
            },
            reason="执行应用组预设 Batch 规则步骤",
        )

    async def on_observation(
        self,
        task: TaskRuntimeContext,
        group: AppGroupConfig,
        obs: ObservationEnvelope,
        last_step: RpcExecutionResult,
    ) -> HandlerDecision:
        cfg = group.handler_config or {}
        keywords = cfg.get("extract_keywords") or []
        matched_texts: list[str] = []
        all_texts: list[str] = []
        for n in obs.nodes:
            t = n.text.strip()
            if not t:
                continue
            all_texts.append(t)
            if keywords and any(k in t for k in keywords):
                matched_texts.append(t)
        return HandlerDecision(
            kind="complete",
            output_result={
                "pkg": obs.pkg,
                "activity": obs.activity,
                "node_count": obs.node_count,
                "matched_texts": matched_texts,
                "sample_texts": all_texts[:30],
                "executor_actual": last_step.executor_actual,
                "fallback_reason": last_step.fallback_reason,
            },
            reason="规则步骤执行完毕并完成文本抽取",
        )


# Backward-compatible alias: upgraded to full AgenticMobileHandler cognitive loop
HybridLlmHandler = AgenticMobileHandler
