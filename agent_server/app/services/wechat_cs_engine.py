from __future__ import annotations

from datetime import timedelta
from typing import Any

from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.security import generate_token, hash_secret
from app.db.models import Device, ServiceScriptRule, ServiceSubscription, User, utcnow
from app.handlers.llm_client import ModelClient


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


def match_customer_message(
    *,
    message: str,
    rules: list[ServiceScriptRule],
    escalation_keywords: list[str],
) -> dict[str, Any]:
    """Deterministic priority rule matcher + escalation guardrail."""
    text = (message or "").strip()
    lower = text.lower()

    # 1. Evaluate enabled rules ordered by priority DESC
    ordered = sorted((r for r in rules if r.enabled), key=lambda x: (-int(x.priority or 0), x.created_at or utcnow()))
    for rule in ordered:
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
                "reason": f"命中规则「{rule.name}」",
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


async def generate_official_agent_reply(
    *,
    sub: ServiceSubscription,
    rules: list[ServiceScriptRule],
    customer_name: str,
    incoming_text: str,
    history: list[dict[str, str]] | None = None,
) -> dict[str, Any]:
    """
    Runs deterministic rule + escalation matching first; if unmatched, calls TouchLink's LLM
    grounded in the user's persona and FAQ scripts (with clean offline fallback if no LLM key).
    """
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

    # Build grounded FAQ context for official LLM agent
    faq_lines = []
    for r in rules:
        if r.enabled and r.reply_template:
            kws = "、".join(r.trigger_keywords or [])
            faq_lines.append(f"- [{r.name}] 关键词({kws}): {r.reply_template}")
    faq_block = "\n".join(faq_lines[:20]) or "（暂无自定义话术，请按客服人设礼貌回应）"

    sys_prompt = (
        f"{sub.agent_persona}\n\n"
        f"当前微信客服账号：{sub.wechat_account_name or '官方客服'}\n"
        f"参考企业话术库：\n{faq_block}\n\n"
        "请直接输出发送给微信客户的自然中文回复（不超过 120 字，不要输出 JSON 或解释说明）。"
    )
    user_msg = f"客户「{customer_name or '微信客户'}」发来消息：{incoming_text}"
    if history:
        hist_txt = "\n".join(f"{h.get('role', 'user')}: {h.get('content', '')}" for h in history[-6:])
        user_msg = f"近期上下文：\n{hist_txt}\n\n最新消息：{incoming_text}"

    llm = ModelClient()
    if llm.is_configured:
        try:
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
                    "reason": "由官方托管 Agent 结合人设与话术库实时生成",
                }
        except Exception:
            pass
        finally:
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


async def ensure_wechat_cs_subscription(
    session: AsyncSession,
    *,
    user: User,
    plan_id: str | None = None,
    extend_days: int = 0,
    seed_default_rules: bool = True,
) -> tuple[ServiceSubscription, str]:
    """
    Idempotently creates or updates a user's `wechat_cs` subscription and seeds starter rules.
    Returns (subscription, plaintext_mcp_token_if_newly_generated).
    """
    res = await session.execute(
        select(ServiceSubscription).where(
            ServiceSubscription.user_id == user.id,
            ServiceSubscription.service_code == "wechat_cs",
        )
    )
    sub = res.scalar_one_or_none()
    new_plaintext_token = ""
    now = utcnow()

    if sub is None:
        new_plaintext_token = generate_token("tl_mcp")
        # Auto-pick user's most recently active device if they already have one
        dev_res = await session.execute(
            select(Device)
            .where(Device.owner_user_id == user.id)
            .order_by(Device.last_heartbeat_at.desc().nullslast())
            .limit(1)
        )
        dev = dev_res.scalar_one_or_none()
        sub = ServiceSubscription(
            user_id=user.id,
            service_code="wechat_cs",
            plan_id=plan_id or "trial",
            mode="external_mcp" if plan_id == "tl_svc_wechat_cs_mcp" else "hybrid",
            status="active",
            expires_at=now + timedelta(days=extend_days or 7),
            bound_device_id=dev.id if dev else "",
            mcp_token_hash=hash_secret(new_plaintext_token),
            mcp_token_prefix=f"{new_plaintext_token[:14]}...",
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
        if plan_id:
            sub.plan_id = plan_id
            sub.status = "active"
            if plan_id == "tl_svc_wechat_cs_mcp" and sub.mode == "official_agent":
                sub.mode = "external_mcp"
        if extend_days > 0:
            exp_utc = sub.expires_at
            if exp_utc is not None and exp_utc.tzinfo is None:
                from datetime import timezone

                exp_utc = exp_utc.replace(tzinfo=timezone.utc)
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
