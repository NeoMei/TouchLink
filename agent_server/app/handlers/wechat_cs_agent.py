from __future__ import annotations

import logging
from typing import Any

from sqlalchemy import select

from app.core.protocol import ObservationEnvelope, RpcExecutionResult
from app.db.models import (
    ServiceScriptRule,
    ServiceSubscription,
    WeChatCsCustomer,
    WeChatCsEventLog,
    utcnow,
)
from app.db.session import db_manager
from app.handlers.base import AppGroupConfig, BaseAppGroupHandler, HandlerDecision, TaskRuntimeContext
from app.handlers.llm_client import ModelClient, extract_json_object
from app.services.wechat_cs_engine import (
    compute_message_hash,
    execute_rule_side_effects,
    generate_official_agent_reply,
    get_customer_history,
    get_or_create_customer,
    is_duplicate_message,
)
from app.services.wechat_ui_locator import (
    find_back_button,
    find_chat_input_and_send,
    find_dual_app_choice,
    find_search_button,
    find_search_input,
    find_search_result_row,
    find_unread_candidates_from_a11y,
    find_wechat_home_tab,
    is_wechat_home_list,
    verify_chat_title,
)

logger = logging.getLogger("agent_server.handler.wechat_cs")


class WeChatCustomerServiceHandler(BaseAppGroupHandler):
    """
    Official Managed WeChat Customer Service Agent (multi-customer state-machine handler):
    - Smart A11y + VLM UI targeting (dual-app picker, chat verification, input/send locators)
    - Multi-customer loop respecting max_replies per patrol round
    - Multi-turn conversation history + non-text media recognition (image/voice/file/card/quote)
    - Group chat CS support (whitelist + @mention policy)
    - Human takeover muting + anti-duplicate reply protection
    - Full action side effects: escalate_human (mute + alerts), tag_customer, run_blueprint, forward_to_group
    """

    def __init__(self, db_override=None, webhooks=None) -> None:
        self.llm = ModelClient()
        self._db_override = db_override
        self._webhooks = webhooks

    def _session_factory(self):
        return (self._db_override or db_manager).session_factory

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
            context_patch={
                "stage": "check_wechat_home",
                "handled": [],
                "visited_customers": [],
                "pending_forwards": [],
                "back_attempts": 0,
            },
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
        max_replies = max(1, min(10, int(payload.get("max_replies") or 3)))
        handled: list[dict[str, Any]] = list(state.get("handled") or [])
        visited_customers: list[str] = list(state.get("visited_customers") or [])
        pending_forwards: list[dict[str, str]] = list(state.get("pending_forwards") or [])
        back_attempts = int(state.get("back_attempts") or 0)

        # 0. Handle Android dual-app picker cleanly using A11y locator
        dual_tap = find_dual_app_choice(obs, clone_slot=clone_slot)
        if dual_tap is not None:
            return HandlerDecision(
                kind="exec",
                directive={
                    "action": {"type": "tap", "x": dual_tap[0], "y": dual_tap[1]},
                    "executor": "auto",
                    "fallback": "esp32",
                    "humanize": "stealth",
                    "return_observe": True,
                    "include_screenshot": True,
                },
                context_patch={"stage": stage},
                reason=f"选择{'双开分身' if clone_slot == 'clone' else '主'}微信账号",
            )

        # 1. Return-to-home helper stage (after replying, skipping, or forwarding)
        if stage == "return_to_home":
            if is_wechat_home_list(obs) or back_attempts >= 2:
                next_stage = "forward_open_search" if pending_forwards else "check_wechat_home"
                if next_stage == "check_wechat_home" and len(handled) >= max_replies:
                    return self._complete_round(payload, handled, reason=f"已达到本轮最大接待上限 ({max_replies} 位客户)")
                # Fall through directly into next_stage below
                stage = next_stage
                back_attempts = 0
            else:
                back_pos = find_back_button(obs)
                action = (
                    {"type": "tap", "x": back_pos[0], "y": back_pos[1]}
                    if back_pos is not None
                    else {"type": "press_back"}
                )
                return HandlerDecision(
                    kind="exec",
                    directive={
                        "action": action,
                        "executor": "auto",
                        "fallback": "esp32",
                        "humanize": "stealth",
                        "return_observe": True,
                        "include_screenshot": True,
                    },
                    context_patch={
                        "stage": "return_to_home",
                        "back_attempts": back_attempts + 1,
                        "handled": handled,
                        "visited_customers": visited_customers,
                        "pending_forwards": pending_forwards,
                    },
                    reason="返回微信消息列表准备处理下一条",
                )

        # 2. Pending real-device group forwarding pipeline (for `forward_to_group` rules)
        if stage == "forward_open_search":
            if not pending_forwards:
                stage = "check_wechat_home"
            else:
                fwd = pending_forwards[0]
                search_pos = find_search_button(obs)
                return HandlerDecision(
                    kind="exec",
                    directive={
                        "action": {"type": "tap", "x": search_pos[0], "y": search_pos[1]},
                        "executor": "auto",
                        "fallback": "esp32",
                        "humanize": "stealth",
                        "return_observe": True,
                        "include_screenshot": True,
                    },
                    context_patch={
                        "stage": "forward_type_group",
                        "pending_forwards": pending_forwards,
                        "handled": handled,
                        "visited_customers": visited_customers,
                    },
                    reason=f"打开微信搜索以转发线索至内部群「{fwd['target_group']}」",
                )

        if stage == "forward_type_group":
            if not pending_forwards:
                stage = "check_wechat_home"
            else:
                fwd = pending_forwards[0]
                inp_pos = find_search_input(obs)
                return HandlerDecision(
                    kind="exec",
                    directive={
                        "action": {
                            "type": "set_text",
                            "x": inp_pos[0],
                            "y": inp_pos[1],
                            "text": fwd["target_group"],
                            "clear_first": True,
                            "submit": False,
                        },
                        "executor": "auto",
                        "fallback": "esp32",
                        "humanize": "stealth",
                        "return_observe": True,
                        "include_screenshot": True,
                    },
                    context_patch={
                        "stage": "forward_select_group",
                        "pending_forwards": pending_forwards,
                        "handled": handled,
                        "visited_customers": visited_customers,
                    },
                    reason=f"搜索内部群「{fwd['target_group']}」",
                )

        if stage == "forward_select_group":
            if not pending_forwards:
                stage = "check_wechat_home"
            else:
                fwd = pending_forwards[0]
                row = find_search_result_row(obs, fwd["target_group"])
                if row is None:
                    # Fallback tap first search result row if a11y nodes are empty, else skip safely
                    if obs.nodes:
                        pending_forwards.pop(0)
                        return HandlerDecision(
                            kind="exec",
                            directive={
                                "action": {"type": "press_back"},
                                "executor": "auto",
                                "fallback": "esp32",
                                "humanize": "stealth",
                                "return_observe": True,
                                "include_screenshot": True,
                            },
                            context_patch={
                                "stage": "return_to_home",
                                "back_attempts": 0,
                                "pending_forwards": pending_forwards,
                                "handled": handled,
                                "visited_customers": visited_customers,
                            },
                            reason=f"未在搜索结果中找到内部群「{fwd['target_group']}」，跳过转发",
                        )
                    tap_x, tap_y = 420, 235
                else:
                    tap_x, tap_y = row[0], row[1]

                return HandlerDecision(
                    kind="exec",
                    directive={
                        "action": {"type": "tap", "x": tap_x, "y": tap_y},
                        "executor": "auto",
                        "fallback": "esp32",
                        "humanize": "stealth",
                        "return_observe": True,
                        "include_screenshot": True,
                    },
                    context_patch={
                        "stage": "forward_send_summary",
                        "pending_forwards": pending_forwards,
                        "handled": handled,
                        "visited_customers": visited_customers,
                    },
                    reason=f"进入内部群「{fwd['target_group']}」",
                )

        if stage == "forward_send_summary":
            if not pending_forwards:
                stage = "check_wechat_home"
            else:
                fwd = pending_forwards.pop(0)
                input_pos, send_pos = find_chat_input_and_send(obs)
                return HandlerDecision(
                    kind="batch",
                    directive={
                        "steps": [
                            {
                                "action": {
                                    "type": "set_text",
                                    "x": input_pos[0],
                                    "y": input_pos[1],
                                    "text": fwd["summary_text"],
                                    "clear_first": False,
                                    "submit": False,
                                },
                                "executor": "auto",
                                "fallback": "esp32",
                                "humanize": "stealth",
                            },
                            {
                                "action": {"type": "tap", "x": send_pos[0], "y": send_pos[1]},
                                "executor": "auto",
                                "fallback": "esp32",
                                "humanize": "stealth",
                            },
                        ],
                        "return_observe": True,
                        "include_screenshot": True,
                    },
                    context_patch={
                        "stage": "return_to_home",
                        "back_attempts": 0,
                        "pending_forwards": pending_forwards,
                        "handled": handled,
                        "visited_customers": visited_customers,
                    },
                    reason=f"已将线索转发至内部群「{fwd['target_group']}」",
                )

        # 3. Inspect WeChat home chat list for next unread customer/group
        if stage == "check_wechat_home":
            if len(handled) >= max_replies:
                return self._complete_round(payload, handled, reason=f"本轮已处理 {len(handled)} 位客户，达到上限")

            # Ensure we're on the '微信' home tab if bottom tab bar is visible
            home_tab = find_wechat_home_tab(obs)
            if home_tab is not None and not is_wechat_home_list(obs):
                return HandlerDecision(
                    kind="exec",
                    directive={
                        "action": {"type": "tap", "x": home_tab[0], "y": home_tab[1]},
                        "executor": "auto",
                        "fallback": "esp32",
                        "humanize": "stealth",
                        "return_observe": True,
                        "include_screenshot": True,
                    },
                    context_patch={"stage": "check_wechat_home"},
                    reason="切换到微信消息列表标签页",
                )

            sub_id = str(payload.get("subscription_id") or "")
            group_cs_cfg: dict[str, Any] = {}
            takeover_names: set[str] = set()
            if sub_id:
                async with self._session_factory()() as session:
                    sub_obj = await session.get(ServiceSubscription, sub_id)
                    if sub_obj is not None:
                        group_cs_cfg = dict(sub_obj.group_cs_json or {})
                    muted_res = await session.execute(
                        select(WeChatCsCustomer.customer_name).where(
                            WeChatCsCustomer.subscription_id == sub_id,
                            WeChatCsCustomer.human_takeover.is_(True),
                        )
                    )
                    takeover_names = {str(n).strip() for n in muted_res.scalars().all() if str(n).strip()}

            skip_names = set(visited_customers) | takeover_names
            unread_chat = await self._detect_unread_chat(
                obs,
                skip_names=skip_names,
                group_cs_cfg=group_cs_cfg,
            )
            if not unread_chat:
                return self._complete_round(
                    payload,
                    handled,
                    reason="当前微信客服会话列表暂无待处理未读消息" if not handled else f"本轮巡检完成，共接待 {len(handled)} 位客户",
                )

            cname = unread_chat.get("customer", "微信客户")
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
                    "active_customer": cname,
                    "active_is_group": bool(unread_chat.get("is_group", False)),
                    "preview_text": unread_chat.get("preview", ""),
                    "handled": handled,
                    "visited_customers": visited_customers + [cname],
                    "pending_forwards": pending_forwards,
                    "back_attempts": 0,
                },
                reason=f"点开未读{'群聊' if unread_chat.get('is_group') else '客户'}「{cname}」对话窗口",
            )

        # 4. Read chat window, verify title, check mute/duplicate, generate reply, execute side effects
        if stage == "read_and_reply":
            customer_name = str(state.get("active_customer") or "微信客户")
            is_group = bool(state.get("active_is_group", False))

            # Verify we opened the right chat window when top-bar title is readable
            verified, detected_title = verify_chat_title(obs, customer_name)
            if not verified and detected_title:
                logger.warning(
                    "Chat title mismatch: expected=%s detected=%s, aborting reply to prevent mis-send",
                    customer_name,
                    detected_title,
                )
                return HandlerDecision(
                    kind="exec",
                    directive={
                        "action": {"type": "press_back"},
                        "executor": "auto",
                        "fallback": "esp32",
                        "humanize": "stealth",
                        "return_observe": True,
                        "include_screenshot": True,
                    },
                    context_patch={
                        "stage": "return_to_home",
                        "back_attempts": 1,
                        "handled": handled,
                        "visited_customers": visited_customers,
                        "pending_forwards": pending_forwards,
                    },
                    reason=f"顶部标题「{detected_title}」与预期「{customer_name}」不符，防误发已返回列表",
                )

            extracted = await self._extract_latest_incoming(
                obs,
                fallback_preview=str(state.get("preview_text") or ""),
            )
            incoming = extracted["text"]
            msg_type = extracted["msg_type"]
            screen_history = extracted["recent_messages"]
            sub_id = str(payload.get("subscription_id") or "")
            user_id = str(payload.get("user_id") or "")

            decision: dict[str, Any] = {
                "reply_text": "您好！已收到您的消息，请问有什么可以帮您？",
                "matched_rule_id": "",
                "matched_rule_name": "默认话术",
                "action_type": "reply_text",
                "action_params": {},
                "escalate": False,
                "source": "default",
                "reason": "",
            }
            action_detail = ""
            skip_send_reason = ""

            if sub_id:
                async with self._session_factory()() as session:
                    sub = await session.get(ServiceSubscription, sub_id)
                    if sub is not None:
                        cust = await get_or_create_customer(
                            session,
                            sub=sub,
                            customer_name=customer_name,
                            is_group=is_group,
                        )
                        # Guard 1: Human Takeover Mute Check
                        if cust.human_takeover:
                            skip_send_reason = f"客户处于人工接管静默期（{cust.takeover_reason or '人工跟进中'}）"
                            session.add(
                                WeChatCsEventLog(
                                    subscription_id=sub.id,
                                    user_id=user_id or sub.user_id,
                                    device_id=task.device_id,
                                    actor="official_agent",
                                    customer_name=customer_name,
                                    incoming_text=incoming,
                                    reply_text="",
                                    matched_rule_name="人工接管静默",
                                    action_taken="skip",
                                    action_detail=skip_send_reason,
                                    msg_type=msg_type,
                                    is_group=is_group,
                                    status="skipped_takeover",
                                )
                            )
                            await session.commit()
                        # Guard 2: Duplicate Message Protection
                        elif is_duplicate_message(cust, incoming):
                            skip_send_reason = "近期已回复过相同消息，触发防重复回复保护"
                            session.add(
                                WeChatCsEventLog(
                                    subscription_id=sub.id,
                                    user_id=user_id or sub.user_id,
                                    device_id=task.device_id,
                                    actor="official_agent",
                                    customer_name=customer_name,
                                    incoming_text=incoming,
                                    reply_text="",
                                    matched_rule_name="防重复回复保护",
                                    action_taken="skip",
                                    action_detail=skip_send_reason,
                                    msg_type=msg_type,
                                    is_group=is_group,
                                    status="skipped_duplicate",
                                )
                            )
                            await session.commit()
                        else:
                            rules = list(
                                (
                                    await session.execute(
                                        select(ServiceScriptRule)
                                        .where(
                                            ServiceScriptRule.subscription_id == sub.id,
                                            ServiceScriptRule.enabled.is_(True),
                                        )
                                        .order_by(ServiceScriptRule.priority.desc())
                                    )
                                ).scalars().all()
                            )
                            db_history = await get_customer_history(
                                session,
                                subscription_id=sub.id,
                                customer_name=customer_name,
                                limit=6,
                            )
                            merged_history = (db_history + screen_history)[-8:]

                            decision = await generate_official_agent_reply(
                                sub=sub,
                                rules=rules,
                                customer_name=customer_name,
                                incoming_text=incoming or "您好",
                                history=merged_history,
                                msg_type=msg_type,
                                is_group=is_group,
                                llm_client=self.llm,
                            )

                            if decision.get("action_type") == "skip":
                                skip_send_reason = str(decision.get("reason") or "策略跳过")
                            else:
                                side_fx = await execute_rule_side_effects(
                                    session,
                                    sub=sub,
                                    customer=cust,
                                    decision=decision,
                                    incoming_text=incoming,
                                    tenant_id=task.tenant_id,
                                    device_id=task.device_id,
                                    webhooks=self._webhooks,
                                )
                                action_detail = side_fx["detail"]
                                if side_fx.get("forward_instruction") and not dry_run:
                                    pending_forwards.append(side_fx["forward_instruction"])

                                # Update customer session state for dedup & CRM
                                cust.last_incoming_hash = compute_message_hash(customer_name, incoming)
                                cust.last_incoming_text = incoming
                                cust.last_reply_text = str(decision.get("reply_text") or "")
                                cust.last_message_at = utcnow()
                                cust.message_count = int(cust.message_count or 0) + 1
                                cust.updated_at = utcnow()

                                # Update stats & rule hit counter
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
                                        customer_name=customer_name,
                                        incoming_text=incoming,
                                        reply_text=str(decision.get("reply_text") or ""),
                                        matched_rule_name=str(decision.get("matched_rule_name") or ""),
                                        action_taken=str(decision.get("action_type") or "reply_text"),
                                        action_detail=action_detail,
                                        msg_type=msg_type,
                                        is_group=is_group,
                                        status="escalated" if decision.get("escalate") else "replied",
                                    )
                                )
                            await session.commit()

            if skip_send_reason:
                handled.append(
                    {
                        "customer": customer_name,
                        "incoming": incoming,
                        "reply": "",
                        "skipped": True,
                        "reason": skip_send_reason,
                        "dry_run": dry_run,
                    }
                )
                return HandlerDecision(
                    kind="exec",
                    directive={
                        "action": {"type": "press_back"},
                        "executor": "auto",
                        "fallback": "esp32",
                        "humanize": "stealth",
                        "return_observe": True,
                        "include_screenshot": True,
                    },
                    context_patch={
                        "stage": "return_to_home",
                        "back_attempts": 1,
                        "handled": handled,
                        "visited_customers": visited_customers,
                        "pending_forwards": pending_forwards,
                    },
                    reason=f"已跳过「{customer_name}」：{skip_send_reason}",
                )

            reply_text = str(decision.get("reply_text") or "").strip()
            handled.append(
                {
                    "customer": customer_name,
                    "is_group": is_group,
                    "msg_type": msg_type,
                    "incoming": incoming,
                    "reply": reply_text,
                    "matched_rule": decision.get("matched_rule_name"),
                    "action": decision.get("action_type"),
                    "action_detail": action_detail,
                    "escalated": bool(decision.get("escalate")),
                    "dry_run": dry_run,
                }
            )

            if dry_run or not reply_text:
                if len(handled) >= max_replies:
                    return self._complete_round(payload, handled, reason="演练模式完成微信客服消息识别与规则匹配")
                return HandlerDecision(
                    kind="exec",
                    directive={
                        "action": {"type": "press_back"},
                        "executor": "auto",
                        "fallback": "esp32",
                        "humanize": "stealth",
                        "return_observe": True,
                        "include_screenshot": True,
                    },
                    context_patch={
                        "stage": "return_to_home",
                        "back_attempts": 1,
                        "handled": handled,
                        "visited_customers": visited_customers,
                        "pending_forwards": pending_forwards,
                    },
                    reason=f"演练模式完成「{customer_name}」匹配，返回列表继续检查",
                )

            input_pos, send_pos = find_chat_input_and_send(obs)
            next_after_send = "return_to_home" if (len(handled) < max_replies or pending_forwards) else "done"
            return HandlerDecision(
                kind="batch",
                directive={
                    "steps": [
                        {
                            "action": {
                                "type": "set_text",
                                "x": input_pos[0],
                                "y": input_pos[1],
                                "text": reply_text,
                                "clear_first": False,
                                "submit": False,
                            },
                            "executor": "auto",
                            "fallback": "esp32",
                            "humanize": "stealth",
                        },
                        {
                            "action": {"type": "tap", "x": send_pos[0], "y": send_pos[1]},
                            "executor": "auto",
                            "fallback": "esp32",
                            "humanize": "stealth",
                        },
                    ],
                    "return_observe": True,
                    "include_screenshot": True,
                },
                context_patch={
                    "stage": next_after_send,
                    "back_attempts": 0,
                    "handled": handled,
                    "visited_customers": visited_customers,
                    "pending_forwards": pending_forwards,
                },
                reason=f"已向{'群聊' if is_group else '客户'}「{customer_name}」发送客服回复",
            )

        return self._complete_round(payload, handled, reason=f"微信客服本轮接待完成，共处理 {len(handled)} 位客户")

    def _complete_round(
        self,
        payload: dict[str, Any],
        handled: list[dict[str, Any]],
        *,
        reason: str,
    ) -> HandlerDecision:
        return HandlerDecision(
            kind="complete",
            output_result={
                "wechat_account": payload.get("wechat_account_name") or "官方客服",
                "handled_count": len(handled),
                "items": handled,
            },
            reason=reason,
        )

    async def _detect_unread_chat(
        self,
        obs: ObservationEnvelope,
        *,
        skip_names: set[str],
        group_cs_cfg: dict[str, Any],
    ) -> dict[str, Any] | None:
        # 1. Primary path: VLM visual detection on screenshot
        if obs.screenshot_b64 and self.llm.is_configured:
            group_enabled = bool(group_cs_cfg.get("enabled"))
            whitelist = [str(g).strip() for g in (group_cs_cfg.get("whitelist_groups") or []) if str(g).strip()]
            skip_hint = f"需要跳过的会话（已处理或人工接管中）：{', '.join(sorted(skip_names))}" if skip_names else "无需要跳过的客户"
            if group_enabled:
                wl_desc = f"白名单群聊（{', '.join(whitelist)}）" if whitelist else "带有 [有人@我] 提示的群聊"
                scope_rule = f"同时识别普通客户私聊以及 {wl_desc}（仍跳过公众号、服务通知、微信支付、文件传输助手）。"
            else:
                scope_rule = "只识别普通客户私聊（跳过群聊、公众号、服务通知、微信支付、文件传输助手）。"

            try:
                raw = await self.llm.complete_vision(
                    system_prompt=(
                        f"你是微信客服视觉助理。检查微信聊天列表截图，找出最靠上的【带红色未读角标】会话。{scope_rule}\n"
                        f"{skip_hint}。\n"
                        "如果存在，仅返回 JSON: "
                        "{\"found\":true,\"customer\":\"昵称或群名\",\"preview\":\"预览文字\",\"is_group\":false,\"x\":500,\"y\":260}"
                        "（x,y 为 0..1000 归一化坐标）；否则返回 {\"found\":false}。"
                    ),
                    user_prompt="请找出最上方需要客服接待且不在跳过列表中的未读会话。",
                    screenshot_b64=obs.screenshot_b64,
                    expect_json=True,
                    temperature=0.1,
                )
                data = extract_json_object(raw)
                if isinstance(data, dict) and data.get("found"):
                    cname = str(data.get("customer") or "微信客户").strip()
                    if cname and cname not in skip_names:
                        return {
                            "customer": cname,
                            "preview": str(data.get("preview") or ""),
                            "is_group": bool(data.get("is_group", False)),
                            "x": max(120, min(880, int(data.get("x", 450)))),
                            "y": max(120, min(880, int(data.get("y", 260)))),
                        }
            except Exception as exc:
                logger.debug("VLM unread detection skipped: %s", exc)

        # 2. Fallback path: A11y node heuristic when VLM/screenshot unavailable
        candidates = find_unread_candidates_from_a11y(obs, ignore_names=skip_names)
        if candidates:
            return candidates[0]
        return None

    async def _extract_latest_incoming(
        self,
        obs: ObservationEnvelope,
        fallback_preview: str = "",
    ) -> dict[str, Any]:
        """
        Extracts structured incoming customer message + visible multi-turn chat history + media type
        (text | image | voice | file | miniprogram | card | quote).
        """
        if obs.screenshot_b64 and self.llm.is_configured:
            try:
                raw = await self.llm.complete_vision(
                    system_prompt=(
                        "你是微信聊天界面视觉解析器。读取当前对话中对方（左侧气泡）最新发来的消息，以及屏幕上可见的最近 2~6 条历史对话。\n"
                        "若对方发的是图片/截图，请用简短中文概括图片关键内容（如订单号、商品、报错信息）放在 text 里，msg_type='image'；\n"
                        "若为语音且下方有转文字则提取转文字，否则写'[语音]'，msg_type='voice'；\n"
                        "若为文件/小程序/商品卡片/引用回复，提取完整标题与正文并标明对应 msg_type。\n"
                        "仅返回 JSON：\n"
                        "{\"text\":\"客户最新消息或媒体内容摘要\",\"msg_type\":\"text|image|voice|file|miniprogram|card|quote\","
                        "\"recent_messages\":[{\"role\":\"user|assistant\",\"content\":\"...\"}]}"
                    ),
                    user_prompt="提取对方最新消息、媒体类型以及屏幕内可见上下文。",
                    screenshot_b64=obs.screenshot_b64,
                    expect_json=True,
                    temperature=0.1,
                )
                data = extract_json_object(raw)
                if isinstance(data, dict) and str(data.get("text") or "").strip():
                    mtype = str(data.get("msg_type") or "text").strip().lower()
                    if mtype not in ("text", "image", "voice", "file", "miniprogram", "card", "quote"):
                        mtype = "text"
                    recent_raw = data.get("recent_messages")
                    recent: list[dict[str, str]] = []
                    if isinstance(recent_raw, list):
                        for item in recent_raw[-6:]:
                            if isinstance(item, dict) and str(item.get("content") or "").strip():
                                role = "assistant" if str(item.get("role")) == "assistant" else "user"
                                recent.append({"role": role, "content": str(item["content"]).strip()})
                    return {
                        "text": str(data["text"]).strip(),
                        "msg_type": mtype,
                        "recent_messages": recent,
                    }
            except Exception as exc:
                logger.debug("VLM chat detail extraction skipped: %s", exc)

        # Fallback: infer media type from preview text if possible
        txt = (fallback_preview or "").strip()
        mtype = "text"
        if "[图片]" in txt:
            mtype = "image"
        elif "[语音]" in txt:
            mtype = "voice"
        elif "[文件]" in txt:
            mtype = "file"
        elif "[小程序]" in txt:
            mtype = "miniprogram"
        elif "[链接]" in txt or "[名片]" in txt:
            mtype = "card"
        return {"text": txt, "msg_type": mtype, "recent_messages": []}
