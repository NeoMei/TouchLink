from __future__ import annotations

import json
import logging
from typing import Any

from app.core.protocol import ObservationEnvelope, RpcExecutionResult
from app.db.models import ServiceScriptRule, ServiceSubscription, WeChatCsEventLog, utcnow
from app.db.session import db_manager
from app.handlers.base import AppGroupConfig, BaseAppGroupHandler, HandlerDecision, TaskRuntimeContext
from app.handlers.llm_client import ModelClient
from app.services.wechat_cs_engine import generate_official_agent_reply

logger = logging.getLogger("agent_server.handler.wechat_cs")


class WeChatCustomerServiceHandler(BaseAppGroupHandler):
    """
    Official Managed WeChat Customer Service Agent (state-machine handler).
    Stealthily opens the bound WeChat account (primary or clone), inspects unread customer chats,
    matches user-defined customer scripts / action rules (or generates brand-safe replies via
    Official Persona LLM), sends replies via L2/L3 ESP32 physical HID, and logs audit events.
    """

    def __init__(self) -> None:
        self.llm = ModelClient()

    async def on_start(self, task: TaskRuntimeContext, group: AppGroupConfig) -> HandlerDecision:
        return HandlerDecision(
            kind="exec",
            directive={
                "action": {"type": "open_app", "package": "com.tencent.mm"},
                "executor": "intent",
                "fallback": "esp32",
                "humanize": "stealth",
                "return_observe": True,
                "include_screenshot": True,
                "som_overlay": True,
            },
            context_patch={"stage": "check_wechat_home", "handled": []},
            reason="启动微信并进入客服会话列表",
        )

    async def on_observation(
        self,
        task: TaskRuntimeContext,
        group: AppGroupConfig,
        obs: ObservationEnvelope,
        last_step: RpcExecutionResult,
    ) -> HandlerDecision:
        state = dict(task.context_state or {})
        stage = str(state.get("stage") or "check_wechat_home")
        payload = task.input_payload or {}
        clone_slot = str(payload.get("wechat_clone_slot") or "primary")
        dry_run = bool(payload.get("dry_run", False))
        handled: list[dict[str, Any]] = list(state.get("handled") or [])

        # Handle dual-app picker (ColorOS / MIUI) cleanly
        texts = [str(n.text or "") for n in (obs.nodes or []) if n.text]
        if any("微信" in t for t in texts) and any("分身" in t or "双开" in t for t in texts):
            tap_x = 680 if clone_slot == "clone" else 320
            return HandlerDecision(
                kind="exec",
                directive={
                    "action": {"type": "tap", "x": tap_x, "y": 820},
                    "executor": "auto",
                    "fallback": "esp32",
                    "humanize": "stealth",
                    "return_observe": True,
                    "include_screenshot": True,
                },
                context_patch={"stage": "check_wechat_home"},
                reason=f"选择{'双开分身' if clone_slot == 'clone' else '主'}微信账号",
            )

        if stage == "check_wechat_home":
            # Use VLM (if configured & screenshot present) to locate the top unread customer chat
            unread_chat = await self._detect_unread_chat(obs)
            if not unread_chat:
                return HandlerDecision(
                    kind="complete",
                    output_result={
                        "wechat_account": payload.get("wechat_account_name") or "官方客服",
                        "checked_unread_count": 0,
                        "handled_count": len(handled),
                        "items": handled,
                    },
                    reason="当前微信客服会话列表暂无未读客户消息",
                )

            return HandlerDecision(
                kind="exec",
                directive={
                    "action": {"type": "tap", "x": unread_chat["x"], "y": unread_chat["y"]},
                    "executor": "auto",
                    "fallback": "esp32",
                    "humanize": "stealth",
                    "return_observe": True,
                    "include_screenshot": True,
                },
                context_patch={
                    "stage": "read_and_reply",
                    "active_customer": unread_chat.get("customer", "微信客户"),
                    "preview_text": unread_chat.get("preview", ""),
                },
                reason=f"点开未读客户「{unread_chat.get('customer', '微信客户')}」对话窗口",
            )

        if stage == "read_and_reply":
            customer = str(state.get("active_customer") or "微信客户")
            incoming = await self._extract_latest_incoming(obs, fallback_preview=str(state.get("preview_text") or ""))
            sub_id = str(payload.get("subscription_id") or "")
            user_id = str(payload.get("user_id") or "")

            decision: dict[str, Any] = {
                "reply_text": "您好！已收到您的消息，请问有什么可以帮您？",
                "matched_rule_id": "",
                "matched_rule_name": "默认话术",
                "action_type": "reply_text",
                "escalate": False,
            }
            if sub_id:
                async with db_manager.session_factory() as session:
                    from sqlalchemy import select

                    sub = await session.get(ServiceSubscription, sub_id)
                    if sub is not None:
                        rules = list(
                            (
                                await session.execute(
                                    select(ServiceScriptRule)
                                    .where(ServiceScriptRule.subscription_id == sub.id, ServiceScriptRule.enabled.is_(True))
                                    .order_by(ServiceScriptRule.priority.desc())
                                )
                            ).scalars().all()
                        )
                        decision = await generate_official_agent_reply(
                            sub=sub,
                            rules=rules,
                            customer_name=customer,
                            incoming_text=incoming or "您好",
                        )
                        # Record CS reception log & update stats
                        stats = dict(sub.stats_json or {})
                        stats["replies_sent"] = int(stats.get("replies_sent", 0)) + 1
                        if decision.get("matched_rule_id"):
                            stats["rules_matched"] = int(stats.get("rules_matched", 0)) + 1
                            r_obj = await session.get(ServiceScriptRule, decision["matched_rule_id"])
                            if r_obj is not None:
                                r_obj.hit_count = int(r_obj.hit_count or 0) + 1
                        if decision.get("escalate"):
                            stats["escalations"] = int(stats.get("escalations", 0)) + 1
                        sub.stats_json = stats
                        sub.updated_at = utcnow()
                        session.add(
                            WeChatCsEventLog(
                                subscription_id=sub.id,
                                user_id=user_id or sub.user_id,
                                device_id=task.device_id,
                                actor="official_agent",
                                customer_name=customer,
                                incoming_text=incoming,
                                reply_text=str(decision.get("reply_text") or ""),
                                matched_rule_name=str(decision.get("matched_rule_name") or ""),
                                action_taken=str(decision.get("action_type") or "reply_text"),
                                status="escalated" if decision.get("escalate") else "replied",
                            )
                        )
                        await session.commit()

            reply_text = str(decision.get("reply_text") or "").strip()
            handled.append(
                {
                    "customer": customer,
                    "incoming": incoming,
                    "reply": reply_text,
                    "matched_rule": decision.get("matched_rule_name"),
                    "action": decision.get("action_type"),
                    "escalated": bool(decision.get("escalate")),
                    "dry_run": dry_run,
                }
            )

            if dry_run or not reply_text:
                return HandlerDecision(
                    kind="complete",
                    output_result={"handled_count": len(handled), "items": handled},
                    reason="演练模式完成微信客服消息识别与规则匹配",
                )

            return HandlerDecision(
                kind="batch",
                directive={
                    "steps": [
                        {
                            "action": {"type": "set_text", "x": 420, "y": 948, "text": reply_text, "clear_first": False, "submit": False},
                            "executor": "auto",
                            "fallback": "esp32",
                            "humanize": "stealth",
                        },
                        {
                            "action": {"type": "tap", "x": 935, "y": 948},
                            "executor": "auto",
                            "fallback": "esp32",
                            "humanize": "stealth",
                        },
                    ],
                    "return_observe": True,
                    "include_screenshot": True,
                },
                context_patch={"stage": "done", "handled": handled},
                reason=f"已向客户「{customer}」发送客服回复",
            )

        return HandlerDecision(
            kind="complete",
            output_result={
                "wechat_account": payload.get("wechat_account_name") or "官方客服",
                "handled_count": len(handled),
                "items": handled,
            },
            reason=f"微信客服本轮接待完成，共处理 {len(handled)} 位客户",
        )

    async def _detect_unread_chat(self, obs: ObservationEnvelope) -> dict[str, Any] | None:
        if not obs.screenshot_b64 or not self.llm.is_configured:
            return None
        try:
            raw = await self.llm.complete_vision(
                system_prompt=(
                    "你是微信客服视觉助理。检查微信聊天列表截图，找出最靠上的【带红色未读角标】的普通客户私聊（跳过群聊、公众号、服务通知、文件传输助手）。"
                    "如果存在，返回 JSON: {\"found\":true,\"customer\":\"昵称\",\"preview\":\"预览文字\",\"x\":500,\"y\":260}（x,y 为 0..1000 归一化坐标）；否则返回 {\"found\":false}。"
                ),
                user_prompt="请找出最上方需要客服接待的未读客户聊天。",
                screenshot_b64=obs.screenshot_b64,
                expect_json=True,
                temperature=0.1,
            )
            data = json.loads(raw)
            if isinstance(data, dict) and data.get("found"):
                return {
                    "customer": str(data.get("customer") or "微信客户"),
                    "preview": str(data.get("preview") or ""),
                    "x": int(data.get("x", 450)),
                    "y": int(data.get("y", 260)),
                }
        except Exception as exc:
            logger.debug("VLM unread detection skipped: %s", exc)
        return None

    async def _extract_latest_incoming(self, obs: ObservationEnvelope, fallback_preview: str = "") -> str:
        if obs.screenshot_b64 and self.llm.is_configured:
            try:
                raw = await self.llm.complete_vision(
                    system_prompt="读取微信聊天界面中对方（左侧白色气泡）最新发来的消息文本，仅返回 JSON: {\"text\":\"...\"}。",
                    user_prompt="提取客户最新一条消息文本。",
                    screenshot_b64=obs.screenshot_b64,
                    expect_json=True,
                    temperature=0.1,
                )
                data = json.loads(raw)
                if isinstance(data, dict) and str(data.get("text") or "").strip():
                    return str(data["text"]).strip()
            except Exception:
                pass
        return fallback_preview
