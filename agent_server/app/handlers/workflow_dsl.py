from __future__ import annotations

import random
import re
from typing import Any

from app.core.protocol import ObservationEnvelope, RpcExecutionResult
from app.handlers.base import (
    AppGroupConfig,
    BaseAppGroupHandler,
    HandlerDecision,
    TaskRuntimeContext,
)
from app.handlers.llm_client import ModelClient, extract_json_object, llm_role_scope

_TEMPLATE_RE = re.compile(r"\{\{\s*([a-zA-Z0-9_.-]+)\s*\}\}")


def _render_template(value: Any, inputs: dict[str, Any], ctx: dict[str, Any]) -> Any:
    if isinstance(value, str):
        def _replace(match: re.Match[str]) -> str:
            key = match.group(1)
            if key.startswith("input."):
                return str(inputs.get(key[6:], ""))
            if key.startswith("ctx."):
                return str(ctx.get(key[4:], ""))
            return str(inputs.get(key, ctx.get(key, "")))

        return _TEMPLATE_RE.sub(_replace, value)
    if isinstance(value, dict):
        return {k: _render_template(v, inputs, ctx) for k, v in value.items()}
    if isinstance(value, list):
        return [_render_template(v, inputs, ctx) for v in value]
    return value


def _resolve_wait_ms(val: Any) -> int:
    if isinstance(val, list) and len(val) == 2:
        lo, hi = int(val[0]), int(val[1])
        return random.randint(min(lo, hi), max(lo, hi))
    if isinstance(val, (int, float)):
        return max(0, int(val))
    return 650


class WorkflowDslHandler(BaseAppGroupHandler):
    """
    Generic declarative Workflow DSL v1 interpreter.
    Executes uploaded JSON/YAML blueprints and App-recorded compiled workflows with:
      - Template interpolation (`{{input.xxx}}`)
      - Hybrid L1/L2/L3 execution with automatic ESP32 fallback
      - Clipboard/UI-tree/VLM structured output extraction
    """

    def __init__(self, llm_client: ModelClient | None = None) -> None:
        self.llm = llm_client or ModelClient()

    def _get_dsl(self, task: TaskRuntimeContext, group: AppGroupConfig) -> dict[str, Any]:
        dsl = group.handler_config.get("dsl_json") or task.input_payload.get("_dsl_json") or {}
        return dsl if isinstance(dsl, dict) else {}

    async def on_start(
        self,
        task: TaskRuntimeContext,
        group: AppGroupConfig,
    ) -> HandlerDecision:
        dsl = self._get_dsl(task, group)
        steps = list(dsl.get("steps") or [])
        if not steps:
            return HandlerDecision(kind="fail", reason="Workflow DSL contains no executable steps")
        return self._build_step_decision(task, group, dsl, steps, idx=0, collected={})

    async def on_observation(
        self,
        task: TaskRuntimeContext,
        group: AppGroupConfig,
        obs: ObservationEnvelope,
        last_step: RpcExecutionResult,
    ) -> HandlerDecision:
        dsl = self._get_dsl(task, group)
        steps = list(dsl.get("steps") or [])
        state = dict(task.context_state or {})
        idx = int(state.get("dsl_step_idx") or 0)
        collected = dict(state.get("collected") or {})

        # Handle extraction from the just-completed step
        if 0 <= idx < len(steps):
            prev_step = steps[idx]
            op = str(prev_step.get("op") or "").strip().lower()
            save_key = str(prev_step.get("save_to") or prev_step.get("params", {}).get("save_to") or "").strip()
            if save_key.startswith("ctx."):
                save_key = save_key[4:]

            if op == "clipboard_get":
                clip = ""
                if last_step.data and isinstance(last_step.data.get("text"), str):
                    clip = last_step.data["text"].strip()
                elif last_step.steps:
                    for st in reversed(last_step.steps):
                        d = st.get("data") if isinstance(st, dict) else None
                        if isinstance(d, dict) and isinstance(d.get("text"), str) and d["text"].strip():
                            clip = d["text"].strip()
                            break
                collected[save_key or "clipboard_text"] = clip
            elif op == "extract_text":
                texts = [n.text for n in obs.nodes if (n.text or "").strip()]
                collected[save_key or "extracted_texts"] = texts[:40]
            elif op == "vlm_extract":
                prompt = str(
                    _render_template(
                        prev_step.get("params", {}).get("prompt") or "请从当前页面提取任务所需的关键信息，输出 JSON。",
                        task.input_payload,
                        collected,
                    )
                )
                if obs.screenshot_b64 and self.llm.is_configured:
                    with llm_role_scope("fast"):
                        raw = await self.llm.complete_vision(
                            system_prompt="你是手机页面信息提取器，请严格输出合法 JSON 对象。",
                            user_prompt=prompt,
                            screenshot_b64=obs.screenshot_b64,
                            expect_json=True,
                        )
                    collected[save_key or "vlm_result"] = extract_json_object(raw)
                else:
                    collected[save_key or "vlm_result"] = {
                        "pkg": obs.pkg,
                        "activity": obs.activity,
                        "texts": [n.text for n in obs.nodes[:25] if (n.text or "").strip()],
                    }

        next_idx = idx + 1
        if next_idx >= len(steps):
            return HandlerDecision(
                kind="complete",
                output_result={
                    "workflow_name": dsl.get("meta", {}).get("name") or group.name,
                    "steps_executed": len(steps),
                    "final_pkg": obs.pkg,
                    "final_activity": obs.activity,
                    "extracted": collected,
                },
                context_patch={"dsl_step_idx": next_idx, "collected": collected},
                reason=f"Workflow DSL 执行完成（共 {len(steps)} 步）",
            )

        return self._build_step_decision(task, group, dsl, steps, idx=next_idx, collected=collected)

    def _build_step_decision(
        self,
        task: TaskRuntimeContext,
        group: AppGroupConfig,
        dsl: dict[str, Any],
        steps: list[dict[str, Any]],
        *,
        idx: int,
        collected: dict[str, Any],
    ) -> HandlerDecision:
        step = steps[idx]
        op = str(step.get("op") or "wait").strip().lower()
        params = _render_template(dict(step.get("params") or {}), task.input_payload, collected)
        locator = _render_template(dict(step.get("locator") or {}), task.input_payload, collected)
        wait_ms = _resolve_wait_ms(step.get("wait_after_ms"))
        meta = dsl.get("meta") if isinstance(dsl.get("meta"), dict) else {}
        policy = {
            "executor": str(step.get("executor") or meta.get("default_executor") or "auto"),
            "fallback": str(step.get("fallback") or meta.get("fallback") or "esp32"),
            "verify_change": bool(step.get("verify_change", False)),
        }
        need_screenshot = op in ("vlm_extract", "observe") or bool(step.get("capture_screenshot", True))

        if op in ("vlm_extract", "extract_text", "observe"):
            return HandlerDecision(
                kind="observe",
                directive={
                    "include_tree": True,
                    "include_screenshot": need_screenshot,
                    "screenshot_quality": 82,
                    "screenshot_max_dim": 1440,
                },
                context_patch={"dsl_step_idx": idx, "collected": collected},
                reason=str(step.get("name") or f"Step {idx + 1}: {op}"),
            )

        action = self._compile_action(op, params, locator)
        return HandlerDecision(
            kind="batch",
            directive={
                "task_id": task.task_id,
                "stop_on_error": False,
                "return_final_observe": True,
                "include_screenshot": need_screenshot,
                "screenshot_quality": 80,
                "screenshot_max_dim": 1280,
                "policy": policy,
                "steps": [{"action": action, "wait_after_ms": wait_ms}],
            },
            context_patch={"dsl_step_idx": idx, "collected": collected},
            reason=str(step.get("name") or f"Step {idx + 1}: {op}"),
        )

    @staticmethod
    def _compile_action(op: str, params: dict[str, Any], locator: dict[str, Any]) -> dict[str, Any]:
        semantic = locator.get("semantic") if isinstance(locator.get("semantic"), dict) else {}
        coord = locator.get("fallback_coord") if isinstance(locator.get("fallback_coord"), list) else None
        cx = int(coord[0]) if coord and len(coord) >= 2 else int(params.get("x") or 500)
        cy = int(coord[1]) if coord and len(coord) >= 2 else int(params.get("y") or 500)

        if op == "open_app":
            return {"type": "open_app", "pkg": str(params.get("pkg") or params.get("package") or "")}
        if op == "open_uri":
            return {"type": "open_uri", "uri": str(params.get("uri") or "")}
        if op in ("tap", "click", "click_node"):
            if semantic:
                return {"type": "click_node", "selector": semantic, "x": cx, "y": cy}
            return {"type": "tap_coord", "x": cx, "y": cy}
        if op in ("long_click", "long_click_node", "long_press"):
            return {
                "type": "long_click_node",
                "selector": semantic or None,
                "x": cx,
                "y": cy,
                "ms": int(params.get("ms") or 800),
            }
        if op == "set_text":
            act: dict[str, Any] = {
                "type": "set_text",
                "text": str(params.get("text") or ""),
                "clear_first": bool(params.get("clear_first", False)),
                "submit": bool(params.get("submit", False)),
                "x": cx,
                "y": cy,
            }
            if semantic:
                act["selector"] = semantic
            return act
        if op == "swipe":
            return {
                "type": "swipe",
                "x1": int(params.get("x1") or 500),
                "y1": int(params.get("y1") or 750),
                "x2": int(params.get("x2") or 500),
                "y2": int(params.get("y2") or 250),
                "duration_ms": int(params.get("duration_ms") or 420),
            }
        if op in ("back", "home", "wake_screen", "clipboard_get"):
            return {"type": op}
        if op == "clipboard_set":
            return {"type": "clipboard_set", "text": str(params.get("text") or "")}
        return {"type": "wait", "ms": int(params.get("ms") or 1000)}
