from __future__ import annotations

import asyncio
from collections import deque
import csv
import io
import json
import time
from typing import Any

from fastapi import APIRouter, Depends, Header, HTTPException, Query, Request, Response
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field
from sqlalchemy import func, or_, select
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import settings
from app.core.auth import get_current_user, get_db_session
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
    resolve_device_type,
    utcnow,
)
from app.services.wechat_cs_engine import (
    apply_customer_tags,
    compute_message_hash,
    dispatch_escalation_notifications,
    ensure_wechat_cs_subscription,
    generate_official_agent_reply,
    get_customer_history,
    get_or_create_customer,
    match_customer_message,
    set_customer_takeover,
)
from app.services.wechat_ui_locator import (
    device_exec_lock,
    find_chat_input_and_send,
    find_dual_app_choice,
    find_search_button,
    find_search_input,
    find_search_result_row,
    verify_chat_title,
)

router = APIRouter(tags=["official-services-wechat-cs"])

MCP_PROTOCOL_VERSION = "2025-03-26"
AGENT_ONLINE_WINDOW_SEC = 300  # 5 minutes -> "online", beyond -> "idle" (still occupying the exclusive 1/1 slot)
MAX_PERSISTED_AGENT_EVENTS = 20

# In-memory live telemetry per subscription (in-flight tool execution + hot cache of recent events)
_AGENT_LIVE_STATE: dict[str, dict[str, Any]] = {}


def _resolve_mcp_endpoint(request: Request | None = None) -> str:
    if settings.public_base_url.strip():
        return f"{settings.public_base_url.strip().rstrip('/')}/mcp/wechat-cs"
    if request is not None:
        base = str(request.base_url).rstrip("/")
        if base and not base.startswith("http://test"):
            return f"{base}/mcp/wechat-cs"
    return "https://touchlink.quukk.com/mcp/wechat-cs"


def _get_live_state(sub_id: str) -> dict[str, Any]:
    st = _AGENT_LIVE_STATE.get(sub_id)
    if st is None:
        st = {
            "in_flight": 0,
            "current_tool": "",
            "started_at": None,
            "last_duration_ms": 0,
            "recent_events": deque(maxlen=MAX_PERSISTED_AGENT_EVENTS),
        }
        _AGENT_LIVE_STATE[sub_id] = st
    return st


def _make_agent_event(
    *,
    event: str,
    status: str = "ok",
    tool: str = "",
    duration_ms: int = 0,
    detail: str = "",
) -> dict[str, Any]:
    return {
        "at": utcnow().isoformat(),
        "event": event,
        "tool": tool,
        "status": status,
        "duration_ms": duration_ms,
        "detail": detail,
    }


def _push_agent_event(
    sub_id: str,
    *,
    event: str,
    status: str = "ok",
    tool: str = "",
    duration_ms: int = 0,
    detail: str = "",
    db_sub: ServiceSubscription | None = None,
) -> dict[str, Any]:
    ev = _make_agent_event(
        event=event,
        status=status,
        tool=tool,
        duration_ms=duration_ms,
        detail=detail,
    )
    live = _get_live_state(sub_id)
    live["recent_events"].appendleft(ev)
    if db_sub is not None:
        existing = list(db_sub.recent_agent_events_json or [])
        db_sub.recent_agent_events_json = ([ev] + existing)[:MAX_PERSISTED_AGENT_EVENTS]
    return ev


def _clear_agent_binding(sub: ServiceSubscription) -> None:
    sub.active_agent_session_id = ""
    sub.active_agent_name = ""
    sub.active_agent_version = ""
    sub.active_agent_fingerprint = ""
    sub.active_agent_ip = ""
    sub.active_agent_connected_at = None
    sub.active_agent_last_seen_at = None
    sub.active_agent_last_method = ""
    sub.active_agent_last_tool = ""
    sub.active_agent_last_status = "idle"
    sub.active_agent_last_error = ""
    sub.active_agent_call_count = 0


def _build_agent_runtime(sub: ServiceSubscription) -> dict[str, Any]:
    live = _get_live_state(sub.id)
    now = utcnow()
    bound = bool(sub.active_agent_session_id)
    last_seen = _as_utc(sub.active_agent_last_seen_at)
    secs_since = int(max(0, (now - last_seen).total_seconds())) if last_seen else None
    in_flight = int(live.get("in_flight") or 0)

    if not bound:
        conn_state = "unconnected"
    elif in_flight > 0:
        conn_state = "running"
    elif secs_since is not None and secs_since <= AGENT_ONLINE_WINDOW_SEC:
        conn_state = "online"
    else:
        conn_state = "idle"

    # Prefer DB-persisted events when in-memory cache is cold (e.g. after server restart)
    mem_events = list(live["recent_events"])
    persisted_events = list(sub.recent_agent_events_json or [])
    recent_events = mem_events if mem_events else persisted_events

    stats = sub.stats_json or {}
    return {
        "slot_limit": 1,
        "slot_used": 1 if bound else 0,
        "bound": bound,
        "connection_state": conn_state,  # unconnected | online | running | idle
        "session_id": sub.active_agent_session_id,
        "agent_name": sub.active_agent_name,
        "agent_version": sub.active_agent_version,
        "client_ip": sub.active_agent_ip,
        "connected_at": _as_utc(sub.active_agent_connected_at).isoformat() if sub.active_agent_connected_at else None,
        "last_seen_at": _as_utc(sub.active_agent_last_seen_at).isoformat() if sub.active_agent_last_seen_at else None,
        "seconds_since_last_seen": secs_since,
        "in_flight": in_flight,
        "current_tool": live.get("current_tool") or "",
        "current_started_at": live.get("started_at"),
        "last_method": sub.active_agent_last_method,
        "last_tool": sub.active_agent_last_tool,
        "last_status": "running" if in_flight > 0 else (sub.active_agent_last_status or "idle"),
        "last_error": sub.active_agent_last_error,
        "last_duration_ms": int(live.get("last_duration_ms") or 0),
        "session_call_count": int(sub.active_agent_call_count or 0),
        "rejected_attempts": int(stats.get("rejected_agent_attempts", 0)),
        "recent_events": recent_events[:MAX_PERSISTED_AGENT_EVENTS],
    }


OFFICIAL_SERVICES_CATALOG: list[dict[str, Any]] = [
    {
        "service_code": "wechat_cs",
        "name": "微信智能客服（官方全托管 + 专属 MCP）",
        "tagline": "登录客服微信并绑定手机+ESP32，即刻支持官方 Agent 24h 自动接待或接入自有智能体",
        "modes": [
            {"id": "official_agent", "name": "官方客服 Agent 全托管", "desc": "按话术库与动作规则 24h 自动巡检未读、智能回复、敏感词转人工"},
            {"id": "external_mcp", "name": "接入自有 Agent (MCP)", "desc": "提供专属 /mcp/wechat-cs 端点，让 SuperWagie/Claude/Dify/Coze 直接操作微信客服"},
            {"id": "hybrid", "name": "官方规则 + 自有 Agent 混合协作", "desc": "同时保留话术库、官方托管巡检与专属 MCP 接入通道"},
        ],
        "plans": ["tl_svc_wechat_cs_mcp", "tl_svc_wechat_cs_managed", "tl_svc_wechat_cs_pro_year"],
    },
]

WECHAT_CS_MCP_TOOLS: list[dict[str, Any]] = [
    {
        "name": "wechat_cs_get_profile",
        "description": "获取当前绑定的微信客服账号（昵称、微信号、主微信/分身）、在线手机与 ESP32 硬件状态、客服人设、工作时间段、群聊策略与转人工敏感词。",
        "inputSchema": {"type": "object", "properties": {}, "additionalProperties": False},
    },
    {
        "name": "wechat_cs_list_rules",
        "description": "读取用户在 TouchLink Server 页面配置的全部客户话术库（faq_script）与常用动作规则（action_rule）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "only_enabled": {"type": "boolean", "default": True},
            },
            "additionalProperties": False,
        },
    },
    {
        "name": "wechat_cs_match_rule",
        "description": "输入客户发来的消息，按优先级匹配用户配置的客户话术与常用动作规则，并检测是否触发转人工敏感词。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "message": {"type": "string", "description": "客户发来的微信消息原文"},
            },
            "required": ["message"],
            "additionalProperties": False,
        },
    },
    {
        "name": "wechat_cs_check_unread",
        "description": "驱动已绑定的 Android + ESP32 真机打开客服微信（自动处理双开弹窗），以拟人模式观察屏幕并读取当前未读客户消息列表。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "include_screenshot": {"type": "boolean", "default": True},
            },
            "additionalProperties": False,
        },
    },
    {
        "name": "wechat_cs_open_and_read_chat",
        "description": "在已绑定的客服微信中智能定位并打开指定客户的聊天窗口，校验聊天标题后采集语义树与截屏供外部 Agent 阅读。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "customer_name": {"type": "string", "description": "客户微信备注或昵称"},
                "include_screenshot": {"type": "boolean", "default": True},
            },
            "required": ["customer_name"],
            "additionalProperties": False,
        },
    },
    {
        "name": "wechat_cs_send_reply",
        "description": "通过 TouchLink 软硬协同（智能节点定位 + ESP32 物理 HID）校验目标窗口后向指定微信客户发送回复，并自动写入客户状态与接待日志。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "customer_name": {"type": "string", "description": "客户昵称/备注"},
                "reply_text": {"type": "string", "description": "要发送给客户的回复内容"},
                "incoming_text": {"type": "string", "default": "", "description": "可选：对应客户原消息（用于写入审计日志）"},
                "matched_rule_name": {"type": "string", "default": "", "description": "可选：命中的规则名称"},
            },
            "required": ["customer_name", "reply_text"],
            "additionalProperties": False,
        },
    },
    {
        "name": "wechat_cs_execute_action",
        "description": "在绑定的微信客服真机上执行单步混合动作（如点击、滑动、发文字、返回），自动走 L1/L2/L3 ESP32 物理兜底。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "action": {"type": "object", "description": "TouchLink 动作对象，如 {type:'tap', x:500, y:500}"},
                "humanize": {"type": "string", "enum": ["stealth", "natural", "off"], "default": "stealth"},
            },
            "required": ["action"],
            "additionalProperties": False,
        },
    },
    {
        "name": "wechat_cs_log_escalation",
        "description": "当客户咨询涉及投诉、退款或超出权限时，登记转人工事件、将该客户加入人工接管静默列表并触发告警通知。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "customer_name": {"type": "string"},
                "incoming_text": {"type": "string"},
                "reason": {"type": "string", "default": "需要人工介入"},
            },
            "required": ["customer_name", "incoming_text"],
            "additionalProperties": False,
        },
    },
    {
        "name": "wechat_cs_list_customers",
        "description": "查询微信客服客户列表，包括客户标签、最近消息时间以及是否处于人工接管静默状态。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "only_takeover": {"type": "boolean", "default": False},
                "query": {"type": "string", "default": ""},
            },
            "additionalProperties": False,
        },
    },
    {
        "name": "wechat_cs_set_customer_state",
        "description": "更新指定客户的人工接管静默开关（暂停/恢复 AI 自动接待）或为其添加/覆盖标签。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "customer_name": {"type": "string"},
                "human_takeover": {"type": "boolean"},
                "takeover_reason": {"type": "string", "default": ""},
                "tags": {"type": "array", "items": {"type": "string"}},
            },
            "required": ["customer_name"],
            "additionalProperties": False,
        },
    },
    {
        "name": "wechat_cs_get_chat_history",
        "description": "获取指定微信客户在 TouchLink 中枢记录的最近多轮客服对话历史，便于外部 Agent 延续上下文。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "customer_name": {"type": "string"},
                "limit": {"type": "integer", "default": 10},
            },
            "required": ["customer_name"],
            "additionalProperties": False,
        },
    },
]


def _as_utc(dt):
    if dt is None:
        return None
    if dt.tzinfo is None:
        from datetime import timezone

        return dt.replace(tzinfo=timezone.utc)
    return dt


def _default_working_hours(raw: dict[str, Any] | None) -> dict[str, Any]:
    base = {
        "enabled": False,
        "start": "09:00",
        "end": "21:00",
        "timezone": "Asia/Shanghai",
        "off_hours_reply": "您好，当前为非工作时间，我们已记录您的问题，工作时间第一时间为您处理。",
    }
    if isinstance(raw, dict):
        base.update(raw)
    return base


def _default_group_cs(raw: dict[str, Any] | None) -> dict[str, Any]:
    base = {
        "enabled": False,
        "whitelist_groups": [],
        "reply_on_mention_only": True,
        "bot_mention_names": [],
    }
    if isinstance(raw, dict):
        base.update(raw)
    return base


def _serialize_sub(
    sub: ServiceSubscription,
    device: Device | None,
    ws_online: bool,
    request: Request | None = None,
) -> dict[str, Any]:
    now = utcnow()
    exp = _as_utc(sub.expires_at)
    active_valid = sub.status == "active" and (exp is None or exp > now)
    return {
        "id": sub.id,
        "service_code": sub.service_code,
        "plan_id": sub.plan_id,
        "mode": sub.mode,
        "status": sub.status,
        "is_active": active_valid,
        "expires_at": sub.expires_at.isoformat() if sub.expires_at else None,
        "bound_device_id": sub.bound_device_id,
        "bound_device_online": ws_online,
        "bound_device_model": device.model_name if device else "",
        "bound_device_esp32_ready": bool(device.esp32_ready) if device else False,
        "wechat_account_name": sub.wechat_account_name,
        "wechat_id": sub.wechat_id,
        "wechat_clone_slot": sub.wechat_clone_slot,
        "mcp_token_prefix": sub.mcp_token_prefix,
        "mcp_endpoint": _resolve_mcp_endpoint(request),
        "agent_persona": sub.agent_persona,
        "greeting_text": sub.greeting_text,
        "escalation_keywords": sub.escalation_keywords or [],
        "escalation_notify_webhook": sub.escalation_notify_webhook or "",
        "escalation_notify_email": sub.escalation_notify_email or "",
        "poll_interval_sec": sub.poll_interval_sec,
        "auto_reply_enabled": sub.auto_reply_enabled,
        "last_patrol_at": sub.last_patrol_at.isoformat() if sub.last_patrol_at else None,
        "working_hours": _default_working_hours(sub.working_hours_json),
        "group_cs": _default_group_cs(sub.group_cs_json),
        "stats": sub.stats_json or {},
        "agent_runtime": _build_agent_runtime(sub),
        "updated_at": sub.updated_at.isoformat() if sub.updated_at else None,
    }


def _serialize_rule(r: ServiceScriptRule) -> dict[str, Any]:
    return {
        "id": r.id,
        "rule_type": r.rule_type,
        "name": r.name,
        "trigger_keywords": r.trigger_keywords or [],
        "match_mode": r.match_mode,
        "reply_template": r.reply_template,
        "action_type": r.action_type,
        "action_params": r.action_params_json or {},
        "priority": r.priority,
        "enabled": r.enabled,
        "hit_count": r.hit_count,
        "updated_at": r.updated_at.isoformat() if r.updated_at else None,
    }


def _serialize_log(l: WeChatCsEventLog) -> dict[str, Any]:
    return {
        "id": l.id,
        "device_id": l.device_id,
        "actor": l.actor,
        "customer_name": l.customer_name,
        "incoming_text": l.incoming_text,
        "reply_text": l.reply_text,
        "matched_rule_name": l.matched_rule_name,
        "action_taken": l.action_taken,
        "action_detail": getattr(l, "action_detail", "") or "",
        "msg_type": getattr(l, "msg_type", "text") or "text",
        "is_group": bool(getattr(l, "is_group", False)),
        "status": l.status,
        "created_at": l.created_at.isoformat() if l.created_at else None,
    }


def _serialize_customer(c: WeChatCsCustomer) -> dict[str, Any]:
    return {
        "id": c.id,
        "customer_name": c.customer_name,
        "is_group": bool(c.is_group),
        "tags": c.tags_json or [],
        "human_takeover": bool(c.human_takeover),
        "takeover_reason": c.takeover_reason or "",
        "takeover_at": c.takeover_at.isoformat() if c.takeover_at else None,
        "last_incoming_text": c.last_incoming_text or "",
        "last_reply_text": c.last_reply_text or "",
        "last_message_at": c.last_message_at.isoformat() if c.last_message_at else None,
        "message_count": int(c.message_count or 0),
        "updated_at": c.updated_at.isoformat() if c.updated_at else None,
    }


@router.get("/api/v1/services/catalog")
async def get_official_services_catalog():
    return {"items": OFFICIAL_SERVICES_CATALOG}


@router.get("/api/v1/services/wechat-cs")
async def get_wechat_cs_workspace(
    request: Request,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    sub, new_token = await ensure_wechat_cs_subscription(session, user=user)
    await session.commit()

    ws_hub = request.app.state.ws_hub
    dev = await session.get(Device, sub.bound_device_id) if sub.bound_device_id else None
    ws_online = bool(sub.bound_device_id and ws_hub.is_connected(sub.bound_device_id))

    rules_res = await session.execute(
        select(ServiceScriptRule)
        .where(ServiceScriptRule.subscription_id == sub.id)
        .order_by(ServiceScriptRule.priority.desc(), ServiceScriptRule.created_at.asc())
    )
    logs_res = await session.execute(
        select(WeChatCsEventLog)
        .where(WeChatCsEventLog.subscription_id == sub.id)
        .order_by(WeChatCsEventLog.created_at.desc())
        .limit(50)
    )
    cust_res = await session.execute(
        select(WeChatCsCustomer)
        .where(WeChatCsCustomer.subscription_id == sub.id)
        .order_by(
            WeChatCsCustomer.human_takeover.desc(),
            WeChatCsCustomer.updated_at.desc(),
        )
        .limit(100)
    )
    bp_res = await session.execute(select(TaskBlueprint).order_by(TaskBlueprint.created_at.desc()).limit(50))
    devs_res = await session.execute(select(Device).order_by(Device.last_heartbeat_at.desc().nullslast()))
    all_devs = [
        {
            "id": d.id,
            "device_type": resolve_device_type(d),
            "model_name": d.model_name,
            "status": d.status,
            "ws_connected": ws_hub.is_connected(d.id),
            "esp32_ready": d.esp32_ready,
        }
        for d in devs_res.scalars().all()
        if user.role == "admin" or d.owner_user_id in (None, user.id)
    ]

    return {
        "subscription": _serialize_sub(sub, dev, ws_online, request=request),
        "new_mcp_token": new_token or None,
        "rules": [_serialize_rule(r) for r in rules_res.scalars().all()],
        "logs": [_serialize_log(l) for l in logs_res.scalars().all()],
        "customers": [_serialize_customer(c) for c in cust_res.scalars().all()],
        "blueprints": [
            {"id": bp.id, "code": bp.code, "name": bp.name, "description": bp.description}
            for bp in bp_res.scalars().all()
        ],
        "devices": all_devs,
        "mcp_tools": [{"name": t["name"], "description": t["description"]} for t in WECHAT_CS_MCP_TOOLS],
    }


class WeChatCsConfigUpdate(BaseModel):
    mode: str | None = None
    bound_device_id: str | None = None
    wechat_account_name: str | None = None
    wechat_id: str | None = None
    wechat_clone_slot: str | None = None
    agent_persona: str | None = None
    greeting_text: str | None = None
    escalation_keywords: list[str] | None = None
    escalation_notify_webhook: str | None = None
    escalation_notify_email: str | None = None
    poll_interval_sec: int | None = Field(default=None, ge=10, le=3600)
    auto_reply_enabled: bool | None = None
    working_hours: dict[str, Any] | None = None
    group_cs: dict[str, Any] | None = None


@router.put("/api/v1/services/wechat-cs/config")
async def update_wechat_cs_config(
    req: WeChatCsConfigUpdate,
    request: Request,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    sub, _ = await ensure_wechat_cs_subscription(session, user=user)
    if req.mode in ("official_agent", "external_mcp", "hybrid"):
        sub.mode = req.mode
    if req.bound_device_id is not None:
        sub.bound_device_id = req.bound_device_id.strip()
    if req.wechat_account_name is not None:
        sub.wechat_account_name = req.wechat_account_name.strip()
    if req.wechat_id is not None:
        sub.wechat_id = req.wechat_id.strip()
    if req.wechat_clone_slot in ("primary", "clone"):
        sub.wechat_clone_slot = req.wechat_clone_slot
    if req.agent_persona is not None:
        sub.agent_persona = req.agent_persona.strip()
    if req.greeting_text is not None:
        sub.greeting_text = req.greeting_text.strip()
    if req.escalation_keywords is not None:
        sub.escalation_keywords = [k.strip() for k in req.escalation_keywords if k.strip()]
    if req.escalation_notify_webhook is not None:
        sub.escalation_notify_webhook = req.escalation_notify_webhook.strip()
    if req.escalation_notify_email is not None:
        sub.escalation_notify_email = req.escalation_notify_email.strip()
    if req.poll_interval_sec is not None:
        sub.poll_interval_sec = req.poll_interval_sec
    if req.auto_reply_enabled is not None:
        sub.auto_reply_enabled = req.auto_reply_enabled
    if req.working_hours is not None:
        wh = _default_working_hours(sub.working_hours_json)
        if "enabled" in req.working_hours:
            wh["enabled"] = bool(req.working_hours["enabled"])
        if "start" in req.working_hours and str(req.working_hours["start"]).strip():
            wh["start"] = str(req.working_hours["start"]).strip()
        if "end" in req.working_hours and str(req.working_hours["end"]).strip():
            wh["end"] = str(req.working_hours["end"]).strip()
        if "timezone" in req.working_hours and str(req.working_hours["timezone"]).strip():
            wh["timezone"] = str(req.working_hours["timezone"]).strip()
        if "off_hours_reply" in req.working_hours:
            wh["off_hours_reply"] = str(req.working_hours["off_hours_reply"] or "").strip()
        sub.working_hours_json = wh
    if req.group_cs is not None:
        gc = _default_group_cs(sub.group_cs_json)
        if "enabled" in req.group_cs:
            gc["enabled"] = bool(req.group_cs["enabled"])
        if "reply_on_mention_only" in req.group_cs:
            gc["reply_on_mention_only"] = bool(req.group_cs["reply_on_mention_only"])
        if "whitelist_groups" in req.group_cs and isinstance(req.group_cs["whitelist_groups"], list):
            gc["whitelist_groups"] = [str(x).strip() for x in req.group_cs["whitelist_groups"] if str(x).strip()]
        if "bot_mention_names" in req.group_cs and isinstance(req.group_cs["bot_mention_names"], list):
            gc["bot_mention_names"] = [str(x).strip() for x in req.group_cs["bot_mention_names"] if str(x).strip()]
        sub.group_cs_json = gc

    sub.updated_at = utcnow()
    await session.commit()

    ws_hub = request.app.state.ws_hub
    dev = await session.get(Device, sub.bound_device_id) if sub.bound_device_id else None
    return {
        "subscription": _serialize_sub(
            sub,
            dev,
            bool(sub.bound_device_id and ws_hub.is_connected(sub.bound_device_id)),
            request=request,
        )
    }


class BindWeChatAccountRequest(BaseModel):
    wechat_account_name: str = Field(..., min_length=1, max_length=128)
    wechat_id: str = Field(default="", max_length=128)
    wechat_clone_slot: str = Field(default="primary")  # primary | clone
    device_id: str = Field(default="", max_length=64)


@router.post("/api/v1/services/wechat-cs/bind-account")
async def bind_wechat_cs_account_from_app(
    req: BindWeChatAccountRequest,
    request: Request,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    """Called by Android App (or Console) after the user logs into their customer service WeChat account."""
    sub, _ = await ensure_wechat_cs_subscription(session, user=user)
    sub.wechat_account_name = req.wechat_account_name.strip()
    sub.wechat_id = req.wechat_id.strip()
    sub.wechat_clone_slot = "clone" if req.wechat_clone_slot == "clone" else "primary"
    if req.device_id.strip():
        sub.bound_device_id = req.device_id.strip()
    sub.updated_at = utcnow()
    await session.commit()

    ws_hub = request.app.state.ws_hub
    dev = await session.get(Device, sub.bound_device_id) if sub.bound_device_id else None
    return {
        "ok": True,
        "message": f"已绑定微信客服账号「{sub.wechat_account_name}」到设备 {sub.bound_device_id or '待分配'}",
        "subscription": _serialize_sub(
            sub,
            dev,
            bool(sub.bound_device_id and ws_hub.is_connected(sub.bound_device_id)),
            request=request,
        ),
    }


@router.post("/api/v1/services/wechat-cs/mcp-token/rotate")
async def rotate_wechat_cs_mcp_token(
    request: Request,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    sub, _ = await ensure_wechat_cs_subscription(session, user=user)
    prev_agent = sub.active_agent_name
    plaintext = generate_token("tl_mcp")
    sub.mcp_token_hash = hash_secret(plaintext)
    sub.mcp_token_prefix = f"{plaintext[:14]}..."
    _clear_agent_binding(sub)
    if prev_agent:
        _push_agent_event(
            sub.id,
            event="token_rotated",
            status="ok",
            detail=f"重置密钥并自动解绑原 Agent「{prev_agent}」",
            db_sub=sub,
        )
    sub.updated_at = utcnow()
    await session.commit()
    return {
        "mcp_token": plaintext,
        "mcp_token_prefix": sub.mcp_token_prefix,
        "mcp_endpoint": _resolve_mcp_endpoint(request),
    }


@router.post("/api/v1/services/wechat-cs/agent/disconnect")
async def disconnect_wechat_cs_agent(
    request: Request,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    """Force-disconnect the currently bound external MCP Agent and free the exclusive 1/1 slot."""
    sub, _ = await ensure_wechat_cs_subscription(session, user=user)
    prev_name = sub.active_agent_name or sub.active_agent_session_id
    _clear_agent_binding(sub)
    if prev_name:
        _push_agent_event(
            sub.id,
            event="disconnected",
            status="ok",
            detail=f"控制台已手动断开并释放「{prev_name}」占用的名额",
            db_sub=sub,
        )
    sub.updated_at = utcnow()
    await session.commit()

    live = _get_live_state(sub.id)
    live["in_flight"] = 0
    live["current_tool"] = ""
    live["started_at"] = None

    ws_hub = request.app.state.ws_hub
    dev = await session.get(Device, sub.bound_device_id) if sub.bound_device_id else None
    return {
        "ok": True,
        "message": f"已断开 Agent「{prev_name}」并释放接入名额" if prev_name else "当前无已接入 Agent",
        "subscription": _serialize_sub(
            sub,
            dev,
            bool(sub.bound_device_id and ws_hub.is_connected(sub.bound_device_id)),
            request=request,
        ),
    }


# ==================== Rules CRUD + Bulk Import / Export ====================


class ScriptRulePayload(BaseModel):
    rule_type: str = "faq_script"  # faq_script | action_rule | quick_reply
    name: str = Field(..., min_length=1, max_length=160)
    trigger_keywords: list[str] = Field(default_factory=list)
    match_mode: str = "any_keyword"  # any_keyword | all_keywords | intent_llm
    reply_template: str = ""
    action_type: str = "reply_text"
    action_params: dict[str, Any] = Field(default_factory=dict)
    priority: int = Field(default=20, ge=0, le=999)
    enabled: bool = True


@router.post("/api/v1/services/wechat-cs/rules", status_code=201)
async def create_wechat_cs_rule(
    req: ScriptRulePayload,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    sub, _ = await ensure_wechat_cs_subscription(session, user=user)
    match_mode = req.match_mode if req.match_mode in ("any_keyword", "all_keywords", "intent_llm") else "any_keyword"
    rule = ServiceScriptRule(
        subscription_id=sub.id,
        user_id=user.id,
        rule_type=req.rule_type,
        name=req.name.strip(),
        trigger_keywords=[k.strip() for k in req.trigger_keywords if k.strip()],
        match_mode=match_mode,
        reply_template=req.reply_template.strip(),
        action_type=req.action_type,
        action_params_json=req.action_params,
        priority=req.priority,
        enabled=req.enabled,
    )
    session.add(rule)
    await session.commit()
    await session.refresh(rule)
    return _serialize_rule(rule)


@router.put("/api/v1/services/wechat-cs/rules/{rule_id}")
async def update_wechat_cs_rule(
    rule_id: str,
    req: ScriptRulePayload,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    rule = await session.get(ServiceScriptRule, rule_id)
    if rule is None or rule.user_id != user.id:
        raise HTTPException(status_code=404, detail="规则不存在")
    rule.rule_type = req.rule_type
    rule.name = req.name.strip()
    rule.trigger_keywords = [k.strip() for k in req.trigger_keywords if k.strip()]
    rule.match_mode = req.match_mode if req.match_mode in ("any_keyword", "all_keywords", "intent_llm") else "any_keyword"
    rule.reply_template = req.reply_template.strip()
    rule.action_type = req.action_type
    rule.action_params_json = req.action_params
    rule.priority = req.priority
    rule.enabled = req.enabled
    rule.updated_at = utcnow()
    await session.commit()
    return _serialize_rule(rule)


@router.delete("/api/v1/services/wechat-cs/rules/{rule_id}")
async def delete_wechat_cs_rule(
    rule_id: str,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    rule = await session.get(ServiceScriptRule, rule_id)
    if rule is None or rule.user_id != user.id:
        raise HTTPException(status_code=404, detail="规则不存在")
    await session.delete(rule)
    await session.commit()
    return {"ok": True}


@router.get("/api/v1/services/wechat-cs/rules/export")
async def export_wechat_cs_rules(
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    sub, _ = await ensure_wechat_cs_subscription(session, user=user)
    rules_res = await session.execute(
        select(ServiceScriptRule)
        .where(ServiceScriptRule.subscription_id == sub.id)
        .order_by(ServiceScriptRule.priority.desc(), ServiceScriptRule.created_at.asc())
    )
    items = [
        {
            "rule_type": r.rule_type,
            "name": r.name,
            "trigger_keywords": r.trigger_keywords or [],
            "match_mode": r.match_mode,
            "reply_template": r.reply_template,
            "action_type": r.action_type,
            "action_params": r.action_params_json or {},
            "priority": r.priority,
            "enabled": r.enabled,
        }
        for r in rules_res.scalars().all()
    ]
    return {"version": 1, "exported_at": utcnow().isoformat(), "rules": items}


class ImportRulesRequest(BaseModel):
    rules: list[ScriptRulePayload] = Field(default_factory=list)
    replace_existing: bool = False


@router.post("/api/v1/services/wechat-cs/rules/import")
async def import_wechat_cs_rules(
    req: ImportRulesRequest,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    sub, _ = await ensure_wechat_cs_subscription(session, user=user)
    if req.replace_existing:
        old_res = await session.execute(
            select(ServiceScriptRule).where(ServiceScriptRule.subscription_id == sub.id)
        )
        for old_r in old_res.scalars().all():
            await session.delete(old_r)
        await session.flush()

    created: list[ServiceScriptRule] = []
    for item in req.rules[:100]:
        mm = item.match_mode if item.match_mode in ("any_keyword", "all_keywords", "intent_llm") else "any_keyword"
        rule = ServiceScriptRule(
            subscription_id=sub.id,
            user_id=user.id,
            rule_type=item.rule_type,
            name=item.name.strip(),
            trigger_keywords=[k.strip() for k in item.trigger_keywords if k.strip()],
            match_mode=mm,
            reply_template=item.reply_template.strip(),
            action_type=item.action_type,
            action_params_json=item.action_params,
            priority=item.priority,
            enabled=item.enabled,
        )
        session.add(rule)
        created.append(rule)
    await session.commit()
    return {"ok": True, "imported_count": len(created), "rules": [_serialize_rule(r) for r in created]}


# ==================== Customers CRM & Human Takeover Queue ====================


@router.get("/api/v1/services/wechat-cs/customers")
async def list_wechat_cs_customers(
    only_takeover: bool = False,
    q: str = "",
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    sub, _ = await ensure_wechat_cs_subscription(session, user=user)
    stmt = select(WeChatCsCustomer).where(WeChatCsCustomer.subscription_id == sub.id)
    if only_takeover:
        stmt = stmt.where(WeChatCsCustomer.human_takeover.is_(True))
    if q.strip():
        like = f"%{q.strip()}%"
        stmt = stmt.where(
            or_(
                WeChatCsCustomer.customer_name.ilike(like),
                WeChatCsCustomer.takeover_reason.ilike(like),
            )
        )
    stmt = stmt.order_by(WeChatCsCustomer.human_takeover.desc(), WeChatCsCustomer.updated_at.desc()).limit(200)
    rows = (await session.execute(stmt)).scalars().all()
    return {"items": [_serialize_customer(c) for c in rows]}


class CustomerUpsertPayload(BaseModel):
    customer_name: str = Field(..., min_length=1, max_length=128)
    is_group: bool = False
    human_takeover: bool = False
    takeover_reason: str = ""
    tags: list[str] = Field(default_factory=list)


@router.post("/api/v1/services/wechat-cs/customers", status_code=201)
async def upsert_wechat_cs_customer(
    req: CustomerUpsertPayload,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    sub, _ = await ensure_wechat_cs_subscription(session, user=user)
    cust = await get_or_create_customer(
        session,
        sub=sub,
        customer_name=req.customer_name,
        is_group=req.is_group,
    )
    set_customer_takeover(cust, enabled=req.human_takeover, reason=req.takeover_reason)
    cust.tags_json = [t.strip() for t in req.tags if t.strip()]
    cust.updated_at = utcnow()
    await session.commit()
    return _serialize_customer(cust)


class CustomerUpdatePayload(BaseModel):
    human_takeover: bool | None = None
    takeover_reason: str | None = None
    tags: list[str] | None = None


@router.put("/api/v1/services/wechat-cs/customers/{customer_id}")
async def update_wechat_cs_customer(
    customer_id: str,
    req: CustomerUpdatePayload,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    cust = await session.get(WeChatCsCustomer, customer_id)
    if cust is None or cust.user_id != user.id:
        raise HTTPException(status_code=404, detail="客户记录不存在")
    if req.human_takeover is not None:
        set_customer_takeover(
            cust,
            enabled=req.human_takeover,
            reason=req.takeover_reason if req.takeover_reason is not None else cust.takeover_reason,
        )
    elif req.takeover_reason is not None:
        cust.takeover_reason = req.takeover_reason.strip()
    if req.tags is not None:
        cust.tags_json = [t.strip() for t in req.tags if t.strip()]
    cust.updated_at = utcnow()
    await session.commit()
    return _serialize_customer(cust)


# ==================== Paginated, Searchable & Exportable Logs ====================


def _build_logs_filter(
    sub_id: str,
    *,
    status: str = "",
    actor: str = "",
    customer_name: str = "",
    q: str = "",
):
    conds = [WeChatCsEventLog.subscription_id == sub_id]
    if status.strip():
        conds.append(WeChatCsEventLog.status == status.strip())
    if actor.strip():
        conds.append(WeChatCsEventLog.actor == actor.strip())
    if customer_name.strip():
        conds.append(WeChatCsEventLog.customer_name.ilike(f"%{customer_name.strip()}%"))
    if q.strip():
        like = f"%{q.strip()}%"
        conds.append(
            or_(
                WeChatCsEventLog.customer_name.ilike(like),
                WeChatCsEventLog.incoming_text.ilike(like),
                WeChatCsEventLog.reply_text.ilike(like),
                WeChatCsEventLog.matched_rule_name.ilike(like),
                WeChatCsEventLog.action_detail.ilike(like),
            )
        )
    return conds


@router.get("/api/v1/services/wechat-cs/logs")
async def list_wechat_cs_logs(
    page: int = Query(default=1, ge=1),
    page_size: int = Query(default=20, ge=1, le=200),
    status: str = "",
    actor: str = "",
    customer_name: str = "",
    q: str = "",
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    sub, _ = await ensure_wechat_cs_subscription(session, user=user)
    conds = _build_logs_filter(sub.id, status=status, actor=actor, customer_name=customer_name, q=q)
    total = int((await session.execute(select(func.count(WeChatCsEventLog.id)).where(*conds))).scalar_one() or 0)
    rows = (
        await session.execute(
            select(WeChatCsEventLog)
            .where(*conds)
            .order_by(WeChatCsEventLog.created_at.desc())
            .offset((page - 1) * page_size)
            .limit(page_size)
        )
    ).scalars().all()
    return {
        "items": [_serialize_log(l) for l in rows],
        "total": total,
        "page": page,
        "page_size": page_size,
    }


@router.get("/api/v1/services/wechat-cs/logs/export")
async def export_wechat_cs_logs_csv(
    status: str = "",
    actor: str = "",
    customer_name: str = "",
    q: str = "",
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    sub, _ = await ensure_wechat_cs_subscription(session, user=user)
    conds = _build_logs_filter(sub.id, status=status, actor=actor, customer_name=customer_name, q=q)
    rows = (
        await session.execute(
            select(WeChatCsEventLog)
            .where(*conds)
            .order_by(WeChatCsEventLog.created_at.desc())
            .limit(2000)
        )
    ).scalars().all()

    buf = io.StringIO()
    buf.write("\ufeff")  # UTF-8 BOM for Excel compatibility
    writer = csv.writer(buf)
    writer.writerow(
        ["时间", "客户/群名", "是否群聊", "消息类型", "执行来源", "客户消息", "回复内容", "命中规则", "触发动作", "动作详情", "状态"]
    )
    for l in rows:
        writer.writerow(
            [
                l.created_at.isoformat() if l.created_at else "",
                l.customer_name,
                "是" if getattr(l, "is_group", False) else "否",
                getattr(l, "msg_type", "text") or "text",
                l.actor,
                l.incoming_text,
                l.reply_text,
                l.matched_rule_name,
                l.action_taken,
                getattr(l, "action_detail", "") or "",
                l.status,
            ]
        )
    return Response(
        content=buf.getvalue().encode("utf-8"),
        media_type="text/csv; charset=utf-8",
        headers={"Content-Disposition": 'attachment; filename="wechat_cs_logs.csv"'},
    )


# ==================== Live Simulator & Manual Patrol Dispatch ====================


class SimulateCsRequest(BaseModel):
    customer_name: str = "测试客户"
    message: str = Field(..., min_length=1, max_length=1000)
    is_group: bool = False
    msg_type: str = "text"
    history: list[dict[str, str]] = Field(default_factory=list)


@router.post("/api/v1/services/wechat-cs/simulate")
async def simulate_wechat_cs_reply(
    req: SimulateCsRequest,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    """Live simulator to test rules, working hours, group chat policy, human takeover, and official Agent reply."""
    sub, _ = await ensure_wechat_cs_subscription(session, user=user)
    cust_res = await session.execute(
        select(WeChatCsCustomer).where(
            WeChatCsCustomer.subscription_id == sub.id,
            WeChatCsCustomer.customer_name == req.customer_name.strip(),
        )
    )
    cust = cust_res.scalar_one_or_none()
    if cust is not None and cust.human_takeover:
        return {
            "reply_text": "",
            "matched_rule_id": "",
            "matched_rule_name": "人工接管静默中",
            "action_type": "skip",
            "action_params": {},
            "escalate": True,
            "source": "human_takeover",
            "reason": f"客户「{cust.customer_name}」当前处于人工接管静默列表（{cust.takeover_reason or '人工跟进中'}），AI 已暂停自动回复",
        }

    rules_res = await session.execute(
        select(ServiceScriptRule)
        .where(ServiceScriptRule.subscription_id == sub.id, ServiceScriptRule.enabled.is_(True))
        .order_by(ServiceScriptRule.priority.desc())
    )
    rules = list(rules_res.scalars().all())
    db_hist = await get_customer_history(session, subscription_id=sub.id, customer_name=req.customer_name.strip(), limit=4)
    merged_hist = (db_hist + list(req.history or []))[-8:]
    result = await generate_official_agent_reply(
        sub=sub,
        rules=rules,
        customer_name=req.customer_name,
        incoming_text=req.message,
        history=merged_hist,
        msg_type=req.msg_type,
        is_group=req.is_group,
    )
    return result


class RunWeChatCsRequest(BaseModel):
    dry_run: bool = False
    max_replies: int = Field(default=3, ge=1, le=10)


@router.post("/api/v1/services/wechat-cs/run-now")
async def run_wechat_cs_now(
    req: RunWeChatCsRequest,
    request: Request,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    """Dispatches an immediate real-device WeChat Customer Service patrol & reply task via official Agent."""
    sub, _ = await ensure_wechat_cs_subscription(session, user=user)
    if sub.mode == "external_mcp":
        raise HTTPException(
            status_code=409,
            detail="当前运行模式为「仅自有 Agent (MCP)」，已禁用官方托管巡检；请先在配置中切换为「官方全托管」或「混合模式」",
        )

    ws_hub = request.app.state.ws_hub
    target_dev_id = sub.bound_device_id
    if not target_dev_id or not ws_hub.is_connected(target_dev_id):
        online_ids = ws_hub.connected_device_ids()
        if online_ids:
            target_dev_id = online_ids[0]
        else:
            raise HTTPException(status_code=409, detail="当前没有在线的 Android + ESP32 客服节点，请先在手机 App 开启 Server 托管")

    if device_exec_lock.is_locked(target_dev_id):
        raise HTTPException(
            status_code=409,
            detail=f"设备 {target_dev_id} 当前正由外部 MCP Agent 占用执行中，请稍后再试",
        )

    tenant_id = user.tenant_id or ""
    ag = (
        await session.execute(
            select(AppGroup).where(AppGroup.tenant_id == tenant_id, AppGroup.code == "wechat_cs_agent")
        )
    ).scalar_one_or_none()
    if ag is None and tenant_id:
        ag = AppGroup(
            tenant_id=tenant_id,
            code="wechat_cs_agent",
            name="微信智能客服托管 Agent",
            target_packages=["com.tencent.mm"],
            required_capabilities=["intent", "a11y"],
            policy_json={"preferred_capabilities": ["esp32_touch"], "humanize": "stealth"},
            handler_type="wechat_cs_agent",
            handler_config_json={},
        )
        session.add(ag)
        await session.flush()

    task = Task(
        tenant_id=tenant_id,
        app_group_id=ag.id if ag else "",
        assigned_device_id=target_dev_id,
        status="queued",
        input_payload={
            "subscription_id": sub.id,
            "user_id": user.id,
            "wechat_account_name": sub.wechat_account_name,
            "wechat_clone_slot": sub.wechat_clone_slot,
            "dry_run": req.dry_run,
            "max_replies": req.max_replies,
        },
        max_steps=max(18, req.max_replies * 8),
    )
    session.add(task)
    await session.commit()

    dispatcher = getattr(request.app.state, "dispatcher", None)
    if dispatcher is not None:
        dispatcher.request_dispatch()

    return {
        "task_id": task.id,
        "device_id": target_dev_id,
        "message": f"已派发微信客服任务至设备 {target_dev_id}，可在「执行监控与回放」查看实时步骤截图",
    }


# ==================== Dedicated WeChat Customer Service MCP Endpoint (/mcp/wechat-cs) ====================


async def _authenticate_wechat_cs_mcp(
    request: Request,
    authorization: str | None = Header(default=None),
    x_api_key: str | None = Header(default=None, alias="X-API-Key"),
) -> ServiceSubscription:
    token = ""
    if authorization and authorization.lower().startswith("bearer "):
        token = authorization[7:].strip()
    elif x_api_key:
        token = x_api_key.strip()
    if not token:
        raise HTTPException(status_code=401, detail="Missing WeChat CS MCP token (use Authorization: Bearer tl_mcp_...)")

    token_hash = hash_secret(token)
    db = request.app.state.db
    async with db.session_factory() as session:
        res = await session.execute(
            select(ServiceSubscription).where(
                ServiceSubscription.mcp_token_hash == token_hash,
                ServiceSubscription.service_code == "wechat_cs",
            )
        )
        sub = res.scalar_one_or_none()
        if sub is None:
            raise HTTPException(status_code=401, detail="Invalid WeChat CS MCP token")
        exp = _as_utc(sub.expires_at)
        if sub.status != "active" or (exp and exp < utcnow()):
            raise HTTPException(status_code=403, detail="WeChat CS subscription is paused or expired")
        if sub.mode == "official_agent":
            raise HTTPException(
                status_code=403,
                detail="MODE_DISABLED: 当前订阅处于「官方全托管」模式，已关闭外部 MCP 接入；如需接入自有 Agent 请切换为 MCP 或混合模式",
            )
        return sub


def _extract_agent_identity(request: Request, params: dict[str, Any]) -> tuple[str, str, str, str]:
    """Returns (agent_name, agent_version, client_ip, fingerprint)."""
    xff = (request.headers.get("x-forwarded-for") or "").split(",")[0].strip()
    client_ip = xff or (request.headers.get("x-real-ip") or "").strip() or (request.client.host if request.client else "unknown")
    explicit_id = (
        request.headers.get("x-touchlink-agent-id")
        or request.headers.get("x-agent-id")
        or ""
    ).strip()
    user_agent = (request.headers.get("user-agent") or "").strip()
    client_info = params.get("clientInfo") if isinstance(params.get("clientInfo"), dict) else {}
    ci_name = str(client_info.get("name") or "").strip()
    ci_ver = str(client_info.get("version") or "").strip()

    agent_name = ci_name or explicit_id or (user_agent.split(" ")[0][:48] if user_agent else "MCP Agent")
    if explicit_id:
        fingerprint = f"explicit:{explicit_id}"
    elif ci_name:
        fingerprint = f"mcp:{ci_name}|{client_ip}"
    else:
        fingerprint = f"http:{user_agent[:80]}|{client_ip}"
    return agent_name, ci_ver, client_ip, fingerprint


async def _acquire_or_verify_agent_slot(
    request: Request,
    sub: ServiceSubscription,
    method: str,
    params: dict[str, Any],
) -> tuple[str, dict[str, Any] | None]:
    """
    Enforce strict 1-subscription = max-1-Agent binding.
    Returns (active_session_id, conflict_error_payload_or_None).
    """
    db = request.app.state.db
    incoming_sid = (request.headers.get("mcp-session-id") or "").strip()
    agent_name, agent_ver, client_ip, fingerprint = _extract_agent_identity(request, params)
    now = utcnow()

    async with db.session_factory() as session:
        db_sub = await session.get(ServiceSubscription, sub.id)
        if db_sub is None:
            raise HTTPException(status_code=404, detail="Subscription not found")

        # 1. Slot is completely free -> bind this Agent exclusively
        if not db_sub.active_agent_session_id:
            sid = new_id("ags")
            db_sub.active_agent_session_id = sid
            db_sub.active_agent_name = agent_name
            db_sub.active_agent_version = agent_ver
            db_sub.active_agent_fingerprint = fingerprint
            db_sub.active_agent_ip = client_ip
            db_sub.active_agent_connected_at = now
            db_sub.active_agent_last_seen_at = now
            db_sub.active_agent_last_method = method
            db_sub.active_agent_last_status = "ok"
            db_sub.active_agent_last_error = ""
            db_sub.active_agent_call_count = 0
            _push_agent_event(
                sub.id,
                event="connected",
                status="ok",
                detail=f"Agent「{agent_name}」已独占接入 ({client_ip})",
                db_sub=db_sub,
            )
            await session.commit()
            return sid, None

        # 2. Slot is occupied -> verify whether caller is the SAME Agent or a 2nd conflicting Agent
        is_same_session = bool(incoming_sid and incoming_sid == db_sub.active_agent_session_id)
        is_same_fingerprint = bool(fingerprint and db_sub.active_agent_fingerprint == fingerprint)
        same_client_no_sid = (not incoming_sid) and is_same_fingerprint

        if is_same_session:
            db_sub.active_agent_last_seen_at = now
            db_sub.active_agent_last_method = method
            db_sub.active_agent_ip = client_ip
            if method == "initialize" and agent_name:
                db_sub.active_agent_name = agent_name
                if agent_ver:
                    db_sub.active_agent_version = agent_ver
            await session.commit()
            return db_sub.active_agent_session_id, None

        if method == "initialize" and same_client_no_sid:
            new_sid = new_id("ags")
            db_sub.active_agent_session_id = new_sid
            db_sub.active_agent_name = agent_name
            if agent_ver:
                db_sub.active_agent_version = agent_ver
            db_sub.active_agent_ip = client_ip
            db_sub.active_agent_last_seen_at = now
            db_sub.active_agent_last_method = method
            db_sub.active_agent_last_status = "ok"
            db_sub.active_agent_last_error = ""
            _push_agent_event(
                sub.id,
                event="reconnected",
                status="ok",
                detail=f"Agent「{agent_name}」已重新建立会话",
                db_sub=db_sub,
            )
            await session.commit()
            return new_sid, None

        if same_client_no_sid:
            db_sub.active_agent_last_seen_at = now
            db_sub.active_agent_last_method = method
            await session.commit()
            return db_sub.active_agent_session_id, None

        # 3. Conflict! A second Agent tried to use an occupied 1/1 subscription slot
        st = dict(db_sub.stats_json or {})
        st["rejected_agent_attempts"] = int(st.get("rejected_agent_attempts", 0)) + 1
        db_sub.stats_json = st
        _push_agent_event(
            sub.id,
            event="rejected",
            status="error",
            detail=f"已拦截第 2 个 Agent「{agent_name}」({client_ip})：当前名额由「{db_sub.active_agent_name}」独占",
            db_sub=db_sub,
        )
        await session.commit()
        return "", {
            "code": -32009,
            "message": (
                f"该订阅已接入 Agent「{db_sub.active_agent_name}」(会话 {db_sub.active_agent_session_id[:12]}...)，"
                "每个订阅仅允许同时接入 1 个 Agent。请先在 TouchLink 控制台断开当前 Agent 或重置 MCP 密钥后再接入新 Agent。"
            ),
            "data": {
                "error_code": "AGENT_SLOT_OCCUPIED",
                "slot_limit": 1,
                "active_agent_name": db_sub.active_agent_name,
                "active_agent_session_id": db_sub.active_agent_session_id,
                "active_agent_connected_at": db_sub.active_agent_connected_at.isoformat() if db_sub.active_agent_connected_at else None,
            },
        }


@router.delete("/mcp/wechat-cs")
async def wechat_cs_mcp_disconnect(
    request: Request,
    sub: ServiceSubscription = Depends(_authenticate_wechat_cs_mcp),
):
    """MCP Streamable HTTP (2025-03-26) session teardown: releases the exclusive Agent slot."""
    incoming_sid = (request.headers.get("mcp-session-id") or "").strip()
    db = request.app.state.db
    async with db.session_factory() as session:
        db_sub = await session.get(ServiceSubscription, sub.id)
        if db_sub and db_sub.active_agent_session_id:
            if incoming_sid and incoming_sid != db_sub.active_agent_session_id:
                raise HTTPException(status_code=409, detail="Mcp-Session-Id does not match the active bound Agent")
            prev = db_sub.active_agent_name or db_sub.active_agent_session_id
            _clear_agent_binding(db_sub)
            _push_agent_event(
                sub.id,
                event="disconnected",
                status="ok",
                detail=f"Agent「{prev}」主动断开会话，名额已释放",
                db_sub=db_sub,
            )
            await session.commit()
    return Response(status_code=204)


@router.post("/mcp/wechat-cs")
async def wechat_cs_mcp_endpoint(
    request: Request,
    sub: ServiceSubscription = Depends(_authenticate_wechat_cs_mcp),
):
    """
    Dedicated Streamable HTTP MCP (2025-03-26) endpoint for external Agents
    (SuperWagie / Claude / Cursor / Dify / Coze / Custom Agents) to operate WeChat Customer Service
    through the user's bound Android + ESP32-S3 device.
    """
    try:
        body = await request.json()
    except Exception:
        return JSONResponse({"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": "Parse error"}})

    if not isinstance(body, dict):
        return JSONResponse({"jsonrpc": "2.0", "id": None, "error": {"code": -32600, "message": "Invalid Request"}})

    req_id = body.get("id")
    method = str(body.get("method") or "")
    params = body.get("params") if isinstance(body.get("params"), dict) else {}

    session_id, conflict_err = await _acquire_or_verify_agent_slot(request, sub, method, params)
    if conflict_err is not None:
        return JSONResponse(
            status_code=409,
            content={"jsonrpc": "2.0", "id": req_id, "error": conflict_err},
        )

    resp_headers = {"Mcp-Session-Id": session_id}

    if method.startswith("notifications/"):
        return Response(status_code=202, headers=resp_headers)

    if method == "initialize":
        return JSONResponse(
            content={
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {
                    "protocolVersion": MCP_PROTOCOL_VERSION,
                    "capabilities": {"tools": {"listChanged": False}},
                    "serverInfo": {"name": "touchlink-wechat-cs-mcp", "version": "0.6.0"},
                },
            },
            headers=resp_headers,
        )

    if method == "ping":
        return JSONResponse(content={"jsonrpc": "2.0", "id": req_id, "result": {}}, headers=resp_headers)

    if method == "tools/list":
        return JSONResponse(
            content={"jsonrpc": "2.0", "id": req_id, "result": {"tools": WECHAT_CS_MCP_TOOLS}},
            headers=resp_headers,
        )

    if method == "tools/call":
        tool_name = str(params.get("name") or "")
        args = params.get("arguments") if isinstance(params.get("arguments"), dict) else {}
        live = _get_live_state(sub.id)
        t0 = time.monotonic()
        live["in_flight"] = int(live.get("in_flight") or 0) + 1
        live["current_tool"] = tool_name
        live["started_at"] = utcnow().isoformat()
        is_err = False
        err_msg = ""
        try:
            result = await _dispatch_wechat_cs_mcp_tool(request, sub, tool_name, args)
            is_err = bool(result.get("isError"))
            if is_err and result.get("content"):
                err_msg = str(result["content"][0].get("text") or "")[:240]
            return JSONResponse(content={"jsonrpc": "2.0", "id": req_id, "result": result}, headers=resp_headers)
        except Exception as exc:
            is_err = True
            err_msg = str(exc)[:240]
            raise
        finally:
            dur_ms = int((time.monotonic() - t0) * 1000)
            live["in_flight"] = max(0, int(live.get("in_flight") or 1) - 1)
            if live["in_flight"] == 0:
                live["current_tool"] = ""
                live["started_at"] = None
            live["last_duration_ms"] = dur_ms
            async with request.app.state.db.session_factory() as session:
                db_sub = await session.get(ServiceSubscription, sub.id)
                _push_agent_event(
                    sub.id,
                    event="tool_call",
                    tool=tool_name,
                    status="error" if is_err else "ok",
                    duration_ms=dur_ms,
                    detail=err_msg if is_err else f"执行 {tool_name} 完成",
                    db_sub=db_sub,
                )
                if db_sub is not None and db_sub.active_agent_session_id == session_id:
                    db_sub.active_agent_last_seen_at = utcnow()
                    db_sub.active_agent_last_method = "tools/call"
                    db_sub.active_agent_last_tool = tool_name
                    db_sub.active_agent_last_status = "error" if is_err else "ok"
                    db_sub.active_agent_last_error = err_msg
                    db_sub.active_agent_call_count = int(db_sub.active_agent_call_count or 0) + 1
                await session.commit()

    return JSONResponse(
        content={"jsonrpc": "2.0", "id": req_id, "error": {"code": -32601, "message": f"Method not found: {method}"}},
        headers=resp_headers,
    )


async def _open_wechat_and_handle_clone(ws_hub, dev_id: str, clone_slot: str) -> dict[str, Any]:
    """Opens WeChat on the bound device and cleanly resolves dual-app picker if shown."""
    await ws_hub.rpc_call(
        dev_id,
        "action.execute",
        {"action": {"type": "open_app", "package": "com.tencent.mm"}, "executor": "auto", "fallback": "esp32", "humanize": "stealth"},
    )
    await asyncio.sleep(0.9)
    obs = await ws_hub.rpc_call(
        dev_id,
        "device.observe",
        {"include_tree": True, "include_screenshot": False, "som_overlay": False, "max_nodes": 100},
    )
    dual_tap = find_dual_app_choice(obs, clone_slot=clone_slot)
    if dual_tap is not None:
        await ws_hub.rpc_call(
            dev_id,
            "action.execute",
            {"action": {"type": "tap", "x": dual_tap[0], "y": dual_tap[1]}, "executor": "auto", "fallback": "esp32", "humanize": "stealth"},
        )
        await asyncio.sleep(1.0)
        obs = await ws_hub.rpc_call(
            dev_id,
            "device.observe",
            {"include_tree": True, "include_screenshot": False, "som_overlay": False, "max_nodes": 100},
        )
    return obs if isinstance(obs, dict) else {}


async def _smart_open_customer_chat(ws_hub, dev_id: str, clone_slot: str, customer_name: str) -> tuple[bool, str, dict[str, Any]]:
    """
    Opens WeChat, handles dual-app picker, locates Search via A11y, searches `customer_name`,
    picks the matching result row, and verifies the opened chat title to prevent mis-sending.
    """
    home_obs = await _open_wechat_and_handle_clone(ws_hub, dev_id, clone_slot)
    sx, sy = find_search_button(home_obs)
    await ws_hub.rpc_call(
        dev_id,
        "action.execute",
        {"action": {"type": "tap", "x": sx, "y": sy}, "executor": "auto", "fallback": "esp32", "humanize": "stealth"},
    )
    await asyncio.sleep(0.6)
    search_obs = await ws_hub.rpc_call(
        dev_id,
        "device.observe",
        {"include_tree": True, "include_screenshot": False, "som_overlay": False, "max_nodes": 80},
    )
    ix, iy = find_search_input(search_obs)
    await ws_hub.rpc_call(
        dev_id,
        "action.execute",
        {
            "action": {"type": "set_text", "x": ix, "y": iy, "text": customer_name, "clear_first": True, "submit": False},
            "executor": "auto",
            "fallback": "esp32",
            "humanize": "stealth",
        },
    )
    await asyncio.sleep(0.8)
    res_obs = await ws_hub.rpc_call(
        dev_id,
        "device.observe",
        {"include_tree": True, "include_screenshot": False, "som_overlay": False, "max_nodes": 120},
    )
    row = find_search_result_row(res_obs, customer_name)
    if row is None:
        if isinstance(res_obs, dict) and (res_obs.get("nodes") or []):
            return False, f"搜索结果中未找到客户「{customer_name}」，已中止以防误发", res_obs
        rx, ry = 420, 235
    else:
        rx, ry = row[0], row[1]

    await ws_hub.rpc_call(
        dev_id,
        "action.execute",
        {"action": {"type": "tap", "x": rx, "y": ry}, "executor": "auto", "fallback": "esp32", "humanize": "stealth"},
    )
    await asyncio.sleep(0.8)
    chat_obs = await ws_hub.rpc_call(
        dev_id,
        "device.observe",
        {"include_tree": True, "include_screenshot": False, "som_overlay": False, "max_nodes": 120},
    )
    verified, detected_title = verify_chat_title(chat_obs, customer_name)
    if not verified and detected_title:
        return False, f"打开的聊天窗口标题为「{detected_title}」，与目标客户「{customer_name}」不符，已中止防误发", chat_obs
    return True, "", chat_obs if isinstance(chat_obs, dict) else {}


async def _dispatch_wechat_cs_mcp_tool(
    request: Request,
    sub: ServiceSubscription,
    name: str,
    args: dict[str, Any],
) -> dict[str, Any]:
    db = request.app.state.db
    ws_hub = request.app.state.ws_hub
    webhooks = getattr(request.app.state, "webhooks", None)

    def ok_json(data: Any) -> dict[str, Any]:
        return {"content": [{"type": "text", "text": json.dumps(data, ensure_ascii=False, indent=2)}], "isError": False}

    def err_text(msg: str) -> dict[str, Any]:
        return {"content": [{"type": "text", "text": msg}], "isError": True}

    # Record MCP tool call counter
    async with db.session_factory() as session:
        db_sub = await session.get(ServiceSubscription, sub.id)
        if db_sub is not None:
            st = dict(db_sub.stats_json or {})
            st["mcp_calls"] = int(st.get("mcp_calls", 0)) + 1
            db_sub.stats_json = st
            await session.commit()

    if name == "wechat_cs_get_profile":
        async with db.session_factory() as session:
            fresh_sub = await session.get(ServiceSubscription, sub.id) or sub
            dev = await session.get(Device, fresh_sub.bound_device_id) if fresh_sub.bound_device_id else None
        online = bool(fresh_sub.bound_device_id and ws_hub.is_connected(fresh_sub.bound_device_id))
        return ok_json(_serialize_sub(fresh_sub, dev, online, request=request))

    if name == "wechat_cs_list_rules":
        only_enabled = bool(args.get("only_enabled", True))
        async with db.session_factory() as session:
            q = select(ServiceScriptRule).where(ServiceScriptRule.subscription_id == sub.id)
            if only_enabled:
                q = q.where(ServiceScriptRule.enabled.is_(True))
            q = q.order_by(ServiceScriptRule.priority.desc())
            rules = [_serialize_rule(r) for r in (await session.execute(q)).scalars().all()]
        return ok_json({"wechat_account": sub.wechat_account_name, "count": len(rules), "rules": rules})

    if name == "wechat_cs_match_rule":
        msg = str(args.get("message") or "").strip()
        if not msg:
            return err_text("message is required")
        async with db.session_factory() as session:
            rules = list(
                (
                    await session.execute(
                        select(ServiceScriptRule)
                        .where(ServiceScriptRule.subscription_id == sub.id, ServiceScriptRule.enabled.is_(True))
                        .order_by(ServiceScriptRule.priority.desc())
                    )
                ).scalars().all()
            )
        hit = match_customer_message(message=msg, rules=rules, escalation_keywords=sub.escalation_keywords or [])
        return ok_json(
            {
                "matched": hit["matched"],
                "escalate": hit["escalate"],
                "rule_name": hit["rule_name"],
                "action_type": hit["action_type"],
                "action_params": hit["action_params"],
                "reply_text": hit["reply_text"],
                "reason": hit["reason"],
            }
        )

    if name == "wechat_cs_list_customers":
        only_takeover = bool(args.get("only_takeover", False))
        q_str = str(args.get("query") or "").strip()
        async with db.session_factory() as session:
            stmt = select(WeChatCsCustomer).where(WeChatCsCustomer.subscription_id == sub.id)
            if only_takeover:
                stmt = stmt.where(WeChatCsCustomer.human_takeover.is_(True))
            if q_str:
                stmt = stmt.where(WeChatCsCustomer.customer_name.ilike(f"%{q_str}%"))
            stmt = stmt.order_by(WeChatCsCustomer.human_takeover.desc(), WeChatCsCustomer.updated_at.desc()).limit(100)
            rows = (await session.execute(stmt)).scalars().all()
        return ok_json({"count": len(rows), "customers": [_serialize_customer(c) for c in rows]})

    if name == "wechat_cs_set_customer_state":
        cname = str(args.get("customer_name") or "").strip()
        if not cname:
            return err_text("customer_name is required")
        async with db.session_factory() as session:
            db_sub = await session.get(ServiceSubscription, sub.id) or sub
            cust = await get_or_create_customer(session, sub=db_sub, customer_name=cname)
            if "human_takeover" in args and args["human_takeover"] is not None:
                set_customer_takeover(
                    cust,
                    enabled=bool(args["human_takeover"]),
                    reason=str(args.get("takeover_reason") or "由外部 MCP Agent 设置"),
                )
            if isinstance(args.get("tags"), list):
                apply_customer_tags(cust, [str(t) for t in args["tags"]])
            await session.commit()
            return ok_json({"ok": True, "customer": _serialize_customer(cust)})

    if name == "wechat_cs_get_chat_history":
        cname = str(args.get("customer_name") or "").strip()
        if not cname:
            return err_text("customer_name is required")
        limit = max(1, min(30, int(args.get("limit") or 10)))
        async with db.session_factory() as session:
            history = await get_customer_history(session, subscription_id=sub.id, customer_name=cname, limit=limit)
        return ok_json({"customer_name": cname, "turns": len(history), "history": history})

    if name == "wechat_cs_log_escalation":
        cname = str(args.get("customer_name") or "微信客户").strip()
        inc = str(args.get("incoming_text") or "").strip()
        reason = str(args.get("reason") or "外部 Agent 触发转人工").strip()
        async with db.session_factory() as session:
            db_sub = await session.get(ServiceSubscription, sub.id) or sub
            cust = await get_or_create_customer(session, sub=db_sub, customer_name=cname)
            set_customer_takeover(cust, enabled=True, reason=reason)
            notify_notes = await dispatch_escalation_notifications(
                sub=db_sub,
                customer_name=cname,
                incoming_text=inc,
                reason=reason,
                webhooks=webhooks,
            )
            detail = "已开启人工接管静默" + (f"；通知:{','.join(notify_notes)}" if notify_notes else "")
            session.add(
                WeChatCsEventLog(
                    subscription_id=sub.id,
                    user_id=sub.user_id,
                    device_id=sub.bound_device_id,
                    actor="external_mcp",
                    customer_name=cname,
                    incoming_text=inc,
                    reply_text=f"[转人工原因] {reason}",
                    matched_rule_name="MCP 人工接管",
                    action_taken="escalate_human",
                    action_detail=detail,
                    status="escalated",
                )
            )
            st = dict(db_sub.stats_json or {})
            st["escalations"] = int(st.get("escalations", 0)) + 1
            db_sub.stats_json = st
            await session.commit()
        return ok_json({"ok": True, "escalated": True, "human_takeover": True, "customer_name": cname, "reason": reason, "detail": detail})

    # Live device actions below require an online bound device & device mutex
    dev_id = sub.bound_device_id
    if not dev_id or not ws_hub.is_connected(dev_id):
        online_ids = ws_hub.connected_device_ids()
        if online_ids:
            dev_id = online_ids[0]
        else:
            return err_text("绑定的客服手机当前不在线，请先在手机 App 开启 Server 托管并保持蓝牙连接 ESP32")

    # Prevent colliding with an active official patrol task on the same phone
    dispatcher = getattr(request.app.state, "dispatcher", None)
    if dispatcher is not None and dev_id in getattr(dispatcher, "_device_to_task", {}):
        return err_text(f"设备 {dev_id} 当前正在执行官方托管巡检任务，请几秒后重试")

    try:
        async with device_exec_lock.hold(dev_id, f"mcp:{sub.id}"):
            if name == "wechat_cs_check_unread":
                include_ss = bool(args.get("include_screenshot", True))
                await _open_wechat_and_handle_clone(ws_hub, dev_id, sub.wechat_clone_slot)
                obs = await ws_hub.rpc_call(
                    dev_id,
                    "device.observe",
                    {"include_tree": True, "include_screenshot": include_ss, "som_overlay": True, "max_nodes": 120},
                )
                content: list[dict[str, Any]] = [
                    {
                        "type": "text",
                        "text": json.dumps(
                            {
                                "device_id": dev_id,
                                "wechat_account": sub.wechat_account_name,
                                "package": obs.get("package"),
                                "nodes_sample": (obs.get("nodes") or [])[:40],
                            },
                            ensure_ascii=False,
                        ),
                    }
                ]
                if include_ss and obs.get("screenshot_b64"):
                    content.append({"type": "image", "data": obs["screenshot_b64"], "mimeType": "image/jpeg"})
                return {"content": content, "isError": False}

            if name == "wechat_cs_open_and_read_chat":
                cname = str(args.get("customer_name") or "").strip()
                if not cname:
                    return err_text("customer_name is required")
                include_ss = bool(args.get("include_screenshot", True))
                ok, err_reason, _ = await _smart_open_customer_chat(ws_hub, dev_id, sub.wechat_clone_slot, cname)
                if not ok:
                    return err_text(err_reason)
                obs = await ws_hub.rpc_call(
                    dev_id,
                    "device.observe",
                    {"include_tree": True, "include_screenshot": include_ss, "som_overlay": True, "max_nodes": 120},
                )
                content = [{"type": "text", "text": json.dumps({"device_id": dev_id, "customer_name": cname, "nodes": (obs.get("nodes") or [])[:50]}, ensure_ascii=False)}]
                if include_ss and obs.get("screenshot_b64"):
                    content.append({"type": "image", "data": obs["screenshot_b64"], "mimeType": "image/jpeg"})
                return {"content": content, "isError": False}

            if name == "wechat_cs_send_reply":
                cname = str(args.get("customer_name") or "").strip()
                reply = str(args.get("reply_text") or "").strip()
                incoming = str(args.get("incoming_text") or "").strip()
                rule_name = str(args.get("matched_rule_name") or "外部 Agent 回复").strip()
                if not cname or not reply:
                    return err_text("customer_name and reply_text are required")

                ok, err_reason, chat_obs = await _smart_open_customer_chat(ws_hub, dev_id, sub.wechat_clone_slot, cname)
                if not ok:
                    return err_text(err_reason)
                input_pos, send_pos = find_chat_input_and_send(chat_obs)
                await ws_hub.rpc_call(
                    dev_id,
                    "action.execute",
                    {
                        "action": {"type": "set_text", "x": input_pos[0], "y": input_pos[1], "text": reply, "clear_first": False, "submit": False},
                        "executor": "auto",
                        "fallback": "esp32",
                        "humanize": "stealth",
                    },
                )
                await asyncio.sleep(0.4)
                await ws_hub.rpc_call(
                    dev_id,
                    "action.execute",
                    {"action": {"type": "tap", "x": send_pos[0], "y": send_pos[1]}, "executor": "auto", "fallback": "esp32", "humanize": "stealth"},
                )

                async with db.session_factory() as session:
                    db_sub = await session.get(ServiceSubscription, sub.id)
                    if db_sub:
                        cust = await get_or_create_customer(session, sub=db_sub, customer_name=cname)
                        if incoming:
                            cust.last_incoming_hash = compute_message_hash(cname, incoming)
                            cust.last_incoming_text = incoming
                        cust.last_reply_text = reply
                        cust.last_message_at = utcnow()
                        cust.message_count = int(cust.message_count or 0) + 1
                        st = dict(db_sub.stats_json or {})
                        st["replies_sent"] = int(st.get("replies_sent", 0)) + 1
                        db_sub.stats_json = st
                    session.add(
                        WeChatCsEventLog(
                            subscription_id=sub.id,
                            user_id=sub.user_id,
                            device_id=dev_id,
                            actor="external_mcp",
                            customer_name=cname,
                            incoming_text=incoming,
                            reply_text=reply,
                            matched_rule_name=rule_name,
                            action_taken="reply_text",
                            status="replied",
                        )
                    )
                    await session.commit()
                return ok_json({"ok": True, "device_id": dev_id, "customer_name": cname, "reply_text": reply})

            if name == "wechat_cs_execute_action":
                action = args.get("action")
                if not isinstance(action, dict):
                    return err_text("action object is required")
                humanize = str(args.get("humanize") or "stealth")
                res = await ws_hub.rpc_call(
                    dev_id,
                    "action.execute",
                    {"action": action, "executor": "auto", "fallback": "esp32", "humanize": humanize},
                )
                return ok_json({"ok": True, "device_id": dev_id, "result": res})
    except RuntimeError as exc:
        if str(exc).startswith("DEVICE_BUSY:"):
            return err_text(f"设备 {dev_id} 当前正在被另一操作占用，请稍后重试")
        return err_text(f"执行真机工具失败: {exc}")
    except Exception as exc:
        return err_text(f"执行微信客服工具 {name} 失败: {exc}")

    return err_text(f"Unknown WeChat CS MCP tool: {name}")
