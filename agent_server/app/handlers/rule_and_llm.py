from __future__ import annotations

import json
from typing import Any

from app.core.protocol import ObservationEnvelope, RpcExecutionResult
from app.handlers.base import AppGroupConfig, BaseAppGroupHandler, HandlerDecision, TaskRuntimeContext
from app.handlers.llm_client import ModelClient, extract_json_object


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


SYSTEM_HYBRID_PROMPT = """你是多租户手机操控中控 Server 的决策大脑。
你会收到当前手机的精简 UI 树（坐标归一化 0..1000）以及可选截图。
请只输出一个合法 JSON 对象，格式：
{
  "decision": "exec" | "observe" | "complete" | "fail" | "human_intervention",
  "reason": "简短中文说明",
  "executor": "auto" | "intent" | "a11y" | "esp32",
  "action": { ... },
  "extracted_data": { ... }
}
支持的 action.type：open_app, open_uri, click_node(selector:{text/text_contains/res_id/node_id}, x, y), set_text(selector, text, submit), scroll_node(direction), global_action(act:home/back), esp_tap(x,y), esp_swipe(x1,y1,x2,y2,ms), wait(ms)。
遇到支付密码、短信验证码、人脸验证必须立刻输出 decision="human_intervention"。
"""


class HybridLlmHandler(BaseAppGroupHandler):
    """Text-UI-tree first LLM planner that automatically escalates to VLM + ESP32 when needed."""

    def __init__(self, llm_client: ModelClient | None = None) -> None:
        self.llm = llm_client or ModelClient()

    async def on_start(self, task: TaskRuntimeContext, group: AppGroupConfig) -> HandlerDecision:
        target_pkgs = group.target_packages or []
        open_pkg = task.input_payload.get("package") or (target_pkgs[0] if target_pkgs else "")
        observe_mode = (group.policy or {}).get("observe_mode", "ui_tree_first")
        want_shot = observe_mode == "vision_only"
        if open_pkg:
            return HandlerDecision(
                kind="exec",
                directive={
                    "task_id": task.task_id,
                    "executor": "intent",
                    "fallback": "none",
                    "return_observe": True,
                    "include_screenshot": want_shot,
                    "action": {"type": "open_app", "package": open_pkg},
                },
                reason=f"先拉起目标应用 {open_pkg}",
            )
        return HandlerDecision(
            kind="observe",
            directive={"include_tree": True, "include_screenshot": want_shot},
            reason="观察当前屏幕状态",
        )

    async def on_observation(
        self,
        task: TaskRuntimeContext,
        group: AppGroupConfig,
        obs: ObservationEnvelope,
        last_step: RpcExecutionResult,
    ) -> HandlerDecision:
        if obs.screenshot_blocked:
            return HandlerDecision(
                kind="human_intervention",
                reason="检测到 FLAG_SECURE 受保护界面，需人工接管",
            )

        if not self.llm.is_configured:
            return HandlerDecision(
                kind="fail",
                reason="未配置 LLM_API_KEY，无法执行 hybrid_llm 决策",
            )

        observe_mode = (group.policy or {}).get("observe_mode", "ui_tree_first")
        sparse_tree = obs.node_count < 4
        if (observe_mode == "vision_only" or sparse_tree) and not obs.screenshot_b64:
            return HandlerDecision(
                kind="observe",
                directive={"include_tree": True, "include_screenshot": True},
                reason="UI 树稀疏或视觉模式，按需补充截屏进行 VLM 分析",
            )

        goal = str(task.input_payload.get("goal") or group.handler_config.get("default_goal") or "完成任务")
        compact_nodes = [n.model_dump() for n in obs.nodes[:90]]
        user_prompt = (
            f"任务目标：{goal}\n"
            f"当前包名：{obs.pkg} / Activity：{obs.activity}\n"
            f"当前步数：{task.step_count}/{task.max_steps}\n"
            f"已累计上下文：{json.dumps(task.context_state, ensure_ascii=False)}\n"
            f"上一步执行结果：ok={last_step.ok}, executor={last_step.executor_actual}, fallback={last_step.fallback_reason}\n"
            f"精简 UI 节点：\n{json.dumps(compact_nodes, ensure_ascii=False)}"
        )

        if obs.screenshot_b64:
            raw = await self.llm.complete_vision(SYSTEM_HYBRID_PROMPT, user_prompt, obs.screenshot_b64)
        else:
            raw = await self.llm.complete_text(SYSTEM_HYBRID_PROMPT, user_prompt, expect_json=True)

        parsed = extract_json_object(raw)
        dec = str(parsed.get("decision", "fail"))
        reason = str(parsed.get("reason", ""))
        extracted = parsed.get("extracted_data") or {}

        if dec == "complete":
            return HandlerDecision(kind="complete", output_result=extracted or {"summary": reason}, reason=reason)
        if dec in ("fail", "human_intervention"):
            return HandlerDecision(kind=dec, reason=reason, output_result=extracted or None)
        if dec == "observe":
            return HandlerDecision(
                kind="observe",
                directive={"include_tree": True, "include_screenshot": True},
                context_patch=extracted if isinstance(extracted, dict) else {},
                reason=reason,
            )

        action = parsed.get("action") or {"type": "wait", "ms": 1000}
        default_exec = "esp32" if observe_mode == "vision_only" else str(parsed.get("executor", "auto"))
        return HandlerDecision(
            kind="exec",
            directive={
                "task_id": task.task_id,
                "executor": default_exec,
                "fallback": "esp32",
                "verify_change": True,
                "return_observe": True,
                "include_screenshot": observe_mode == "vision_only",
                "action": action,
            },
            context_patch=extracted if isinstance(extracted, dict) else {},
            reason=reason,
        )
