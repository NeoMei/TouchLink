from __future__ import annotations

import hashlib
import json
import logging
import re
from datetime import datetime, timedelta, timezone
from email.message import EmailMessage
from pathlib import Path
from typing import Any
from zoneinfo import ZoneInfo

import aiosmtplib
from sqlalchemy import func, select
from sqlalchemy.ext.asyncio import AsyncSession

from app.callbacks.webhook import WebhookDispatcher
from app.config import settings
from app.core.security import generate_token, hash_secret
from app.db.models import (
    AppGroup,
    Device,
    ServiceScriptRule,
    ServiceSubscription,
    Task,
    TaskBlueprint,
    User,
    WeChatCsCustomer,
    WeChatCsEventLog,
    new_id,
    utcnow,
)
from app.handlers.llm_client import ModelClient, extract_json_object, llm_role_scope

logger = logging.getLogger("agent_server.wechat_cs_engine")

DEFAULT_WECHAT_CS_RULES: list[dict[str, Any]] = [
    {
        "rule_type": "faq_script",
        "name": "价格与套餐咨询",
        "trigger_keywords": ["多少钱", "价格", "报价", "怎么买", "收费", "套餐"],
        "match_mode": "any_keyword",
        "reply_template": "您好！目前我们支持按量算力包与月度订阅两种方式，官方 ESP32-S3 执行器标准版 ¥199 顺丰包邮（含背面一扫双连二维码）。请问您主要想用于个人自动化还是团队客服/巡检呢？我为您推荐最划算的方案~",
        "action_type": "reply_text",
        "action_params_json": {},
        "priority": 30,
    },
    {
        "rule_type": "faq_script",
        "name": "免 Root 与安全防风控说明",
        "trigger_keywords": ["需要root", "封号", "风控", "安全吗", "原理", "硬件"],
        "match_mode": "any_keyword",
        "reply_template": "放心，灵指采用标准 Android 无障碍感知 + ESP32-S3 蓝牙物理级 HID 触控，完全免 Root、免长期插 USB 数据线，以真实物理手指和弧线滑动操作，稳定且不修改微信客户端。",
        "action_type": "reply_text",
        "action_params_json": {},
        "priority": 25,
    },
    {
        "rule_type": "action_rule",
        "name": "售后退款与投诉自动转人工",
        "trigger_keywords": ["投诉", "退款", "退货", "人工客服", "找人工", "开发票"],
        "match_mode": "any_keyword",
        "reply_template": "非常理解您的诉求，我已第一时间为您登记并通知专属人工客服同事接入跟进，请稍等片刻~",
        "action_type": "escalate_human",
        "action_params_json": {"notify_channel": "console_and_email"},
        "priority": 100,
    },
    {
        "rule_type": "action_rule",
        "name": "大客户/批量采购转发内部群",
        "trigger_keywords": ["批量", "代理", "私有部署", "OEM", "定制", "10台", "50台"],
        "match_mode": "any_keyword",
        "reply_template": "收到！批量采购与定制需求我们支持专属商务报价与硬件预烧定制，已同步给商务团队，马上与您对接。",
        "action_type": "forward_to_group",
        "action_params_json": {"target_group": "商务对接群"},
        "priority": 60,
    },
]


def _as_utc(dt: datetime | None) -> datetime | None:
    if dt is None:
        return None
    if dt.tzinfo is None:
        return dt.replace(tzinfo=timezone.utc)
    return dt


def compute_message_hash(customer_name: str, incoming_text: str) -> str:
    norm_c = (customer_name or "").strip().lower()
    norm_t = " ".join((incoming_text or "").strip().lower().split())
    return hashlib.sha256(f"{norm_c}::{norm_t}".encode("utf-8")).hexdigest()[:24]


def is_within_working_hours(
    working_hours: dict[str, Any] | None,
    *,
    now: datetime | None = None,
) -> tuple[bool, str]:
    """
    Evaluates working_hours_json = {"enabled": bool, "start": "09:00", "end": "21:00", "off_hours_reply": str, "timezone": "Asia/Shanghai"}.
    Returns (in_working_hours, off_hours_reply).
    """
    cfg = working_hours or {}
    if not cfg.get("enabled"):
        return True, ""

    tz_name = str(cfg.get("timezone") or "Asia/Shanghai").strip() or "Asia/Shanghai"
    try:
        tz = ZoneInfo(tz_name)
    except Exception:
        tz = ZoneInfo("Asia/Shanghai")

    cur = _as_utc(now) or utcnow()
    local_dt = cur.astimezone(tz)
    cur_mins = local_dt.hour * 60 + local_dt.minute

    def _parse_hhmm(val: Any, default_mins: int) -> int:
        s = str(val or "").strip()
        parts = s.split(":")
        if len(parts) != 2:
            return default_mins
        try:
            h, m = int(parts[0]), int(parts[1])
            if 0 <= h <= 23 and 0 <= m <= 59:
                return h * 60 + m
        except Exception:
            pass
        return default_mins

    start_mins = _parse_hhmm(cfg.get("start"), 9 * 60)
    end_mins = _parse_hhmm(cfg.get("end"), 21 * 60)
    off_reply = str(
        cfg.get("off_hours_reply")
        or "您好，当前为非工作时间，我们已记录您的问题，工作时间第一时间为您处理。"
    ).strip()

    if start_mins <= end_mins:
        in_window = start_mins <= cur_mins <= end_mins
    else:
        # Overnight window (e.g. 22:00 -> 08:00)
        in_window = cur_mins >= start_mins or cur_mins <= end_mins
    return in_window, off_reply


def should_reply_to_group(
    *,
    group_cs: dict[str, Any] | None,
    group_name: str,
    incoming_text: str,
    wechat_account_name: str = "",
) -> tuple[bool, str]:
    """Determines whether a group chat message is eligible for CS auto-reply."""
    cfg = group_cs or {}
    if not cfg.get("enabled"):
        return False, "未开启群聊客服模式"

    whitelist = [str(x).strip().lower() for x in (cfg.get("whitelist_groups") or []) if str(x).strip()]
    g_low = (group_name or "").strip().lower()
    if whitelist and not any(w == g_low or w in g_low for w in whitelist):
        return False, f"群聊「{group_name}」不在白名单内"

    if cfg.get("reply_on_mention_only", True):
        mention_names = [str(x).strip() for x in (cfg.get("bot_mention_names") or []) if str(x).strip()]
        if wechat_account_name.strip():
            mention_names.append(wechat_account_name.strip())
        text = incoming_text or ""
        mentioned = any(f"@{nm}" in text or f"＠{nm}" in text for nm in mention_names)
        if not mentioned and "@我" not in text and "有人@我" not in text:
            return False, "群聊消息未 @客服账号，按策略保持静默"

    return True, "命中群聊客服白名单与触发策略"


def match_customer_message(
    *,
    message: str,
    rules: list[ServiceScriptRule],
    escalation_keywords: list[str],
) -> dict[str, Any]:
    """Deterministic priority rule matcher (any_keyword / all_keywords) + escalation guardrail."""
    text = (message or "").strip()
    lower = text.lower()

    # 1. Evaluate enabled deterministic keyword rules ordered by priority DESC
    ordered = sorted((r for r in rules if r.enabled), key=lambda x: (-int(x.priority or 0), x.created_at or utcnow()))
    for rule in ordered:
        if rule.match_mode == "intent_llm":
            continue
        kws = [str(k).strip().lower() for k in (rule.trigger_keywords or []) if str(k).strip()]
        if not kws:
            continue
        if rule.match_mode == "all_keywords":
            matched = all(kw in lower for kw in kws)
        else:
            matched = any(kw in lower for kw in kws)
        if matched:
            return {
                "matched": True,
                "escalate": rule.action_type == "escalate_human",
                "rule": rule,
                "rule_id": rule.id,
                "rule_name": rule.name,
                "rule_type": rule.rule_type,
                "action_type": rule.action_type,
                "action_params": rule.action_params_json or {},
                "reply_text": rule.reply_template,
                "reason": f"命中规则「{rule.name}」({rule.match_mode})",
            }

    # 2. Check global escalation guardrails
    for kw in escalation_keywords or []:
        k = str(kw).strip().lower()
        if k and k in lower:
            return {
                "matched": False,
                "escalate": True,
                "rule": None,
                "rule_id": "",
                "rule_name": "敏感词转人工保护",
                "rule_type": "guardrail",
                "action_type": "escalate_human",
                "action_params": {"keyword": kw},
                "reply_text": "您的问题涉及专属售后/人工核验，已为您转交人工客服第一时间处理，请稍候~",
                "reason": f"命中转人工敏感词「{kw}」",
            }

    return {
        "matched": False,
        "escalate": False,
        "rule": None,
        "rule_id": "",
        "rule_name": "",
        "rule_type": "",
        "action_type": "llm_reply",
        "action_params": {},
        "reply_text": "",
        "reason": "未命中固定关键词规则，将由官方客服 Agent 结合人设与话术库智能生成回复",
    }


async def match_intent_llm_rule(
    *,
    message: str,
    rules: list[ServiceScriptRule],
    llm: ModelClient | None = None,
) -> dict[str, Any] | None:
    """Semantic intent classifier for enabled rules with match_mode == 'intent_llm'."""
    intent_rules = sorted(
        (r for r in rules if r.enabled and r.match_mode == "intent_llm"),
        key=lambda x: (-int(x.priority or 0), x.created_at or utcnow()),
    )
    if not intent_rules:
        return None

    client = llm or ModelClient()
    owns_client = llm is None
    if not client.is_configured:
        return None

    candidates = [
        {
            "rule_id": r.id,
            "name": r.name,
            "hints": r.trigger_keywords or [],
            "action_type": r.action_type,
            "reply_preview": (r.reply_template or "")[:120],
        }
        for r in intent_rules[:20]
    ]
    sys_prompt = (
        "你是微信客服意图路由器。根据客户消息，判断是否明确匹配下列候选语义规则中的某一条。\n"
        "仅返回合法 JSON：{\"matched\": true/false, \"rule_id\": \"...\", \"confidence\": 0.0~1.0, \"reason\": \"简短理由\"}。\n"
        "只有当语义高度符合（confidence >= 0.72）时才返回 matched=true，否则返回 matched=false。"
    )
    user_prompt = (
        f"客户消息：{message}\n\n候选语义规则：\n{json.dumps(candidates, ensure_ascii=False)}"
    )
    try:
        with llm_role_scope("fast"):
            raw = await client.complete_text(
                system_prompt=sys_prompt,
                user_prompt=user_prompt,
                expect_json=True,
                temperature=0.1,
            )
        parsed = extract_json_object(raw)
        if parsed.get("matched") and float(parsed.get("confidence") or 0) >= 0.72:
            rid = str(parsed.get("rule_id") or "").strip()
            for r in intent_rules:
                if r.id == rid:
                    return {
                        "matched": True,
                        "escalate": r.action_type == "escalate_human",
                        "rule": r,
                        "rule_id": r.id,
                        "rule_name": r.name,
                        "rule_type": r.rule_type,
                        "action_type": r.action_type,
                        "action_params": r.action_params_json or {},
                        "reply_text": r.reply_template,
                        "reason": f"AI 语义意图命中规则「{r.name}」：{parsed.get('reason') or ''}".strip("："),
                    }
    except Exception as exc:
        logger.debug("intent_llm match skipped: %s", exc)
    finally:
        if owns_client:
            await client.close()
    return None


async def generate_official_agent_reply(
    *,
    sub: ServiceSubscription,
    rules: list[ServiceScriptRule],
    customer_name: str,
    incoming_text: str,
    history: list[dict[str, str]] | None = None,
    msg_type: str = "text",
    is_group: bool = False,
    now: datetime | None = None,
    llm_client: ModelClient | None = None,
) -> dict[str, Any]:
    """
    Full decision pipeline:
    1. Group chat policy check (if is_group)
    2. Deterministic keyword rule + escalation guardrail
    3. Off-hours automatic reply check (working_hours_json)
    4. Semantic intent_llm rule matching
    5. Non-text untranscribed voice polite prompt
    6. Official Persona LLM reply with multi-turn history & FAQ grounding
    7. Greeting fallback
    """
    if is_group:
        allowed, grp_reason = should_reply_to_group(
            group_cs=sub.group_cs_json,
            group_name=customer_name,
            incoming_text=incoming_text,
            wechat_account_name=sub.wechat_account_name,
        )
        if not allowed:
            return {
                "reply_text": "",
                "matched_rule_id": "",
                "matched_rule_name": "群聊静默策略",
                "action_type": "skip",
                "action_params": {},
                "escalate": False,
                "source": "group_filtered",
                "reason": grp_reason,
            }

    # 1. Deterministic keyword match & escalation guardrail (always runs even off-hours so urgent escalations are logged)
    hit = match_customer_message(
        message=incoming_text,
        rules=rules,
        escalation_keywords=sub.escalation_keywords or [],
    )
    if hit["matched"] or hit["escalate"]:
        return {
            "reply_text": hit["reply_text"],
            "matched_rule_id": hit["rule_id"],
            "matched_rule_name": hit["rule_name"],
            "action_type": hit["action_type"],
            "action_params": hit["action_params"],
            "escalate": hit["escalate"],
            "source": "rule" if hit["matched"] else "guardrail",
            "reason": hit["reason"],
        }

    # 2. Working hours check
    in_hours, off_reply = is_within_working_hours(sub.working_hours_json, now=now)
    if not in_hours:
        return {
            "reply_text": off_reply,
            "matched_rule_id": "",
            "matched_rule_name": "非工作时间自动值守",
            "action_type": "reply_text",
            "action_params": {},
            "escalate": False,
            "source": "off_hours",
            "reason": "当前处于非工作时间，已使用值守留言回复",
        }

    # 3. Semantic intent_llm rules
    llm = llm_client or ModelClient()
    owns_llm = llm_client is None
    try:
        intent_hit = await match_intent_llm_rule(message=incoming_text, rules=rules, llm=llm)
        if intent_hit is not None:
            return {
                "reply_text": intent_hit["reply_text"],
                "matched_rule_id": intent_hit["rule_id"],
                "matched_rule_name": intent_hit["rule_name"],
                "action_type": intent_hit["action_type"],
                "action_params": intent_hit["action_params"],
                "escalate": intent_hit["escalate"],
                "source": "intent_llm",
                "reason": intent_hit["reason"],
            }

        # 4. Untranscribed voice message gentle guidance
        if msg_type == "voice" and (not incoming_text or incoming_text.strip() in ("[语音]", "语音")):
            return {
                "reply_text": "您好，收到您的语音消息~ 方便打字简单描述一下您的需求吗？我马上为您精准解答！",
                "matched_rule_id": "",
                "matched_rule_name": "语音消息引导转文字",
                "action_type": "reply_text",
                "action_params": {},
                "escalate": False,
                "source": "media_guidance",
                "reason": "检测到未转文字的语音消息，礼貌引导客户文字描述",
            }

        # 5. Build grounded FAQ context + multi-turn history for official LLM agent
        faq_lines = []
        for r in rules:
            if r.enabled and r.reply_template:
                kws = "、".join(r.trigger_keywords or [])
                faq_lines.append(f"- [{r.name}] 关键词({kws}): {r.reply_template}")
        faq_block = "\n".join(faq_lines[:20]) or "（暂无自定义话术，请按客服人设礼貌回应）"

        media_hint = ""
        if msg_type and msg_type != "text":
            media_hint = f"\n注意：客户发来的是【{msg_type}】类型富媒体消息，括号内容为视觉识别或卡片摘要，请自然衔接回应。"

        sys_prompt = (
            f"{sub.agent_persona}\n\n"
            f"当前微信客服账号：{sub.wechat_account_name or '官方客服'}\n"
            f"参考企业话术库：\n{faq_block}"
            f"{media_hint}\n\n"
            "请直接输出发送给微信客户的自然中文回复（不超过 120 字，不要输出 JSON 或解释说明）。"
        )
        user_msg = f"客户「{customer_name or '微信客户'}」发来消息：{incoming_text}"
        if history:
            hist_txt = "\n".join(
                f"{'客户' if h.get('role') == 'user' else '客服'}: {h.get('content', '')}"
                for h in history[-8:]
                if h.get("content")
            )
            if hist_txt:
                user_msg = f"近期历史对话：\n{hist_txt}\n\n客户最新消息：{incoming_text}"

        if llm.is_configured:
            try:
                with llm_role_scope("planner"):
                    ans = await llm.complete_text(
                        system_prompt=sys_prompt,
                        user_prompt=user_msg,
                        expect_json=False,
                        temperature=0.3,
                    )
                cleaned = (ans or "").strip()
                if cleaned:
                    return {
                        "reply_text": cleaned,
                        "matched_rule_id": "",
                        "matched_rule_name": "官方客服 Agent 智能回复",
                        "action_type": "reply_text",
                        "action_params": {},
                        "escalate": False,
                        "source": "official_llm",
                        "reason": "由官方托管 Agent 结合多轮上下文、人设与话术库实时生成",
                    }
            except Exception as exc:
                logger.debug("Official LLM reply fallback: %s", exc)
    finally:
        if owns_llm:
            await llm.close()

    fallback = sub.greeting_text or "您好，已收到您的消息！请问您具体想了解哪方面的问题，我马上为您解答。"
    return {
        "reply_text": fallback,
        "matched_rule_id": "",
        "matched_rule_name": "默认欢迎语兜底",
        "action_type": "reply_text",
        "action_params": {},
        "escalate": False,
        "source": "greeting_fallback",
        "reason": "未命中关键词且云端模型暂未响应，使用默认欢迎语回复",
    }


# ==================== Customer CRM State, History & Anti-Duplicate ====================


_WECHAT_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_-]{3,63}$")
_WECHAT_ID_PLACEHOLDERS = {
    "none",
    "null",
    "na",
    "n/a",
    "unknown",
    "undefined",
    "unset",
    "empty",
    "default",
}


class AmbiguousCustomerError(ValueError):
    pass


class CustomerIdentityConflictError(ValueError):
    pass


def is_valid_wechat_id(raw: str) -> bool:
    clean = (raw or "").strip()
    if (
        not clean
        or "*" in clean
        or "..." in clean
        or "…" in clean
        or clean.endswith(("_", "-"))
        or clean.lower() in _WECHAT_ID_PLACEHOLDERS
    ):
        return False
    return bool(_WECHAT_ID_RE.fullmatch(clean))


def parse_customer_ref(customer_ref: str) -> str:
    raw = (customer_ref or "").strip()
    if not raw:
        return ""
    if not raw.startswith("stable:"):
        raise CustomerIdentityConflictError("INVALID_CUSTOMER_REF: customer_ref 必须以 stable: 开头并携带完整微信号")
    stable_id = raw[len("stable:"):].strip()
    if not is_valid_wechat_id(stable_id):
        raise CustomerIdentityConflictError("INVALID_CUSTOMER_REF: customer_ref 中的微信号无效")
    return stable_id


async def get_or_create_customer(
    session: AsyncSession,
    *,
    sub: ServiceSubscription,
    customer_name: str = "",
    customer_id: str = "",
    stable_contact_id: str = "",
    customer_ref: str = "",
    is_group: bool = False,
    allow_create: bool = True,
    verified_stable_contact: bool = False,
) -> WeChatCsCustomer:
    ref_stable = parse_customer_ref(customer_ref)
    target_stable = (stable_contact_id or "").strip()
    if ref_stable:
        if target_stable and target_stable != ref_stable:
            raise CustomerIdentityConflictError("CUSTOMER_REF_MISMATCH: customer_ref 与 stable_contact_id 不一致")
        target_stable = ref_stable
    cname = (customer_name or "").strip()
    cid = (customer_id or "").strip()
    if cid:
        cust = await session.get(WeChatCsCustomer, cid)
        if cust is not None and cust.subscription_id == sub.id:
            existing_stable = (cust.stable_contact_id or "").strip()
            if target_stable and existing_stable and existing_stable != target_stable:
                raise CustomerIdentityConflictError("STABLE_CONTACT_CONFLICT: 客户稳定微信号冲突，禁止覆盖")
            if cname and not verified_stable_contact and cust.customer_name.strip().lower() != cname.lower():
                raise CustomerIdentityConflictError("CUSTOMER_TARGET_MISMATCH: 目标客户名称与指定记录不符")
            if is_group and not cust.is_group:
                cust.is_group = True
            return cust
        if not allow_create:
            raise LookupError("CUSTOMER_NOT_FOUND")
    if target_stable:
        rows = list(
            (
                await session.execute(
                    select(WeChatCsCustomer).where(
                        WeChatCsCustomer.subscription_id == sub.id,
                        WeChatCsCustomer.stable_contact_id == target_stable,
                    )
                )
            ).scalars().all()
        )
        if len(rows) > 1:
            raise AmbiguousCustomerError(f"AMBIGUOUS_CUSTOMER: 存在多条微信号为 {target_stable} 的客户记录")
        if len(rows) == 1:
            cust = rows[0]
            if cname:
                if verified_stable_contact:
                    cust.customer_name = cname
                elif cust.customer_name.strip().lower() != cname.lower():
                    raise CustomerIdentityConflictError(
                        f"CUSTOMER_TARGET_MISMATCH: 目标名称「{cname}」与微信号 {target_stable} 已核实客户「{cust.customer_name}」不符"
                    )
            if is_group and not cust.is_group:
                cust.is_group = True
            return cust
        if not allow_create:
            raise LookupError("CUSTOMER_NOT_FOUND")
        eff_cname = cname or target_stable
        if cname:
            same_name_rows = list(
                (
                    await session.execute(
                        select(WeChatCsCustomer).where(
                            WeChatCsCustomer.subscription_id == sub.id,
                            func.lower(WeChatCsCustomer.customer_name) == cname.lower(),
                        )
                    )
                ).scalars().all()
            )
            if len(same_name_rows) == 1:
                cand = same_name_rows[0]
                if not (cand.stable_contact_id or "").strip() and not cand.stable_contact_verified and verified_stable_contact:
                    cand.customer_name = eff_cname
                    cand.stable_contact_id = target_stable
                    cand.stable_contact_verified = True
                    cand.stable_contact_binding_version = int(getattr(sub, "binding_version", 1) or 1)
                    cand.customer_key = f"wxid:{target_stable}"
                    if is_group and not cand.is_group:
                        cand.is_group = True
                    await session.flush()
                    return cand
        cur_bv = int(getattr(sub, "binding_version", 1) or 1)
        cust = WeChatCsCustomer(
            subscription_id=sub.id,
            user_id=sub.user_id,
            customer_name=eff_cname,
            customer_key=f"wxid:{target_stable}" if verified_stable_contact else "",
            stable_contact_id=target_stable if verified_stable_contact else "",
            stable_contact_verified=bool(verified_stable_contact),
            stable_contact_binding_version=cur_bv if verified_stable_contact else 0,
            is_group=bool(is_group),
            tags_json=[],
            human_takeover=False,
        )
        session.add(cust)
        await session.flush()
        return cust
    eff_cname = cname or ("微信客户" if allow_create else "")
    if not eff_cname:
        raise ValueError("CUSTOMER_NAME_REQUIRED: 缺少客户名称或 customer_ref")
    matches = list(
        (
            await session.execute(
                select(WeChatCsCustomer).where(
                    WeChatCsCustomer.subscription_id == sub.id,
                    func.lower(WeChatCsCustomer.customer_name) == eff_cname.lower(),
                )
            )
        ).scalars().all()
    )
    if len(matches) > 1:
        raise AmbiguousCustomerError(
            f"AMBIGUOUS_CUSTOMER: 存在 {len(matches)} 位同名客户「{eff_cname}」，禁止按昵称匹配，请使用 customer_ref='stable:'+微信号"
        )
    if len(matches) == 1:
        cust = matches[0]
        if is_group and not cust.is_group:
            cust.is_group = True
        return cust
    if not allow_create:
        raise LookupError("CUSTOMER_NOT_FOUND")
    cust = WeChatCsCustomer(
        subscription_id=sub.id,
        user_id=sub.user_id,
        customer_name=eff_cname,
        is_group=bool(is_group),
        tags_json=[],
        human_takeover=False,
    )
    session.add(cust)
    await session.flush()
    return cust


def is_duplicate_message(
    customer: WeChatCsCustomer,
    incoming_text: str,
    *,
    cooldown_sec: int = 600,
    now: datetime | None = None,
) -> bool:
    """Returns True if we already replied to the exact same normalized message recently."""
    if not incoming_text.strip() or not customer.last_incoming_hash or not customer.last_reply_text:
        return False
    h = compute_message_hash(customer.customer_name, incoming_text)
    if h != customer.last_incoming_hash:
        return False
    last_at = _as_utc(customer.last_message_at)
    cur = _as_utc(now) or utcnow()
    if last_at is None:
        return True
    return (cur - last_at).total_seconds() <= cooldown_sec


def apply_customer_tags(customer: WeChatCsCustomer, tags: list[str]) -> list[str]:
    existing = [str(t).strip() for t in (customer.tags_json or []) if str(t).strip()]
    for t in tags:
        clean = str(t).strip()
        if clean and clean not in existing:
            existing.append(clean)
    customer.tags_json = existing
    customer.updated_at = utcnow()
    return existing


_RE_PHONE = re.compile(r"(?<!\d)(1[3-9]\d)\d{4}(\d{4})(?!\d)")
_RE_ID_CARD = re.compile(r"(?<!\d)(\d{6})\d{8}(\d{3}[\dXx])(?!\d)")
_RE_LONG_DIGITS = re.compile(r"(?<!\d)(\d{4})\d{4,11}(\d{4})(?!\d)")
_RE_EMAIL = re.compile(r"([A-Za-z0-9._%+-]{1,2})[A-Za-z0-9._%+-]*(@[A-Za-z0-9.-]+\.[A-Za-z]{2,})")
_RE_SECRET_TOKEN = re.compile(r"\b((?:tl_mcp|tl_sb|tl_sbd|devtok|sk|tk)_[A-Za-z0-9_-]{6,})\b")
_RE_BEARER = re.compile(r"(Bearer\s+)[A-Za-z0-9._~+/-]{8,}", re.IGNORECASE)


def redact_sensitive_text(text: str | None) -> str:
    """Masks phone numbers, ID cards, long card/account numbers, emails, and auth tokens for audit storage/export."""
    s = str(text or "")
    if not s:
        return ""
    s = _RE_BEARER.sub(r"\1***", s)
    s = _RE_SECRET_TOKEN.sub(lambda m: f"{m.group(1)[:8]}****", s)
    s = _RE_ID_CARD.sub(r"\1********\2", s)
    s = _RE_PHONE.sub(r"\1****\2", s)
    s = _RE_LONG_DIGITS.sub(r"\1********\2", s)
    s = _RE_EMAIL.sub(r"\1***\2", s)
    return s


def record_audit_log(
    session: AsyncSession,
    *,
    sub: ServiceSubscription,
    actor: str,
    customer_name: str = "",
    incoming_text: str = "",
    reply_text: str = "",
    matched_rule_name: str = "",
    action_taken: str = "reply_text",
    action_detail: str = "",
    msg_type: str = "text",
    is_group: bool = False,
    status: str = "replied",
    device_id: str = "",
    client_request_id: str = "",
    outbound_id: str = "",
) -> WeChatCsEventLog:
    row = WeChatCsEventLog(
        subscription_id=sub.id,
        user_id=sub.user_id,
        device_id=device_id or sub.bound_device_id or "",
        actor=actor,
        customer_name=customer_name,
        incoming_text=redact_sensitive_text(incoming_text),
        reply_text=redact_sensitive_text(reply_text),
        matched_rule_name=matched_rule_name,
        action_taken=action_taken,
        action_detail=redact_sensitive_text(action_detail),
        msg_type=msg_type,
        is_group=bool(is_group),
        status=status,
        client_request_id=client_request_id,
        outbound_id=outbound_id,
        binding_version=int(getattr(sub, "binding_version", 1) or 1),
        redacted=True,
    )
    session.add(row)
    return row


def set_customer_takeover(
    customer: WeChatCsCustomer,
    *,
    enabled: bool,
    reason: str = "",
    owner: str = "",
) -> None:
    customer.human_takeover = bool(enabled)
    customer.takeover_reason = reason.strip() if enabled else ""
    customer.takeover_at = utcnow() if enabled else None
    customer.takeover_version = int(getattr(customer, "takeover_version", 0) or 0) + 1
    if enabled:
        customer.assigned_owner = owner.strip() or "human"
    else:
        customer.assigned_owner = owner.strip() or "ai"
    customer.updated_at = utcnow()


async def get_customer_history(
    session: AsyncSession,
    *,
    subscription_id: str,
    customer_name: str,
    limit: int = 6,
) -> list[dict[str, str]]:
    """Loads recent conversation turns for a customer from WeChatCsEventLog."""
    res = await session.execute(
        select(WeChatCsEventLog)
        .where(
            WeChatCsEventLog.subscription_id == subscription_id,
            WeChatCsEventLog.customer_name == customer_name,
            WeChatCsEventLog.status.in_(["replied", "ui_displayed", "escalated"]),
        )
        .order_by(WeChatCsEventLog.created_at.desc())
        .limit(limit)
    )
    rows = list(reversed(res.scalars().all()))
    history: list[dict[str, str]] = []
    for row in rows:
        if row.incoming_text:
            history.append({"role": "user", "content": row.incoming_text})
        if row.reply_text:
            history.append({"role": "assistant", "content": row.reply_text})
    return history[-12:]


# ==================== Action Side Effects & Escalation Alerts ====================


async def dispatch_escalation_notifications(
    *,
    sub: ServiceSubscription,
    customer_name: str,
    incoming_text: str,
    reason: str,
    action_params: dict[str, Any] | None = None,
    webhooks: WebhookDispatcher | None = None,
) -> list[str]:
    """Delivers real-time escalation alerts via Webhook and/or Email (SMTP or dry-run outbox)."""
    params = action_params or {}
    notes: list[str] = []

    webhook_url = str(params.get("notify_webhook") or sub.escalation_notify_webhook or "").strip()
    if webhook_url:
        wd = webhooks or WebhookDispatcher()
        owns_wd = webhooks is None
        try:
            ok = await wd.send(
                url=webhook_url,
                secret=sub.mcp_token_prefix or "touchlink-wechat-cs",
                event="wechat_cs.escalation",
                payload={
                    "subscription_id": sub.id,
                    "wechat_account_name": sub.wechat_account_name,
                    "customer_name": customer_name,
                    "incoming_text": incoming_text,
                    "reason": reason,
                    "at": utcnow().isoformat(),
                },
            )
            notes.append(f"webhook:{'sent' if ok else 'failed'}")
        except Exception as exc:
            logger.warning("Escalation webhook failed: %s", exc)
            notes.append("webhook:error")
        finally:
            if owns_wd:
                await wd.close()

    email_to = str(params.get("notify_email") or sub.escalation_notify_email or "").strip()
    if email_to:
        status_label = await _send_escalation_email(
            to_email=email_to,
            wechat_account=sub.wechat_account_name or "微信官方客服",
            customer_name=customer_name,
            incoming_text=incoming_text,
            reason=reason,
        )
        notes.append(f"email:{status_label}")

    return notes


async def _send_escalation_email(
    *,
    to_email: str,
    wechat_account: str,
    customer_name: str,
    incoming_text: str,
    reason: str,
) -> str:
    subject = f"[灵指微信客服告警] 客户「{customer_name}」请求转人工"
    plain_body = (
        f"客服账号：{wechat_account}\n"
        f"客户昵称：{customer_name}\n"
        f"触发原因：{reason}\n"
        f"客户消息：{incoming_text}\n\n"
        "该客户已自动加入人工接管静默列表（AI 暂停自动回复），请及时打开微信人工跟进，处理完成后可在控制台一键恢复自动接待。"
    )
    if settings.email_dry_run or not settings.smtp_host.strip():
        outbox = Path(settings.outbox_dir)
        outbox.mkdir(parents=True, exist_ok=True)
        out_file = outbox / f"wechat_cs_escalation_{new_id('esc')}.json"
        out_file.write_text(
            json.dumps(
                {
                    "to": to_email,
                    "subject": subject,
                    "plain_body": plain_body,
                    "saved_at": utcnow().isoformat(),
                },
                ensure_ascii=False,
                indent=2,
            ),
            encoding="utf-8",
        )
        return "dry_run_saved"

    msg = EmailMessage()
    msg["From"] = settings.smtp_from_email or settings.smtp_username
    msg["To"] = to_email
    msg["Subject"] = subject
    msg.set_content(plain_body)
    try:
        await aiosmtplib.send(
            msg,
            hostname=settings.smtp_host,
            port=settings.smtp_port,
            username=settings.smtp_username or None,
            password=settings.smtp_password or None,
            use_tls=settings.smtp_use_tls,
            start_tls=settings.smtp_starttls,
            timeout=15.0,
        )
        return "sent"
    except Exception as exc:
        logger.warning("Escalation SMTP failed: %s", exc)
        return "smtp_error"


async def execute_rule_side_effects(
    session: AsyncSession,
    *,
    sub: ServiceSubscription,
    customer: WeChatCsCustomer,
    decision: dict[str, Any],
    incoming_text: str,
    tenant_id: str = "",
    device_id: str = "",
    webhooks: WebhookDispatcher | None = None,
) -> dict[str, Any]:
    """
    Executes real side effects for matched action_type:
    - escalate_human: marks customer in human_takeover mute list + sends webhook/email notifications
    - tag_customer: adds tags from action_params (or matched_rule_name) to WeChatCsCustomer
    - run_blueprint: enqueues a linked Task from TaskBlueprint
    - forward_to_group: returns structured forward instruction for real-device handler
    """
    action_type = str(decision.get("action_type") or "reply_text")
    params = decision.get("action_params") if isinstance(decision.get("action_params"), dict) else {}
    details: list[str] = []
    forward_instruction: dict[str, str] | None = None
    dispatched_task_id = ""

    if decision.get("escalate") or action_type == "escalate_human":
        reason = str(decision.get("reason") or "触发转人工规则")
        set_customer_takeover(customer, enabled=True, reason=reason)
        details.append("已开启人工接管静默")
        notify_notes = await dispatch_escalation_notifications(
            sub=sub,
            customer_name=customer.customer_name,
            incoming_text=incoming_text,
            reason=reason,
            action_params=params,
            webhooks=webhooks,
        )
        if notify_notes:
            details.append("通知:" + ",".join(notify_notes))

    if action_type == "tag_customer":
        raw_tags = params.get("tags")
        tag_list: list[str] = []
        if isinstance(raw_tags, list):
            tag_list.extend(str(t).strip() for t in raw_tags if str(t).strip())
        elif isinstance(raw_tags, str) and raw_tags.strip():
            tag_list.extend(t.strip() for t in raw_tags.replace("，", ",").split(",") if t.strip())
        single_tag = str(params.get("tag_name") or "").strip()
        if single_tag:
            tag_list.append(single_tag)
        if not tag_list and decision.get("matched_rule_name"):
            tag_list.append(str(decision["matched_rule_name"]))
        merged = apply_customer_tags(customer, tag_list)
        details.append(f"已打标签:{','.join(merged)}")

    if action_type == "run_blueprint":
        bp_ref = str(params.get("blueprint_id") or params.get("blueprint_code") or "").strip()
        bp: TaskBlueprint | None = None
        if bp_ref:
            bp = await session.get(TaskBlueprint, bp_ref)
            if bp is None:
                res = await session.execute(select(TaskBlueprint).where(TaskBlueprint.code == bp_ref).limit(1))
                bp = res.scalar_one_or_none()
        if bp is not None:
            eff_tenant = tenant_id
            if not eff_tenant:
                user_obj = await session.get(User, sub.user_id)
                eff_tenant = user_obj.tenant_id if user_obj and user_obj.tenant_id else ""
            ag = None
            if eff_tenant:
                target_ag_code = bp.app_group_code or "workflow_dsl"
                ag = (
                    await session.execute(
                        select(AppGroup).where(
                            AppGroup.tenant_id == eff_tenant,
                            AppGroup.code == target_ag_code,
                        )
                    )
                ).scalar_one_or_none()
                if ag is None:
                    ag = AppGroup(
                        tenant_id=eff_tenant,
                        code=target_ag_code,
                        name=bp.name or "蓝图执行组",
                        target_packages=list(bp.target_packages or []),
                        required_capabilities=list(bp.required_capabilities or ["a11y"]),
                        policy_json={"humanize": "stealth"},
                        handler_type="workflow_dsl",
                        handler_config_json={},
                    )
                    session.add(ag)
                    await session.flush()
            bp_task = Task(
                tenant_id=eff_tenant,
                app_group_id=ag.id if ag else "",
                blueprint_id=bp.id,
                assigned_device_id=device_id or sub.bound_device_id or None,
                status="queued",
                input_payload={
                    "source": "wechat_cs_rule",
                    "subscription_id": sub.id,
                    "customer_name": customer.customer_name,
                    "incoming_text": incoming_text,
                    "rule_name": decision.get("matched_rule_name", ""),
                    **(params.get("blueprint_inputs") if isinstance(params.get("blueprint_inputs"), dict) else {}),
                },
                max_steps=16,
            )
            session.add(bp_task)
            await session.flush()
            dispatched_task_id = bp_task.id
            details.append(f"已触发蓝图「{bp.name}」(任务 {bp_task.id})")
        else:
            details.append(f"未找到指定蓝图({bp_ref or '未配置'})")

    if action_type == "forward_to_group":
        target_group = str(params.get("target_group") or "").strip()
        if target_group:
            summary = (
                f"【微信客服线索转发】\n"
                f"客户：{customer.customer_name}\n"
                f"命中规则：{decision.get('matched_rule_name') or '动作规则'}\n"
                f"客户消息：{incoming_text}"
            )
            forward_instruction = {"target_group": target_group, "summary_text": summary}
            details.append(f"待转发至内部群「{target_group}」")
        else:
            details.append("未配置目标内部群名称")

    return {
        "detail": "；".join(details),
        "forward_instruction": forward_instruction,
        "dispatched_task_id": dispatched_task_id,
    }


# ==================== Subscription Bootstrap ====================


async def validate_device_and_slot_binding(
    session: AsyncSession,
    *,
    user: User,
    device_id: str,
    clone_slot: str,
    exclude_sub_id: str = "",
) -> None:
    """
    Validates device ownership (when registered in devices table) and prevents
    two active WeChat CS instances from colliding on the same (device_id, wechat_clone_slot).
    """
    dev_id = (device_id or "").strip()
    slot = "clone" if clone_slot == "clone" else "primary"
    if not dev_id:
        return

    dev = await session.get(Device, dev_id)
    if dev is not None and user.role != "admin":
        owner_ok = dev.owner_user_id in (None, user.id)
        tenant_ok = bool(user.tenant_id and dev.tenant_id == user.tenant_id)
        if not (owner_ok or tenant_ok):
            raise PermissionError(f"DEVICE_OWNERSHIP_MISMATCH: 设备 {dev_id} 不属于当前用户或企业")

    conflict_stmt = select(ServiceSubscription).where(
        ServiceSubscription.service_code == "wechat_cs",
        ServiceSubscription.status == "active",
        ServiceSubscription.bound_device_id == dev_id,
        ServiceSubscription.wechat_clone_slot == slot,
    )
    if exclude_sub_id:
        conflict_stmt = conflict_stmt.where(ServiceSubscription.id != exclude_sub_id)
    existing = (await session.execute(conflict_stmt.limit(1))).scalar_one_or_none()
    if existing is not None:
        slot_label = "微信双开分身" if slot == "clone" else "主微信"
        label = existing.account_label or existing.wechat_account_name or existing.id
        raise ValueError(f"DEVICE_SLOT_CONFLICT: 设备 {dev_id} 的{slot_label}已被客服实例「{label}」占用")


async def list_user_wechat_cs_subscriptions(
    session: AsyncSession,
    *,
    user: User,
) -> list[ServiceSubscription]:
    res = await session.execute(
        select(ServiceSubscription)
        .where(
            ServiceSubscription.user_id == user.id,
            ServiceSubscription.service_code == "wechat_cs",
        )
        .order_by(ServiceSubscription.created_at.asc())
    )
    return list(res.scalars().all())


async def resolve_user_wechat_cs_subscription(
    session: AsyncSession,
    *,
    user: User,
    subscription_id: str | None = None,
) -> ServiceSubscription | None:
    if subscription_id and subscription_id.strip():
        sub = await session.get(ServiceSubscription, subscription_id.strip())
        if sub is None or sub.service_code != "wechat_cs":
            raise LookupError("SUBSCRIPTION_NOT_FOUND")
        if sub.user_id != user.id and user.role != "admin":
            raise PermissionError("SUBSCRIPTION_FORBIDDEN")
        return sub
    res = await session.execute(
        select(ServiceSubscription)
        .where(
            ServiceSubscription.user_id == user.id,
            ServiceSubscription.service_code == "wechat_cs",
        )
        .order_by(ServiceSubscription.created_at.asc())
        .limit(1)
    )
    return res.scalar_one_or_none()


async def ensure_wechat_cs_subscription(
    session: AsyncSession,
    *,
    user: User,
    subscription_id: str | None = None,
    create_new_instance: bool = False,
    plan_id: str | None = None,
    extend_days: int = 0,
    seed_default_rules: bool = True,
    account_label: str = "",
    bound_device_id: str = "",
    wechat_account_name: str = "",
    wechat_id: str = "",
    wechat_clone_slot: str = "primary",
    mode: str | None = None,
    channel_type: str = "device_wechat",
) -> tuple[ServiceSubscription, str]:
    """
    Idempotently creates or updates a `wechat_cs` instance and seeds starter rules.
    Supports multi-instance per user/enterprise while preserving 100% compatibility
    for legacy single-subscription callers (when subscription_id is None and create_new_instance is False).
    Returns (subscription, plaintext_mcp_token_if_newly_generated).
    """
    sub: ServiceSubscription | None = None
    if not create_new_instance:
        sub = await resolve_user_wechat_cs_subscription(session, user=user, subscription_id=subscription_id)

    new_plaintext_token = ""
    now = utcnow()

    if sub is None:
        new_plaintext_token = generate_token("tl_mcp")
        slot = "clone" if wechat_clone_slot == "clone" else "primary"
        chosen_dev = bound_device_id.strip()
        if not chosen_dev and not create_new_instance:
            dev_res = await session.execute(
                select(Device)
                .where(Device.owner_user_id == user.id)
                .order_by(Device.last_heartbeat_at.desc().nullslast())
                .limit(1)
            )
            dev = dev_res.scalar_one_or_none()
            if dev is not None:
                chosen_dev = dev.id
        if chosen_dev:
            await validate_device_and_slot_binding(
                session,
                user=user,
                device_id=chosen_dev,
                clone_slot=slot,
            )

        existing_count = len(await list_user_wechat_cs_subscriptions(session, user=user))
        eff_label = (
            account_label.strip()
            or wechat_account_name.strip()
            or (f"客服账号 #{existing_count + 1}" if existing_count > 0 else "默认客服账号")
        )
        eff_mode = mode if mode in ("official_agent", "external_mcp", "hybrid") else (
            "external_mcp" if plan_id == "tl_svc_wechat_cs_mcp" else "hybrid"
        )
        sub = ServiceSubscription(
            user_id=user.id,
            tenant_id=user.tenant_id or "",
            service_code="wechat_cs",
            account_label=eff_label,
            channel_type=channel_type if channel_type in ("device_wechat", "wecom_kf") else "device_wechat",
            plan_id=plan_id or "trial",
            mode=eff_mode,
            status="active",
            expires_at=now + timedelta(days=extend_days or 7),
            bound_device_id=chosen_dev,
            wechat_account_name=wechat_account_name.strip(),
            wechat_id=wechat_id.strip(),
            wechat_clone_slot=slot,
            binding_version=1,
            mcp_token_hash=hash_secret(new_plaintext_token),
            mcp_token_prefix=f"{new_plaintext_token[:14]}...",
            external_reply_only=(eff_mode == "external_mcp"),
        )
        session.add(sub)
        await session.flush()

        if seed_default_rules:
            for spec in DEFAULT_WECHAT_CS_RULES:
                session.add(
                    ServiceScriptRule(
                        subscription_id=sub.id,
                        user_id=user.id,
                        **spec,
                    )
                )
            await session.flush()
    else:
        if not sub.tenant_id and user.tenant_id:
            sub.tenant_id = user.tenant_id
        if account_label.strip():
            sub.account_label = account_label.strip()
        if plan_id:
            sub.plan_id = plan_id
            sub.status = "active"
            if plan_id == "tl_svc_wechat_cs_mcp" and sub.mode == "official_agent":
                sub.mode = "external_mcp"
        if extend_days > 0:
            exp_utc = _as_utc(sub.expires_at)
            base_exp = exp_utc if (exp_utc and exp_utc > now) else now
            sub.expires_at = base_exp + timedelta(days=extend_days)
            sub.status = "active"
        if not sub.mcp_token_hash:
            new_plaintext_token = generate_token("tl_mcp")
            sub.mcp_token_hash = hash_secret(new_plaintext_token)
            sub.mcp_token_prefix = f"{new_plaintext_token[:14]}..."
        sub.updated_at = now
        await session.flush()

    return sub, new_plaintext_token
