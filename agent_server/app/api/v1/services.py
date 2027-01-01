from __future__ import annotations

import asyncio
from collections import deque
from datetime import timedelta
import csv
import io
import json
import re
import time
from typing import Any

from fastapi import APIRouter, Depends, Header, HTTPException, Query, Request, Response
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field, StrictBool, StrictInt, StrictStr
from sqlalchemy import func, or_, select, text
from sqlalchemy.ext.asyncio import AsyncSession

from app.services.wechat_attachments import AttachmentInput, MAX_WIRE
from app.config import settings
from app.core.auth import get_current_user, get_db_session, get_optional_user
from app.core.security import generate_token, hash_secret
from app.gateway.ws_hub import RpcCallError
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
    WeChatCsInboundEvent,
    WeChatCsOutboundMessage,
    new_id,
    resolve_device_type,
    utcnow,
)
from app.services.wechat_cs_channel import (
    RESERVED_CHANNEL_CAPABILITIES,
    WECHAT_PACKAGE,
    append_channel_event,
    apply_customer_takeover_or_release,
    assert_reconcile_obs_source_and_isolation,
    cancel_stale_outbound_for_binding,
    evaluate_subscription_wechat_login_state,
    execute_idempotent_outbound_send,
    ingest_unread_candidates_from_obs,
    open_wechat_and_handle_clone,
    serialize_inbound_event,
    serialize_outbound_message,
    smart_open_customer_chat,
    validate_bound_device_for_sub,
)
from app.services.wechat_cs_engine import (
    AmbiguousCustomerError,
    CustomerIdentityConflictError,
    apply_customer_tags,
    compute_message_hash,
    dispatch_escalation_notifications,
    ensure_wechat_cs_subscription,
    generate_official_agent_reply,
    get_customer_history,
    get_or_create_customer,
    list_user_wechat_cs_subscriptions,
    match_customer_message,
    record_audit_log,
    redact_sensitive_text,
    resolve_user_wechat_cs_subscription,
    set_customer_takeover,
    validate_device_and_slot_binding,
)
from app.services.wechat_cs_superbots import (
    authenticate_superbots_channel_token,
    has_active_superbots_grant,
    has_pending_superbots_approval,
    invalidate_superbots_grants_for_sub,
)
from app.services.wechat_ui_locator import (
    device_exec_lock,
    find_unread_candidates_from_a11y,
    unwrap_observation,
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
        "description": "通过 TouchLink 软硬协同（智能节点定位 + ESP32 物理 HID）校验目标窗口、绑定版本与人工接管状态后向指定微信客户发送回复，支持请求幂等与发送后界面气泡核实，并写入脱敏审计日志。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "customer_name": {"type": "string", "description": "客户昵称/备注"},
                "customer_ref": {"type": "string", "default": "", "description": "可选：稳定客户引用，格式 stable:<微信号>"},
                "stable_contact_id": {"type": "string", "default": "", "description": "可选：已核实客户微信号"},
                "reply_text": {"type": "string", "description": "要发送给客户的回复内容"},
                "incoming_text": {"type": "string", "default": "", "description": "可选：对应客户原消息（用于写入脱敏审计日志）"},
                "matched_rule_name": {"type": "string", "default": "", "description": "可选：命中的规则名称"},
                "client_request_id": {"type": "string", "default": "", "description": "可选：幂等请求号，防止重发"},
                "expected_binding_version": {"type": "integer", "description": "可选：期望的账号绑定版本号"},
                "expected_takeover_version": {"type": "integer", "description": "可选：期望的人工接管版本号"},
                "expected_last_inbound_seq": {"type": "integer", "description": "可选：期望的最新入站消息游标"},
            },
            "required": ["reply_text"],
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
    ws_hub=None,
) -> dict[str, Any]:
    now = utcnow()
    exp = _as_utc(sub.expires_at)
    active_valid = sub.status == "active" and (exp is None or exp > now)
    channel_type = getattr(sub, "channel_type", "device_wechat") or "device_wechat"
    eff_ws_hub = ws_hub if ws_hub is not None else (getattr(request.app.state, "ws_hub", None) if request is not None else None)
    login_snap = evaluate_subscription_wechat_login_state(device, eff_ws_hub, sub)
    return {
        "id": sub.id,
        "tenant_id": getattr(sub, "tenant_id", "") or "",
        "service_code": sub.service_code,
        "account_label": getattr(sub, "account_label", "") or sub.wechat_account_name or "默认客服账号",
        "channel_type": channel_type,
        "channel_config": getattr(sub, "channel_config_json", None) or {},
        "channel_capabilities": RESERVED_CHANNEL_CAPABILITIES.get(
            channel_type, RESERVED_CHANNEL_CAPABILITIES["device_wechat"]
        ),
        "plan_id": sub.plan_id,
        "mode": sub.mode,
        "external_reply_only": bool(getattr(sub, "external_reply_only", False)),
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
        "wechat_login_state": login_snap["wechat_login_state"],
        "wechat_login_verified_at": login_snap["verified_at"],
        "wechat_login_expires_at": login_snap["expires_at"],
        "wechat_login_wechat_id": login_snap["verified_wechat_id"],
        "wechat_login_device_id": login_snap["device_id"],
        "active_contact_verification_count": login_snap["active_contact_verification_count"],
        "binding_version": int(getattr(sub, "binding_version", 1) or 1),
        "event_seq": int(getattr(sub, "event_seq", 0) or 0),
        "consumer_cursor_seq": int(getattr(sub, "consumer_cursor_seq", 0) or 0),
        "needs_unread_reconcile": bool(getattr(sub, "needs_unread_reconcile", False)),
        "last_notification_at": sub.last_notification_at.isoformat() if getattr(sub, "last_notification_at", None) else None,
        "last_device_disconnect_at": sub.last_device_disconnect_at.isoformat() if getattr(sub, "last_device_disconnect_at", None) else None,
        "last_device_reconnect_at": sub.last_device_reconnect_at.isoformat() if getattr(sub, "last_device_reconnect_at", None) else None,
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
        "subscription_id": l.subscription_id,
        "device_id": l.device_id,
        "actor": l.actor,
        "customer_name": l.customer_name,
        "incoming_text": redact_sensitive_text(l.incoming_text),
        "reply_text": redact_sensitive_text(l.reply_text),
        "matched_rule_name": l.matched_rule_name,
        "action_taken": l.action_taken,
        "action_detail": redact_sensitive_text(getattr(l, "action_detail", "") or ""),
        "msg_type": getattr(l, "msg_type", "text") or "text",
        "is_group": bool(getattr(l, "is_group", False)),
        "status": l.status,
        "client_request_id": getattr(l, "client_request_id", "") or "",
        "outbound_id": getattr(l, "outbound_id", "") or "",
        "binding_version": int(getattr(l, "binding_version", 1) or 1),
        "redacted": bool(getattr(l, "redacted", True)),
        "created_at": l.created_at.isoformat() if l.created_at else None,
    }


def _serialize_customer(c: WeChatCsCustomer) -> dict[str, Any]:
    stable_id = getattr(c, "stable_contact_id", "") or ""
    stable_verified = bool(getattr(c, "stable_contact_verified", False))
    return {
        "id": c.id,
        "subscription_id": c.subscription_id,
        "customer_name": c.customer_name,
        "customer_key": getattr(c, "customer_key", "") or "",
        "stable_contact_id": stable_id,
        "stable_contact_verified": stable_verified,
        "stable_contact_binding_version": int(getattr(c, "stable_contact_binding_version", 0) or 0),
        "customer_ref": f"stable:{stable_id}" if (stable_verified and stable_id) else "",
        "is_group": bool(c.is_group),
        "tags": c.tags_json or [],
        "human_takeover": bool(c.human_takeover),
        "takeover_reason": c.takeover_reason or "",
        "takeover_at": c.takeover_at.isoformat() if c.takeover_at else None,
        "takeover_version": int(getattr(c, "takeover_version", 0) or 0),
        "assigned_owner": getattr(c, "assigned_owner", "") or "",
        "last_inbound_seq": int(getattr(c, "last_inbound_seq", 0) or 0),
        "last_inbound_at": c.last_inbound_at.isoformat() if getattr(c, "last_inbound_at", None) else None,
        "last_incoming_text": c.last_incoming_text or "",
        "last_reply_text": c.last_reply_text or "",
        "last_message_at": c.last_message_at.isoformat() if c.last_message_at else None,
        "message_count": int(c.message_count or 0),
        "updated_at": c.updated_at.isoformat() if c.updated_at else None,
    }


async def _ensure_sub_for_user(
    session: AsyncSession,
    *,
    user: User,
    subscription_id: str | None = None,
) -> tuple[ServiceSubscription, str]:
    try:
        return await ensure_wechat_cs_subscription(
            session,
            user=user,
            subscription_id=subscription_id.strip() if subscription_id else None,
        )
    except LookupError as exc:
        raise HTTPException(status_code=404, detail="微信客服实例不存在") from exc
    except PermissionError as exc:
        raise HTTPException(status_code=403, detail="无权访问该微信客服实例") from exc


@router.get("/api/v1/services/catalog")
async def get_official_services_catalog():
    return {"items": OFFICIAL_SERVICES_CATALOG}


class CreateWeChatCsInstanceRequest(BaseModel):
    account_label: str = Field(default="", max_length=128)
    wechat_account_name: str = Field(default="", max_length=128)
    wechat_id: str = Field(default="", max_length=128)
    wechat_clone_slot: str = Field(default="primary")  # primary | clone
    bound_device_id: str = Field(default="", max_length=64)
    mode: str = Field(default="hybrid")  # official_agent | external_mcp | hybrid
    external_reply_only: bool | None = None
    channel_type: str = Field(default="device_wechat")


@router.get("/api/v1/services/wechat-cs/instances")
async def list_wechat_cs_instances(
    request: Request,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    subs = await list_user_wechat_cs_subscriptions(session, user=user)
    if not subs:
        sub, _ = await _ensure_sub_for_user(session, user=user)
        await session.commit()
        subs = [sub]
    ws_hub = request.app.state.ws_hub
    items = []
    for s in subs:
        dev = await session.get(Device, s.bound_device_id) if s.bound_device_id else None
        ws_online = bool(s.bound_device_id and ws_hub.is_connected(s.bound_device_id))
        items.append(_serialize_sub(s, dev, ws_online, request=request))
    return {"items": items}


@router.post("/api/v1/services/wechat-cs/instances", status_code=201)
async def create_wechat_cs_instance(
    req: CreateWeChatCsInstanceRequest,
    request: Request,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    if req.channel_type not in ("device_wechat",):
        raise HTTPException(
            status_code=400,
            detail="CHANNEL_NOT_ENABLED: 官方企业微信「微信客服」通道当前仅预留接口边界，暂未启用",
        )
    try:
        sub, new_token = await ensure_wechat_cs_subscription(
            session,
            user=user,
            create_new_instance=True,
            account_label=req.account_label,
            bound_device_id=req.bound_device_id,
            wechat_account_name=req.wechat_account_name,
            wechat_id=req.wechat_id,
            wechat_clone_slot=req.wechat_clone_slot,
            mode=req.mode,
            channel_type=req.channel_type,
        )
    except PermissionError as exc:
        raise HTTPException(status_code=403, detail=str(exc)) from exc
    except ValueError as exc:
        raise HTTPException(status_code=409, detail=str(exc)) from exc

    if req.external_reply_only is not None:
        sub.external_reply_only = bool(req.external_reply_only)
    record_audit_log(
        session,
        sub=sub,
        actor="system",
        action_taken="instance_created",
        action_detail=f"创建独立客服实例「{sub.account_label}」slot={sub.wechat_clone_slot} device={sub.bound_device_id or '未绑定'}",
        status="replied",
    )
    await session.commit()
    ws_hub = request.app.state.ws_hub
    dev = await session.get(Device, sub.bound_device_id) if sub.bound_device_id else None
    return {
        "subscription": _serialize_sub(
            sub,
            dev,
            bool(sub.bound_device_id and ws_hub.is_connected(sub.bound_device_id)),
            request=request,
        ),
        "new_mcp_token": new_token or None,
    }


@router.get("/api/v1/services/wechat-cs")
async def get_wechat_cs_workspace(
    request: Request,
    subscription_id: str = "",
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    sub, new_token = await _ensure_sub_for_user(session, user=user, subscription_id=subscription_id)
    await session.commit()

    ws_hub = request.app.state.ws_hub
    all_subs = await list_user_wechat_cs_subscriptions(session, user=user)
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

    instances = []
    for s in all_subs:
        s_dev = await session.get(Device, s.bound_device_id) if s.bound_device_id else None
        s_online = bool(s.bound_device_id and ws_hub.is_connected(s.bound_device_id))
        instances.append(_serialize_sub(s, s_dev, s_online, request=request))

    return {
        "subscription": _serialize_sub(sub, dev, ws_online, request=request),
        "instances": instances,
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
    subscription_id: str | None = None
    account_label: str | None = None
    mode: str | None = None
    external_reply_only: bool | None = None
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
    strict_stable_contact_outbound: bool | None = None


@router.put("/api/v1/services/wechat-cs/config")
async def update_wechat_cs_config(
    req: WeChatCsConfigUpdate,
    request: Request,
    subscription_id: str = "",
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    eff_sub_id = req.subscription_id or subscription_id
    sub, _ = await _ensure_sub_for_user(session, user=user, subscription_id=eff_sub_id)
    await session.refresh(sub, with_for_update=True)

    next_dev = req.bound_device_id.strip() if req.bound_device_id is not None else sub.bound_device_id
    next_slot = req.wechat_clone_slot if req.wechat_clone_slot in ("primary", "clone") else sub.wechat_clone_slot
    next_name = req.wechat_account_name.strip() if req.wechat_account_name is not None else sub.wechat_account_name
    next_wid = req.wechat_id.strip() if req.wechat_id is not None else sub.wechat_id

    binding_changed = (
        next_dev != sub.bound_device_id
        or next_slot != sub.wechat_clone_slot
        or next_name != sub.wechat_account_name
        or next_wid != sub.wechat_id
    )
    if binding_changed and next_dev:
        try:
            await validate_device_and_slot_binding(
                session,
                user=user,
                device_id=next_dev,
                clone_slot=next_slot,
                exclude_sub_id=sub.id,
            )
        except PermissionError as exc:
            raise HTTPException(status_code=403, detail=str(exc)) from exc
        except ValueError as exc:
            raise HTTPException(status_code=409, detail=str(exc)) from exc

    if req.account_label is not None:
        sub.account_label = req.account_label.strip()
    if req.mode in ("official_agent", "external_mcp", "hybrid"):
        sub.mode = req.mode
        if req.external_reply_only is None:
            if req.mode == "external_mcp":
                sub.external_reply_only = True
            else:
                sub.external_reply_only = False
    if req.external_reply_only is not None:
        sub.external_reply_only = bool(req.external_reply_only)
    if req.bound_device_id is not None:
        sub.bound_device_id = next_dev
    if req.wechat_account_name is not None:
        sub.wechat_account_name = next_name
    if req.wechat_id is not None:
        sub.wechat_id = next_wid
    if req.wechat_clone_slot in ("primary", "clone"):
        sub.wechat_clone_slot = next_slot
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
    if req.strict_stable_contact_outbound is not None:
        ch_cfg = dict(sub.channel_config_json or {})
        ch_cfg["strict_stable_contact_outbound"] = bool(req.strict_stable_contact_outbound)
        sub.channel_config_json = ch_cfg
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

    if binding_changed:
        sub.binding_version = int(getattr(sub, "binding_version", 1) or 1) + 1
        sub.require_unread_reconcile()
        cancelled_stale = await cancel_stale_outbound_for_binding(
            session, subscription_id=sub.id, new_binding_version=sub.binding_version
        )
        await append_channel_event(
            session,
            sub=sub,
            event_type="binding_changed",
            direction="system",
            content_text=f"账号绑定更新至 v{sub.binding_version}",
            needs_read_confirm=True,
            meta_json={
                "binding_version": sub.binding_version,
                "bound_device_id": sub.bound_device_id,
                "wechat_clone_slot": sub.wechat_clone_slot,
                "wechat_account_name": sub.wechat_account_name,
                "cancelled_stale_count": cancelled_stale,
            },
        )
        record_audit_log(
            session,
            sub=sub,
            actor="system",
            action_taken="binding_updated",
            action_detail=f"binding_version=v{sub.binding_version}; device={sub.bound_device_id}; slot={sub.wechat_clone_slot}; cancelled_stale={cancelled_stale}",
            status="replied",
        )

    if binding_changed or sub.mode == "official_agent" or not sub.external_reply_only:
        await invalidate_superbots_grants_for_sub(
            session,
            sub,
            reason="binding_changed" if binding_changed else "mode_changed",
        )

    if binding_changed or sub.status != "active":
        from app.services.wechat_cs_channel import clear_persisted_permanent_verifications_on_sub

        clear_persisted_permanent_verifications_on_sub(sub)

    sub.updated_at = utcnow()
    await session.commit()

    ws_hub = request.app.state.ws_hub
    if binding_changed or sub.status != "active":
        ws_hub.clear_wechat_verifications(subscription_id=sub.id)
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
    subscription_id: str | None = None
    wechat_account_name: str = Field(..., min_length=1, max_length=128)
    wechat_id: str = Field(default="", max_length=128)
    wechat_clone_slot: str = Field(default="primary")  # primary | clone
    device_id: str = Field(default="", max_length=64)


@router.post("/api/v1/services/wechat-cs/bind-account")
async def bind_wechat_cs_account_from_app(
    req: BindWeChatAccountRequest,
    request: Request,
    subscription_id: str = "",
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    """Called by Android App (or Console) after the user logs into their customer service WeChat account."""
    eff_sub_id = req.subscription_id or subscription_id
    sub, _ = await _ensure_sub_for_user(session, user=user, subscription_id=eff_sub_id)
    await session.refresh(sub, with_for_update=True)
    next_slot = "clone" if req.wechat_clone_slot == "clone" else "primary"
    next_dev = req.device_id.strip() if req.device_id.strip() else sub.bound_device_id
    if next_dev:
        try:
            await validate_device_and_slot_binding(
                session,
                user=user,
                device_id=next_dev,
                clone_slot=next_slot,
                exclude_sub_id=sub.id,
            )
        except PermissionError as exc:
            raise HTTPException(status_code=403, detail=str(exc)) from exc
        except ValueError as exc:
            raise HTTPException(status_code=409, detail=str(exc)) from exc

    changed = (
        sub.wechat_account_name != req.wechat_account_name.strip()
        or sub.wechat_id != req.wechat_id.strip()
        or sub.wechat_clone_slot != next_slot
        or sub.bound_device_id != next_dev
    )
    sub.wechat_account_name = req.wechat_account_name.strip()
    if not sub.account_label:
        sub.account_label = sub.wechat_account_name
    sub.wechat_id = req.wechat_id.strip()
    sub.wechat_clone_slot = next_slot
    sub.bound_device_id = next_dev
    if changed:
        sub.binding_version = int(getattr(sub, "binding_version", 1) or 1) + 1
        sub.require_unread_reconcile()
        await cancel_stale_outbound_for_binding(
            session, subscription_id=sub.id, new_binding_version=sub.binding_version
        )
        await append_channel_event(
            session,
            sub=sub,
            event_type="binding_changed",
            direction="system",
            content_text=f"微信客服绑定更新至 v{sub.binding_version}",
            needs_read_confirm=True,
            meta_json={
                "binding_version": sub.binding_version,
                "bound_device_id": sub.bound_device_id,
                "wechat_clone_slot": sub.wechat_clone_slot,
                "wechat_account_name": sub.wechat_account_name,
            },
        )
        await invalidate_superbots_grants_for_sub(session, sub, reason="binding_changed")
        from app.services.wechat_cs_channel import clear_persisted_permanent_verifications_on_sub

        clear_persisted_permanent_verifications_on_sub(sub)
    sub.updated_at = utcnow()
    await session.commit()

    ws_hub = request.app.state.ws_hub
    if changed:
        ws_hub.clear_wechat_verifications(subscription_id=sub.id)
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
    subscription_id: str = "",
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    sub, _ = await _ensure_sub_for_user(session, user=user, subscription_id=subscription_id)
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
    record_audit_log(
        session,
        sub=sub,
        actor="system",
        action_taken="mcp_token_rotated",
        action_detail=f"重置实例 {sub.id} MCP 密钥" + (f"并解绑 {prev_agent}" if prev_agent else ""),
        status="replied",
    )
    sub.updated_at = utcnow()
    await session.commit()
    return {
        "subscription_id": sub.id,
        "mcp_token": plaintext,
        "mcp_token_prefix": sub.mcp_token_prefix,
        "mcp_endpoint": _resolve_mcp_endpoint(request),
    }


@router.post("/api/v1/services/wechat-cs/agent/disconnect")
async def disconnect_wechat_cs_agent(
    request: Request,
    subscription_id: str = "",
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    """Force-disconnect the currently bound external MCP Agent and free the exclusive 1/1 slot."""
    sub, _ = await _ensure_sub_for_user(session, user=user, subscription_id=subscription_id)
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
    subscription_id: str | None = None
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
    subscription_id: str = "",
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    sub, _ = await _ensure_sub_for_user(session, user=user, subscription_id=req.subscription_id or subscription_id)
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
    if rule is None or (rule.user_id != user.id and user.role != "admin"):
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
    if rule is None or (rule.user_id != user.id and user.role != "admin"):
        raise HTTPException(status_code=404, detail="规则不存在")
    await session.delete(rule)
    await session.commit()
    return {"ok": True}


@router.get("/api/v1/services/wechat-cs/rules/export")
async def export_wechat_cs_rules(
    subscription_id: str = "",
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    sub, _ = await _ensure_sub_for_user(session, user=user, subscription_id=subscription_id)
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
    return {"version": 1, "subscription_id": sub.id, "exported_at": utcnow().isoformat(), "rules": items}


class ImportRulesRequest(BaseModel):
    subscription_id: str | None = None
    rules: list[ScriptRulePayload] = Field(default_factory=list)
    replace_existing: bool = False


@router.post("/api/v1/services/wechat-cs/rules/import")
async def import_wechat_cs_rules(
    req: ImportRulesRequest,
    subscription_id: str = "",
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    sub, _ = await _ensure_sub_for_user(session, user=user, subscription_id=req.subscription_id or subscription_id)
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
    subscription_id: str = "",
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    sub, _ = await _ensure_sub_for_user(session, user=user, subscription_id=subscription_id)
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
    subscription_id: str | None = None
    customer_name: str = Field(..., min_length=1, max_length=128)
    is_group: bool = False
    human_takeover: bool = False
    takeover_reason: str = ""
    tags: list[str] = Field(default_factory=list)


@router.post("/api/v1/services/wechat-cs/customers", status_code=201)
async def upsert_wechat_cs_customer(
    req: CustomerUpsertPayload,
    subscription_id: str = "",
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    sub, _ = await _ensure_sub_for_user(session, user=user, subscription_id=req.subscription_id or subscription_id)
    cust, _, _ = await apply_customer_takeover_or_release(
        session,
        sub=sub,
        customer_name=req.customer_name,
        enabled=req.human_takeover,
        reason=req.takeover_reason,
        operator=user.username or user.id,
        actor="human_operator",
        is_group=req.is_group,
    )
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
    request: Request,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    from contextlib import nullcontext
    from app.services.wechat_operator_relay import issue_relay_handle_serial_lock

    cust = await session.get(WeChatCsCustomer, customer_id)
    if cust is None or (cust.user_id != user.id and user.role != "admin"):
        raise HTTPException(status_code=404, detail="客户记录不存在")
    sub_id_for_lock = cust.subscription_id
    bind = session.get_bind()
    dialect = bind.dialect.name if bind is not None else ""
    db_obj = getattr(request.app.state, "db", None)
    lock_cm = (
        issue_relay_handle_serial_lock(f"{id(db_obj)}:{sub_id_for_lock}")
        if (dialect == "sqlite" and db_obj is not None and req.human_takeover is not None)
        else nullcontext()
    )
    async with lock_cm:
        if req.human_takeover is not None:
            if dialect == "sqlite" and not session.in_transaction():
                await session.execute(text("BEGIN IMMEDIATE"))
            sub_stmt = (
                select(ServiceSubscription)
                .where(ServiceSubscription.id == sub_id_for_lock)
                .execution_options(populate_existing=True)
            )
            if dialect != "sqlite":
                sub_stmt = sub_stmt.with_for_update()
            sub = (await session.execute(sub_stmt)).scalar_one_or_none()
            cust_stmt = (
                select(WeChatCsCustomer)
                .where(WeChatCsCustomer.id == customer_id)
                .execution_options(populate_existing=True)
            )
            if dialect != "sqlite":
                cust_stmt = cust_stmt.with_for_update()
            cust = (await session.execute(cust_stmt)).scalar_one_or_none() or cust
            if sub is not None:
                cust, _, _ = await apply_customer_takeover_or_release(
                    session,
                    sub=sub,
                    customer_name=cust.customer_name,
                    customer_id=cust.id,
                    enabled=req.human_takeover,
                    reason=req.takeover_reason if req.takeover_reason is not None else cust.takeover_reason,
                    operator=user.username or user.id,
                    actor="human_operator",
                    is_group=bool(cust.is_group),
                )
            else:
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
    subscription_id: str = "",
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    sub, _ = await _ensure_sub_for_user(session, user=user, subscription_id=subscription_id)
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
    subscription_id: str = "",
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    sub, _ = await _ensure_sub_for_user(session, user=user, subscription_id=subscription_id)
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
        ["时间", "实例ID", "客户/群名", "是否群聊", "消息类型", "执行来源", "客户消息(脱敏)", "回复内容(脱敏)", "命中规则", "触发动作", "动作详情(脱敏)", "状态"]
    )
    for l in rows:
        writer.writerow(
            [
                l.created_at.isoformat() if l.created_at else "",
                l.subscription_id,
                l.customer_name,
                "是" if getattr(l, "is_group", False) else "否",
                getattr(l, "msg_type", "text") or "text",
                l.actor,
                redact_sensitive_text(l.incoming_text),
                redact_sensitive_text(l.reply_text),
                l.matched_rule_name,
                l.action_taken,
                redact_sensitive_text(getattr(l, "action_detail", "") or ""),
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
    subscription_id: str | None = None
    customer_name: str = "测试客户"
    message: str = Field(..., min_length=1, max_length=1000)
    is_group: bool = False
    msg_type: str = "text"
    history: list[dict[str, str]] = Field(default_factory=list)


@router.post("/api/v1/services/wechat-cs/simulate")
async def simulate_wechat_cs_reply(
    req: SimulateCsRequest,
    subscription_id: str = "",
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    """Live simulator to test rules, working hours, group chat policy, human takeover, and official Agent reply."""
    sub, _ = await _ensure_sub_for_user(session, user=user, subscription_id=req.subscription_id or subscription_id)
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
    subscription_id: str | None = None
    dry_run: bool = False
    max_replies: int = Field(default=3, ge=1, le=10)


@router.post("/api/v1/services/wechat-cs/run-now")
async def run_wechat_cs_now(
    req: RunWeChatCsRequest,
    request: Request,
    subscription_id: str = "",
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    """Dispatches an immediate real-device WeChat Customer Service patrol & reply task via official Agent."""
    sub, _ = await _ensure_sub_for_user(session, user=user, subscription_id=req.subscription_id or subscription_id)
    if sub.mode == "external_mcp" or getattr(sub, "external_reply_only", False):
        raise HTTPException(
            status_code=409,
            detail="当前运行模式为「仅自有 Agent (MCP) / 纯外部模式」，已禁用官方托管自动回复；请先在配置中切换为「官方全托管」或「混合模式」",
        )

    ws_hub = request.app.state.ws_hub
    valid_dev, err_code, err_detail = await validate_bound_device_for_sub(
        session, ws_hub, sub, require_identity=False
    )
    if not valid_dev:
        raise HTTPException(status_code=409, detail=f"{err_code}: {err_detail}")
    target_dev_id = sub.bound_device_id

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
            "binding_version": int(getattr(sub, "binding_version", 1) or 1),
            "strict_device_id": target_dev_id,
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
    if token.startswith("tl_sb_"):
        raise HTTPException(status_code=403, detail="SuperBots channel token cannot be used on MCP endpoint")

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
        db_sub = (
            await session.execute(
                select(ServiceSubscription)
                .where(ServiceSubscription.id == sub.id)
                .with_for_update()
            )
        ).scalar_one_or_none()
        if db_sub is None:
            raise HTTPException(status_code=404, detail="Subscription not found")

        # 1. Slot is completely free -> bind this Agent exclusively
        if not db_sub.active_agent_session_id:
            if await has_active_superbots_grant(session, db_sub.id):
                st = dict(db_sub.stats_json or {})
                st["rejected_agent_attempts"] = int(st.get("rejected_agent_attempts", 0)) + 1
                db_sub.stats_json = st
                await session.commit()
                return "", {
                    "code": -32009,
                    "message": "该订阅当前已授权给 SuperBots 使用，使用中禁止被其他外部 Agent 抢占。请先在 TouchLink 控制台撤销 SuperBots 授权。",
                    "data": {
                        "error_code": "AGENT_SLOT_OCCUPIED",
                        "slot_limit": 1,
                        "active_agent_name": "SuperBots",
                    },
                }
            if await has_pending_superbots_approval(session, db_sub.id, now=now):
                st = dict(db_sub.stats_json or {})
                st["rejected_agent_attempts"] = int(st.get("rejected_agent_attempts", 0)) + 1
                db_sub.stats_json = st
                await session.commit()
                return "", {
                    "code": -32009,
                    "message": "该订阅已有待领取的 SuperBots 授权，请先在 TouchLink 控制台撤销后再接入其他外部 Agent。",
                    "data": {
                        "error_code": "AGENT_SLOT_OCCUPIED",
                        "slot_limit": 1,
                        "active_agent_name": "SuperBots",
                    },
                }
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
            if "human_takeover" in args and args["human_takeover"] is not None:
                cust, cancelled_cnt, _ = await apply_customer_takeover_or_release(
                    session,
                    sub=db_sub,
                    customer_name=cname,
                    enabled=bool(args["human_takeover"]),
                    reason=str(args.get("takeover_reason") or "由外部 MCP Agent 设置"),
                    operator=db_sub.active_agent_name or "external_mcp",
                    actor="external_mcp",
                )
            else:
                cust = await get_or_create_customer(session, sub=db_sub, customer_name=cname)
                cancelled_cnt = 0
            if isinstance(args.get("tags"), list):
                apply_customer_tags(cust, [str(t) for t in args["tags"]])
            await session.commit()
            return ok_json({"ok": True, "cancelled_queued_count": cancelled_cnt, "customer": _serialize_customer(cust)})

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
            cust, cancelled_cnt, _ = await apply_customer_takeover_or_release(
                session,
                sub=db_sub,
                customer_name=cname,
                enabled=True,
                reason=reason,
                operator=db_sub.active_agent_name or "external_mcp",
                actor="external_mcp",
            )
            notify_notes = await dispatch_escalation_notifications(
                sub=db_sub,
                customer_name=cname,
                incoming_text=inc,
                reason=reason,
                webhooks=webhooks,
            )
            detail = "已开启人工接管静默" + (f"；通知:{','.join(notify_notes)}" if notify_notes else "")
            record_audit_log(
                session,
                sub=db_sub,
                actor="external_mcp",
                device_id=db_sub.bound_device_id,
                customer_name=cname,
                incoming_text=inc,
                reply_text=f"[转人工原因] {reason}",
                matched_rule_name="MCP 人工接管",
                action_taken="escalate_human",
                action_detail=detail,
                status="escalated",
            )
            st = dict(db_sub.stats_json or {})
            st["escalations"] = int(st.get("escalations", 0)) + 1
            db_sub.stats_json = st
            await session.commit()
        return ok_json(
            {
                "ok": True,
                "escalated": True,
                "human_takeover": True,
                "takeover_version": int(cust.takeover_version or 0),
                "cancelled_queued_count": cancelled_cnt,
                "customer_name": cname,
                "reason": reason,
                "detail": detail,
            }
        )

    # Live device actions below require deterministic bound device & ownership checks (NO fallback!)
    async with db.session_factory() as session:
        fresh_sub = await session.get(ServiceSubscription, sub.id) or sub
        valid_dev, dev_err_code, dev_err_msg = await validate_bound_device_for_sub(
            session,
            ws_hub,
            fresh_sub,
            require_identity=(name == "wechat_cs_send_reply"),
        )
    if not valid_dev:
        return err_text(f"{dev_err_code}: {dev_err_msg}")
    dev_id = fresh_sub.bound_device_id

    if name == "wechat_cs_send_reply":
        cname = str(args.get("customer_name") or "").strip()
        cref = str(args.get("customer_ref") or "").strip()
        cstable = str(args.get("stable_contact_id") or "").strip()
        reply = str(args.get("reply_text") or "").strip()
        incoming = str(args.get("incoming_text") or "").strip()
        rule_name = str(args.get("matched_rule_name") or "外部 Agent 回复").strip()
        if (not cname and not cref and not cstable) or not reply:
            return err_text("customer_name (or customer_ref) and reply_text are required")
        client_req_id = str(args.get("client_request_id") or "").strip() or new_id("mcpreq")
        res_send = await execute_idempotent_outbound_send(
            db,
            ws_hub,
            sub=fresh_sub,
            customer_name=cname,
            customer_ref=cref,
            stable_contact_id=cstable,
            reply_text=reply,
            client_request_id=client_req_id,
            incoming_text=incoming,
            matched_rule_name=rule_name,
            actor="external_mcp",
            expected_binding_version=args.get("expected_binding_version"),
            expected_takeover_version=args.get("expected_takeover_version"),
            expected_last_inbound_seq=args.get("expected_last_inbound_seq"),
            verify_ui=True,
            dispatcher=getattr(request.app.state, "dispatcher", None),
            webhooks=webhooks,
        )
        out = res_send.get("outbound") or {}
        if not res_send["ok"]:
            return err_text(f"{res_send['error_code'] or out.get('status', 'FAILED')}: {res_send['error_detail']}")
        return ok_json(
            {
                "ok": True,
                "device_id": dev_id,
                "customer_name": cname,
                "reply_text": reply,
                "client_request_id": client_req_id,
                "outbound_id": out.get("id"),
                "status": out.get("status"),
                "delivery_confidence": out.get("delivery_confidence"),
                "idempotent_replay": res_send["idempotent_replay"],
                "verification": out.get("verification") or {},
            }
        )

    # Prevent colliding with an active official patrol task on the same phone
    dispatcher = getattr(request.app.state, "dispatcher", None)
    if dispatcher is not None and dev_id in getattr(dispatcher, "_device_to_task", {}):
        return err_text(f"DEVICE_BUSY: 设备 {dev_id} 当前正在执行官方托管巡检任务，请几秒后重试")

    try:
        async with device_exec_lock.serial_hold(dev_id, f"mcp:{fresh_sub.id}"):
            if name == "wechat_cs_check_unread":
                include_ss = bool(args.get("include_screenshot", True))
                await open_wechat_and_handle_clone(ws_hub, dev_id, fresh_sub.wechat_clone_slot)
                snap_raw = await ws_hub.call_rpc(
                    dev_id,
                    "observe.snapshot",
                    {"include_tree": True, "include_screenshot": include_ss, "som_overlay": True, "max_nodes": 120},
                )
                obs = unwrap_observation(snap_raw)
                obs_dict = obs if isinstance(obs, dict) else {}
                async with db.session_factory() as session:
                    db_sub = await session.get(ServiceSubscription, fresh_sub.id)
                    ingested = (
                        await ingest_unread_candidates_from_obs(
                            session, sub=db_sub, obs=obs_dict, expected_generation=fresh_sub.reconcile_generation,
                            expected_binding_version=fresh_sub.binding_version,
                        )
                        if db_sub is not None
                        else []
                    )
                    await session.commit()
                content: list[dict[str, Any]] = [
                    {
                        "type": "text",
                        "text": json.dumps(
                            {
                                "device_id": dev_id,
                                "wechat_account": fresh_sub.wechat_account_name,
                                "wechat_clone_slot": fresh_sub.wechat_clone_slot,
                                "binding_version": int(getattr(fresh_sub, "binding_version", 1) or 1),
                                "package": obs_dict.get("pkg") or obs_dict.get("package"),
                                "unread_candidates": ingested,
                                "nodes_sample": (obs_dict.get("nodes") or [])[:40],
                            },
                            ensure_ascii=False,
                        ),
                    }
                ]
                if include_ss and obs_dict.get("screenshot_b64"):
                    content.append({"type": "image", "data": obs_dict["screenshot_b64"], "mimeType": "image/jpeg"})
                return {"content": content, "isError": False}

            if name == "wechat_cs_open_and_read_chat":
                cname = str(args.get("customer_name") or "").strip()
                if not cname:
                    return err_text("customer_name is required")
                include_ss = bool(args.get("include_screenshot", True))
                ok, err_code, err_reason, _ = await smart_open_customer_chat(
                    ws_hub, dev_id, fresh_sub.wechat_clone_slot, cname
                )
                if not ok:
                    return err_text(f"{err_code}: {err_reason}")
                snap_raw = await ws_hub.call_rpc(
                    dev_id,
                    "observe.snapshot",
                    {"include_tree": True, "include_screenshot": include_ss, "som_overlay": True, "max_nodes": 120},
                )
                obs_dict = unwrap_observation(snap_raw)
                obs_dict = obs_dict if isinstance(obs_dict, dict) else {}
                content = [
                    {
                        "type": "text",
                        "text": json.dumps(
                            {
                                "device_id": dev_id,
                                "customer_name": cname,
                                "package": obs_dict.get("pkg") or obs_dict.get("package"),
                                "nodes": (obs_dict.get("nodes") or [])[:50],
                            },
                            ensure_ascii=False,
                        ),
                    }
                ]
                if include_ss and obs_dict.get("screenshot_b64"):
                    content.append({"type": "image", "data": obs_dict["screenshot_b64"], "mimeType": "image/jpeg"})
                return {"content": content, "isError": False}

            if name == "wechat_cs_execute_action":
                action = args.get("action")
                if not isinstance(action, dict):
                    return err_text("action object is required")
                humanize = str(args.get("humanize") or "stealth")
                res = await ws_hub.call_rpc(
                    dev_id,
                    "action.exec",
                    {"action": action, "executor": "auto", "fallback": "esp32", "humanize": humanize},
                )
                if not isinstance(res, dict) or res.get("ok") is False:
                    err_c = (res or {}).get("error_code", "ACTION_FAILED") if isinstance(res, dict) else "ACTION_FAILED"
                    det = (res or {}).get("detail", "设备动作执行失败") if isinstance(res, dict) else "响应格式无效"
                    return err_text(f"{err_c}: {det}")
                return ok_json({"ok": True, "device_id": dev_id, "result": res})
    except RuntimeError as exc:
        if str(exc).startswith("DEVICE_BUSY:"):
            return err_text(f"DEVICE_BUSY: 设备 {dev_id} 当前正在被另一操作占用，请稍后重试")
        return err_text(f"执行真机工具失败: {exc}")
    except Exception as exc:
        return err_text(f"执行微信客服工具 {name} 失败: {exc}")

    return err_text(f"Unknown WeChat CS MCP tool: {name}")


# ==================== SuperBots Channel Messaging API (Cursor, Dedupe, Idempotent Send, Takeover) ====================


async def _authenticate_channel_sub(
    request: Request,
    *,
    subscription_id: str = "",
    authorization: str | None = None,
    x_api_key: str | None = None,
    allow_superbots_token: bool = True,
) -> tuple[ServiceSubscription, str]:
    """
    Authenticates SuperBots / Console callers via EITHER:
    - Per-instance MCP/Channel token (`Authorization: Bearer tl_mcp_...` or `X-API-Key: tl_mcp_...`), OR
    - TouchLink User JWT (`Authorization: Bearer <jwt>`) + optional `subscription_id`.
    Returns (ServiceSubscription, caller_actor).
    """
    token = ""
    if authorization and authorization.lower().startswith("bearer "):
        token = authorization[7:].strip()
    elif x_api_key:
        token = x_api_key.strip()
    if not token:
        raise HTTPException(status_code=401, detail="Missing authentication token")

    db = request.app.state.db
    if token.startswith("tl_sb_"):
        if not allow_superbots_token:
            raise HTTPException(status_code=403, detail="SuperBots channel token is not permitted on this endpoint")
        return await authenticate_superbots_channel_token(db, token=token, subscription_id=subscription_id)

    if token.startswith("tl_mcp"):
        token_hash = hash_secret(token)
        async with db.session_factory() as session:
            sub = (
                await session.execute(
                    select(ServiceSubscription).where(
                        ServiceSubscription.mcp_token_hash == token_hash,
                        ServiceSubscription.service_code == "wechat_cs",
                    )
                )
            ).scalar_one_or_none()
            if sub is None:
                raise HTTPException(status_code=401, detail="Invalid WeChat CS channel token")
            if subscription_id and subscription_id.strip() != sub.id:
                raise HTTPException(status_code=403, detail="Token does not match requested subscription_id")
            exp = _as_utc(sub.expires_at)
            if sub.status != "active" or (exp is not None and exp < utcnow()):
                raise HTTPException(status_code=403, detail="WeChat CS subscription is paused or expired")
            return sub, "external_agent"

    # Otherwise validate User JWT
    from app.core.security import verify_session_token

    claims = verify_session_token(token, settings.effective_jwt_secret)
    if not claims or not claims.get("sub"):
        raise HTTPException(status_code=401, detail="Invalid or expired session token")
    async with db.session_factory() as session:
        user = await session.get(User, str(claims["sub"]))
        if user is None or user.status != "active":
            raise HTTPException(status_code=401, detail="User inactive or missing")
        sub, _ = await _ensure_sub_for_user(session, user=user, subscription_id=subscription_id or None)
        await session.commit()
        return sub, user.username or user.id


async def _reception_snapshot(session, hub, sub: ServiceSubscription) -> dict[str, Any]:
    """Combine the current socket with a bounded, read-only check for unconfirmed notifications."""
    device_id = (sub.bound_device_id or "").strip()
    ev, customer = WeChatCsInboundEvent, WeChatCsCustomer
    now = utcnow()
    # Never promote a hint into a customer message. Group by verified contact, never nickname.
    from sqlalchemy.orm import aliased
    later = aliased(ev)
    pending = select(func.count(func.distinct(ev.customer_id))).select_from(ev).join(
        customer, customer.id == ev.customer_id
    ).where(
        ev.subscription_id == sub.id, ev.binding_version == sub.binding_version,
        ev.device_id == device_id, ev.wechat_clone_slot == sub.wechat_clone_slot,
        ev.event_type == "notification_hint", ev.direction == "inbound", ev.is_group.is_(False),
        ev.created_at.between(now - timedelta(days=1), now - timedelta(seconds=90)),
        customer.subscription_id == sub.id, customer.stable_contact_verified.is_(True),
        customer.stable_contact_binding_version == sub.binding_version,
        customer.stable_contact_id != "", customer.is_group.is_(False),
        ~select(later.id).where(
            later.subscription_id == ev.subscription_id, later.customer_id == ev.customer_id,
            later.binding_version == ev.binding_version, later.device_id == ev.device_id,
            later.wechat_clone_slot == ev.wechat_clone_slot, later.seq > ev.seq,
            later.event_type == "inbound_message", later.direction == "inbound", later.is_group.is_(False),
            later.meta_json["source_proof"].as_string().in_(
                ("media_projection_verified_live_chat", "a11y_verified_live_chat")
            ),
            func.coalesce(later.meta_json["history_backfill"].as_boolean(), False).is_(False),
            func.coalesce(later.meta_json["is_history"].as_boolean(), False).is_(False),
        ).exists(),
    )
    pending_hints = int(await session.scalar(pending) or 0)
    sess = hub.get_session(device_id) if device_id else None
    info = dict(getattr(sess, "reception", {}) or {})
    elapsed_ms = int(1000 * (time.monotonic() - getattr(sess, "reception_mono", 0.0)))
    for field in ("patrol_age_ms", "scan_age_ms"):
        age = info.get(field)
        info[field] = age + elapsed_ms if age is not None and age >= 0 else None
    patrol_age = info["patrol_age_ms"]
    if not sess or not hub.is_connected(device_id):
        code = "DEVICE_OFFLINE"
    elif info.get("listener_enabled") is None or info.get("listener_connected") is None:
        code = "RECEPTION_UNKNOWN"
    elif elapsed_ms < 0 or elapsed_ms > 45_000:
        code = "HEARTBEAT_STALE"
    elif info["paused"]:
        code = "DEVICE_PAUSED"
    elif not info["a11y"]:
        code = "ACCESSIBILITY_UNAVAILABLE"
    elif not info["screen_on"] or not info["unlocked"]:
        code = "SCREEN_LOCKED"
    elif not info["managed"]:
        code = "PROFILE_UNAVAILABLE"
    elif not info.get("window_ocr"):
        code = "WINDOW_OCR_UNAVAILABLE"
    elif not info["listener_enabled"]:
        code = "NOTIFICATION_DISABLED"
    elif not info["listener_connected"]:
        code = "NOTIFICATION_DISCONNECTED"
    elif patrol_age is None or patrol_age > 60_000:
        code = "PATROL_STALLED"
    elif pending_hints:
        code = "HINT_UNRESOLVED"
    elif info["scan_age_ms"] is None:
        code = "RECEPTION_UNKNOWN"
    # A ticking loop behind a system dialog cannot read WeChat. Allow two
    # idle scan intervals for navigation and OCR before warning the operator.
    elif info["scan_age_ms"] > 120_000:
        code = "PATROL_STALLED"
    else:
        code = ""
    return {**info, "pending_hints": pending_hints, "ready": not code, "code": code}


@router.get("/api/v1/services/wechat-cs/channel/status")
async def get_wechat_cs_channel_status(
    request: Request,
    subscription_id: str = "",
    authorization: str | None = Header(default=None),
    x_api_key: str | None = Header(default=None, alias="X-API-Key"),
):
    from app.services.wechat_cs_channel import evaluate_device_verification_capability, is_simulated_device
    from app.services.wechat_operator_relay import get_operator_relay_config

    sub, _ = await _authenticate_channel_sub(
        request, subscription_id=subscription_id, authorization=authorization, x_api_key=x_api_key
    )
    ws_hub = request.app.state.ws_hub
    async with request.app.state.db.session_factory() as session:
        fresh = await session.get(ServiceSubscription, sub.id) or sub
        dev = await session.get(Device, fresh.bound_device_id) if fresh.bound_device_id else None
        valid_dev, err_code, err_detail = await validate_bound_device_for_sub(session, ws_hub, fresh, require_identity=True)
        dev_cap = evaluate_device_verification_capability(dev, ws_hub, fresh)
        login_snap = evaluate_subscription_wechat_login_state(dev, ws_hub, fresh)
        reception = await _reception_snapshot(session, ws_hub, fresh)
    dev_id = (fresh.bound_device_id or "").strip()
    sess = ws_hub.get_session(dev_id) if dev_id else None
    online = bool(dev_id and ws_hub.is_connected(dev_id))
    op_cfg = get_operator_relay_config(fresh)
    if valid_dev and login_snap["wechat_login_state"] != "logged_in":
        valid_dev, err_code, err_detail = False, "WECHAT_LOGIN_UNVERIFIED", "尚未核实主微信登录状态"
    if valid_dev and reception["code"] in {"DEVICE_PAUSED", "SCREEN_LOCKED", "ACCESSIBILITY_UNAVAILABLE", "HEARTBEAT_STALE"}:
        valid_dev, err_code, err_detail = False, reception["code"], "手机暂时无法执行微信操作"
    return {
        "reception": reception,
        "subscription": _serialize_sub(fresh, dev, online, request=request, ws_hub=ws_hub),
        "ready_to_send": valid_dev,
        "attachment_supported": bool(online and sess and "wechat.attachment" in (sess.supported_methods or ())
                                     and (fresh.wechat_clone_slot or "primary") == "primary"),
        "block_reason_code": "" if valid_dev else err_code,
        "block_reason_detail": "" if valid_dev else err_detail,
        "device_verification_capability": dev_cap,
        "account_snapshot": {
            "subscription_id": fresh.id,
            "wechat_account_name": fresh.wechat_account_name or "",
            "wechat_id": fresh.wechat_id or "",
            "wechat_clone_slot": fresh.wechat_clone_slot or "primary",
            "wechat_login_state": login_snap["wechat_login_state"],
            "verified_wechat_id": login_snap["verified_wechat_id"],
            "verified_at": login_snap["verified_at"],
            "expires_at": login_snap["expires_at"],
            "active_contact_verification_count": login_snap["active_contact_verification_count"],
        },
        "binding_snapshot": {
            "subscription_id": fresh.id,
            "binding_version": int(getattr(fresh, "binding_version", 1) or 1),
            "bound_device_id": dev_id,
            "wechat_clone_slot": fresh.wechat_clone_slot or "primary",
            "wechat_id": fresh.wechat_id or "",
            "wechat_account_name": fresh.wechat_account_name or "",
            "operator_relay_enabled": op_cfg["enabled"],
            "operator_binding_state": op_cfg["binding_state"],
            "operator_identity_confidence": op_cfg["identity_confidence"],
            "relay_binding_version": op_cfg["relay_binding_version"],
        },
        "device_snapshot": {
            "device_id": dev_id,
            "online": online,
            "ws_session_id": sess.ws_session_id if (sess is not None and online) else "",
            "status": dev.status if dev is not None else "unknown",
            "model_name": dev.model_name if dev is not None else "",
            "android_api": int(dev.android_api or 0) if dev is not None else 0,
            "foreground_pkg": dev.foreground_pkg if dev is not None else "",
            "capabilities": list(sess.capabilities or []) if (sess is not None and online) else (list(dev.capabilities or []) if dev is not None else []),
            "esp32_ready": bool(dev.esp32_ready) if dev is not None else False,
            "esp32_touch_ready": bool(dev.esp32_touch_ready) if dev is not None else False,
            "last_heartbeat_at": dev.last_heartbeat_at.isoformat() if (dev is not None and dev.last_heartbeat_at) else None,
            "is_simulated_device": is_simulated_device(dev, ws_hub, dev_id) if dev_id else False,
        },
        "reserved_channels": RESERVED_CHANNEL_CAPABILITIES,
    }


@router.get("/api/v1/services/wechat-cs/channel/events")
async def pull_wechat_cs_channel_events(
    request: Request,
    cursor_seq: int | None = Query(default=None, ge=0),
    limit: int = Query(default=50, ge=1, le=200),
    include_system: bool = True,
    subscription_id: str = "",
    authorization: str | None = Header(default=None),
    x_api_key: str | None = Header(default=None, alias="X-API-Key"),
):
    """
    Incremental cursor-based event feed per WeChat CS account.
    Defaults to pulling events after `consumer_cursor_seq` when `cursor_seq` is omitted.
    """
    sub, _ = await _authenticate_channel_sub(
        request, subscription_id=subscription_id, authorization=authorization, x_api_key=x_api_key
    )
    async with request.app.state.db.session_factory() as session:
        fresh = await session.get(ServiceSubscription, sub.id) or sub
        effective_cursor = int(cursor_seq) if cursor_seq is not None else int(fresh.consumer_cursor_seq or 0)
        stmt = select(WeChatCsInboundEvent).where(
            WeChatCsInboundEvent.subscription_id == fresh.id,
            WeChatCsInboundEvent.seq > effective_cursor,
        )
        if not include_system:
            stmt = stmt.where(WeChatCsInboundEvent.direction != "system")
        rows = list(
            (await session.execute(stmt.order_by(WeChatCsInboundEvent.seq.asc()).limit(limit + 1))).scalars().all()
        )
        has_more = len(rows) > limit
        page_rows = rows[:limit]
        next_cursor = int(page_rows[-1].seq) if page_rows else effective_cursor
        reconcile_warning = ""
        if fresh.needs_unread_reconcile:
            reconcile_warning = "设备曾断线或收到未区分槽位通知，建议调用 /channel/reconcile 重新核对未读列表"
        return {
            # This legacy stream cannot attest to a login epoch, system user or
            # a specific app instance. Never infer new execution rights from it.
            "protocol": {
                "name": "wechat-cs",
                "revision": 1,
                "platform": "wechat",
                "features": ["pull", "ack"],
                "workbench_actions": [],
            },
            "subscription_id": fresh.id,
            "binding_version": int(fresh.binding_version or 1),
            "cursor_seq": effective_cursor,
            "reception": await _reception_snapshot(session, request.app.state.ws_hub, fresh),
            "acknowledged_cursor_seq": int(fresh.consumer_cursor_seq or 0),
            "next_cursor_seq": next_cursor,
            "latest_seq": int(fresh.event_seq or 0),
            "has_more": has_more,
            "needs_unread_reconcile": bool(fresh.needs_unread_reconcile),
            "reconcile_warning": reconcile_warning,
            "events": [serialize_inbound_event(ev) for ev in page_rows],
        }


class ChannelAckRequest(BaseModel):
    subscription_id: str = ""
    cursor_seq: int = Field(..., ge=0)


@router.post("/api/v1/services/wechat-cs/channel/events/ack")
async def ack_wechat_cs_channel_events(
    req: ChannelAckRequest,
    request: Request,
    authorization: str | None = Header(default=None),
    x_api_key: str | None = Header(default=None, alias="X-API-Key"),
):
    """Advances `consumer_cursor_seq` monotonically AFTER SuperBots persists events locally."""
    sub, _ = await _authenticate_channel_sub(
        request,
        subscription_id=req.subscription_id,
        authorization=authorization,
        x_api_key=x_api_key,
    )
    async with request.app.state.db.session_factory() as session:
        fresh = await session.get(ServiceSubscription, sub.id)
        if fresh is None:
            raise HTTPException(status_code=404, detail="Subscription not found")
        latest = int(fresh.event_seq or 0)
        target = min(int(req.cursor_seq), latest) if latest > 0 else 0
        if target > 0:
            from sqlalchemy import func as sa_func, update as sa_update

            await session.execute(
                sa_update(ServiceSubscription)
                .where(
                    ServiceSubscription.id == sub.id,
                    sa_func.coalesce(ServiceSubscription.consumer_cursor_seq, 0) < target,
                )
                .values(consumer_cursor_seq=target, updated_at=utcnow())
            )
            await session.commit()
            await session.refresh(fresh)
        return {
            "ok": True,
            "subscription_id": fresh.id,
            "acknowledged_cursor_seq": int(fresh.consumer_cursor_seq or 0),
            "latest_seq": latest,
        }


class ChannelIngestEventRequest(BaseModel):
    subscription_id: str = ""
    event_type: str = "inbound_message"
    customer_name: str = Field(..., min_length=1, max_length=128)
    is_group: bool = False
    source_msg_id: str = ""
    dedupe_key: str = ""
    msg_type: str = "text"
    content_text: str = ""
    raw_summary: str = ""
    meta: dict[str, Any] = Field(default_factory=dict)


@router.post("/api/v1/services/wechat-cs/channel/events/ingest", status_code=201)
async def ingest_wechat_cs_channel_event(
    req: ChannelIngestEventRequest,
    request: Request,
    authorization: str | None = Header(default=None),
    x_api_key: str | None = Header(default=None, alias="X-API-Key"),
):
    """Persists a verified inbound message event for an account with deduplication."""
    sub, _ = await _authenticate_channel_sub(
        request,
        subscription_id=req.subscription_id,
        authorization=authorization,
        x_api_key=x_api_key,
        allow_superbots_token=False,
    )
    raw_meta = dict(req.meta or {})
    if (
        str(raw_meta.get("identity_confidence") or "").strip() == "verified_device"
        or bool(raw_meta.get("stable_contact_id_verified"))
        or str(raw_meta.get("source_proof") or "").strip()
        in (
            "a11y_verified_live_chat",
            "media_projection_verified_live_chat",
            "a11y_contact_profile",
            "media_projection_contact_profile",
        )
        or bool(raw_meta.get("contact_verification_id"))
        or bool(raw_meta.get("live_chat"))
        or bool(raw_meta.get("auto_reply_allowed"))
    ):
        raise HTTPException(
            status_code=403,
            detail="DEVICE_WS_EVIDENCE_REQUIRED: 禁止通过通用事件注入接口升级 verified_device 或 stable_contact_id_verified",
        )
    raw_meta["identity_confidence"] = "unverified"
    raw_meta["stable_contact_id_verified"] = False
    raw_meta["stable_contact_id"] = ""
    raw_meta["live_chat"] = False
    raw_meta["real_device"] = False
    async with request.app.state.db.session_factory() as session:
        fresh = await session.get(ServiceSubscription, sub.id)
        if fresh is None:
            raise HTTPException(status_code=404, detail="Subscription not found")
        eff_dedupe = req.dedupe_key.strip() or (
            f"src:{fresh.id}:{req.source_msg_id.strip()}" if req.source_msg_id.strip() else ""
        )
        ev, created = await append_channel_event(
            session,
            sub=fresh,
            event_type=req.event_type,
            customer_name=req.customer_name,
            is_group=req.is_group,
            source_msg_id=req.source_msg_id,
            dedupe_key=eff_dedupe,
            direction="inbound",
            msg_type=req.msg_type,
            content_text=req.content_text,
            raw_summary=req.raw_summary,
            needs_read_confirm=False,
            meta_json=raw_meta,
        )
        await session.commit()
        forward_ctx = None
        if created and req.event_type == "inbound_message" and ev.customer_id:
            cust_obj = await session.get(WeChatCsCustomer, ev.customer_id)
            if cust_obj is not None and cust_obj.human_takeover:
                forward_ctx = {
                    "sub_id": fresh.id,
                    "customer_id": cust_obj.id,
                    "customer_name": cust_obj.customer_name,
                    "incoming_text": req.content_text or req.raw_summary,
                    "inbound_seq": int(ev.seq),
                }
    if forward_ctx is not None:
        from app.services.wechat_operator_relay import forward_customer_inbound_to_operator

        await forward_customer_inbound_to_operator(
            request.app.state.db,
            request.app.state.ws_hub,
            **forward_ctx,
            deliver_to_device=False,
        )
    return {
        "ok": True,
        "created": created,
        "deduplicated": not created,
        "event": serialize_inbound_event(ev),
    }


class ChannelReconcileRequest(BaseModel):
    subscription_id: str = ""
    include_screenshot: bool = False


_SAFE_RECONCILE_PASSTHROUGH_CODES = frozenset({
    "DUAL_APP_CHOOSER_VISIBLE",
    "WECHAT_SOURCE_UNKNOWN",
    "WECHAT_ISOLATION_BLOCKED",
    "WS_SESSION_CHANGED",
    "BINDING_VERSION_MISMATCH",
    "CLONE_SLOT_MISMATCH",
    "IN_APP_ACCOUNT_SWITCHED",
    "ACCOUNT_SLOT_MISSING",
    "WECHAT_PRIMARY_UNVERIFIED",
    "DEVICE_OFFLINE",
    "DEVICE_UNBOUND",
    "DEVICE_OWNERSHIP_MISMATCH",
    "SUBSCRIPTION_INACTIVE",
    "IDENTITY_UNKNOWN",
    "CHANNEL_NOT_ENABLED",
    "RECONCILE_EMPTY_UI_TREE",
    "RECONCILE_WRONG_APP",
    "RECONCILE_WRONG_SCREEN",
    "DEVICE_BUSY",
})


def _safe_reconcile_error_detail(raw_msg: str) -> str:
    raw = str(raw_msg or "").strip()
    code, _, msg = raw.partition(":")
    code = code.strip()
    if code == "WECHAT_SOURCE_UNKNOWN":
        return "WECHAT_SOURCE_UNKNOWN: 检测到微信窗口来源不明，无法确认绑定主微信，保留待核对状态"
    if code == "WECHAT_ISOLATION_BLOCKED":
        return "WECHAT_ISOLATION_BLOCKED: 当前设备处于微信隔离阻断状态，无法确认绑定主微信，保留待核对状态"
    if code == "DUAL_APP_CHOOSER_VISIBLE":
        return "DUAL_APP_CHOOSER_VISIBLE: 检测到系统分身选择器，无法确认当前已打开的可信主微信，保留待核对状态"
    if code == "IN_APP_ACCOUNT_SWITCHED":
        return "IN_APP_ACCOUNT_SWITCHED: 检测到应用内微信账号与绑定客服不符，已阻断未读核对"
    if code == "CLONE_SLOT_MISMATCH":
        return "CLONE_SLOT_MISMATCH: 当前微信分身槽位与绑定槽位不符，禁止跨分身核对"
    if code == "RECONCILE_WRONG_APP":
        return "RECONCILE_WRONG_APP: 当前前台应用不是微信主程序，无法确认未读状态"
    if code in _SAFE_RECONCILE_PASSTHROUGH_CODES:
        clean_msg = msg.strip().replace("\r", " ").replace("\n", " ")[:240]
        return f"{code}: {clean_msg}" if clean_msg else code
    if code == "DEVICE_RPC_ERROR":
        return "DEVICE_RPC_ERROR: 设备通信或快照采集异常，未能完成核对"
    if re.fullmatch(r"[A-Z][A-Z0-9_]{2,48}", code) and (
        code.startswith("RECONCILE_") or code.startswith("ACTION_") or code.startswith("APP_")
    ):
        return f"{code}: 设备未能确认或拉起绑定主微信列表，保留待核对状态"
    return "DEVICE_EXEC_ERROR: 设备执行阶段异常，保留待核对状态"


@router.post("/api/v1/services/wechat-cs/channel/reconcile")
async def reconcile_wechat_cs_channel_unread(
    req: ChannelReconcileRequest,
    request: Request,
    authorization: str | None = Header(default=None),
    x_api_key: str | None = Header(default=None, alias="X-API-Key"),
):
    """Triggers unread list reconciliation on the bound phone after reconnect or notification hint."""
    sub, _ = await _authenticate_channel_sub(
        request,
        subscription_id=req.subscription_id,
        authorization=authorization,
        x_api_key=x_api_key,
    )
    ws_hub = request.app.state.ws_hub
    async with request.app.state.db.session_factory() as session:
        fresh = await session.get(ServiceSubscription, sub.id) or sub
        valid_dev, err_code, err_detail = await validate_bound_device_for_sub(
            session, ws_hub, fresh, require_identity=True
        )
        dev_row = await session.get(Device, fresh.bound_device_id) if fresh.bound_device_id else None
    if not valid_dev:
        raise HTTPException(status_code=409, detail=f"{err_code}: {err_detail}")

    dev_id = (fresh.bound_device_id or "").strip()
    expected_bv = int(fresh.binding_version or 1)
    expected_slot = (fresh.wechat_clone_slot or "primary").strip() or "primary"
    expected_wxid = (fresh.wechat_id or "").strip()
    expected_wxname = (fresh.wechat_account_name or "").strip()

    has_session_lookup = ws_hub is not None and hasattr(ws_hub, "get_session")
    initial_sess = ws_hub.get_session(dev_id) if has_session_lookup else None
    initial_ws_session_id = getattr(initial_sess, "ws_session_id", "") if initial_sess is not None else ""
    if has_session_lookup and (
        initial_sess is None
        or not getattr(initial_sess, "registered", False)
        or getattr(initial_sess, "closed", False)
    ):
        raise HTTPException(
            status_code=409,
            detail=f"DEVICE_OFFLINE: 绑定客服手机 {dev_id} 当前离线，已暂停该账号收发（禁止改用其他在线手机）",
        )

    def _matches_expected_binding(sub_row: ServiceSubscription | None) -> bool:
        if sub_row is None or sub_row.status != "active":
            return False
        exp = _as_utc(sub_row.expires_at)
        if exp is not None and exp < utcnow():
            return False
        return (
            (sub_row.bound_device_id or "").strip() == dev_id
            and ((sub_row.wechat_clone_slot or "primary").strip() or "primary") == expected_slot
            and int(sub_row.binding_version or 1) == expected_bv
            and (sub_row.wechat_id or "").strip() == expected_wxid
            and (sub_row.wechat_account_name or "").strip() == expected_wxname
        )

    def _assert_same_ws_session() -> None:
        if not has_session_lookup:
            return
        cur_sess = ws_hub.get_session(dev_id)
        if (
            initial_sess is None
            or cur_sess is not initial_sess
            or getattr(cur_sess, "ws_session_id", "") != initial_ws_session_id
            or not getattr(cur_sess, "registered", False)
            or getattr(cur_sess, "closed", False)
        ):
            raise RuntimeError(
                "WS_SESSION_CHANGED: 核对期间设备 WebSocket 会话已断开或重连，请重新核对"
            )

    async def _call_reconcile_rpc(method: str, params: dict[str, Any]) -> dict[str, Any]:
        if initial_sess is not None:
            return await ws_hub.call_rpc(dev_id, method, params, session=initial_sess)
        return await ws_hub.call_rpc(dev_id, method, params)

    try:
        async with device_exec_lock.serial_hold(dev_id, f"reconcile:{fresh.id}"):
            _assert_same_ws_session()
            async with request.app.state.db.session_factory() as session:
                locked_sub = await session.get(ServiceSubscription, fresh.id)
                if not _matches_expected_binding(locked_sub):
                    raise RuntimeError(
                        "BINDING_VERSION_MISMATCH: 等待设备锁期间账号或绑定版本已变更，请重新核对"
                    )
                valid_locked, lock_err_code, lock_err_detail = await validate_bound_device_for_sub(
                    session, ws_hub, locked_sub, require_identity=True
                )
                if not valid_locked:
                    raise RuntimeError(f"{lock_err_code}: {lock_err_detail}")
                dev_row = await session.get(Device, dev_id) if dev_id else dev_row

            probe_raw = await _call_reconcile_rpc(
                "observe.snapshot",
                {
                    "include_tree": True,
                    "include_screenshot": False,
                    "som_overlay": False,
                    "max_nodes": 120,
                    "purpose": "unread_reconcile",
                },
            )
            if isinstance(probe_raw, dict) and probe_raw.get("ok") is False:
                raise RuntimeError("DEVICE_RPC_ERROR: 设备快照采集失败，未能完成核对")
            probe_obs = unwrap_observation(probe_raw)
            obs_dict = probe_obs if isinstance(probe_obs, dict) else {}

            try:
                assert_reconcile_obs_source_and_isolation(obs_dict, sub=locked_sub, ws_hub=ws_hub)
            except ValueError as exc:
                raise RuntimeError(str(exc)) from exc

            obs_pkg = str(obs_dict.get("pkg") or obs_dict.get("package") or "").strip()
            win_source = str(obs_dict.get("wechat_window_source") or "").strip().lower()
            obs_nodes = obs_dict.get("nodes")
            has_nodes = isinstance(obs_nodes, list) and len(obs_nodes) > 0
            is_explicit_non_wechat = (
                bool(obs_pkg)
                and obs_pkg != WECHAT_PACKAGE
                and has_nodes
                and win_source in ("", "non_wechat")
            )
            if is_explicit_non_wechat:
                _assert_same_ws_session()
                await open_wechat_and_handle_clone(
                    ws_hub,
                    dev_id,
                    expected_slot,
                    expected_wechat_id=expected_wxid,
                    expected_wechat_account_name=expected_wxname,
                    session=initial_sess,
                )
                _assert_same_ws_session()
                snap_raw = await _call_reconcile_rpc(
                    "observe.snapshot",
                    {
                        "include_tree": True,
                        "include_screenshot": req.include_screenshot,
                        "som_overlay": False,
                        "max_nodes": 120,
                        "purpose": "unread_reconcile",
                    },
                )
                if isinstance(snap_raw, dict) and snap_raw.get("ok") is False:
                    raise RuntimeError("DEVICE_RPC_ERROR: 设备快照采集失败，未能完成核对")
                obs_unwrapped = unwrap_observation(snap_raw)
                obs_dict = obs_unwrapped if isinstance(obs_unwrapped, dict) else {}
            _assert_same_ws_session()
    except RpcCallError as exc:
        raise HTTPException(
            status_code=409,
            detail="DEVICE_RPC_ERROR: 设备通信或快照采集异常，未能完成核对",
        ) from exc
    except RuntimeError as exc:
        raise HTTPException(status_code=409, detail=_safe_reconcile_error_detail(str(exc))) from exc

    async with request.app.state.db.session_factory() as session:
        db_sub = await session.get(ServiceSubscription, fresh.id)
        if not _matches_expected_binding(db_sub):
            raise HTTPException(
                status_code=409,
                detail="BINDING_VERSION_MISMATCH: 核对期间账号或绑定版本已变更，请重新核对",
            )
        assert db_sub is not None
        valid_post, post_err_code, post_err_detail = await validate_bound_device_for_sub(
            session, ws_hub, db_sub, require_identity=True
        )
        if not valid_post:
            raise HTTPException(status_code=409, detail=f"{post_err_code}: {post_err_detail}")
        dev_row = await session.get(Device, dev_id) if dev_id else dev_row
        try:
            _assert_same_ws_session()
        except RuntimeError as exc:
            raise HTTPException(status_code=409, detail=_safe_reconcile_error_detail(str(exc))) from exc
        try:
            items = await ingest_unread_candidates_from_obs(
                session,
                sub=db_sub,
                obs=obs_dict,
                ws_hub=ws_hub,
                dev=dev_row,
                expected_binding_version=expected_bv,
                expected_generation=fresh.reconcile_generation,
                require_account_proof=True,
            )
        except ValueError as exc:
            raise HTTPException(status_code=409, detail=_safe_reconcile_error_detail(str(exc))) from exc
        await session.commit()
        needs_unread_reconcile = bool(db_sub.needs_unread_reconcile)
    return {
        "ok": True,
        "subscription_id": fresh.id,
        "device_id": dev_id,
        "binding_version": expected_bv,
        "wechat_clone_slot": expected_slot,
        "wechat_id": expected_wxid,
        "needs_unread_reconcile": needs_unread_reconcile,
        "unread_candidates": items,
    }


class ChannelAttachmentRequest(BaseModel):
    subscription_id: str = ""
    customer_name: str = Field(default="", max_length=128)
    customer_ref: str = Field(pattern=r"^stable:[^\s]{1,128}$")
    client_request_id: str = Field(min_length=1, max_length=128)
    expected_binding_version: StrictInt = Field(ge=1)
    expected_takeover_version: StrictInt | None = None
    expected_last_inbound_seq: StrictInt = Field(ge=0)
    attachment: AttachmentInput


@router.post("/api/v1/services/wechat-cs/channel/messages/send-attachment")
async def send_wechat_attachment(request: Request, authorization: str | None = Header(default=None),
                                 x_api_key: str | None = Header(default=None, alias="X-API-Key")):
    raw = bytearray()
    async for chunk in request.stream():
        if len(raw) + len(chunk) > MAX_WIRE:
            raise HTTPException(413, "ATTACHMENT_TOO_LARGE")
        raw.extend(chunk)
    try:
        req = ChannelAttachmentRequest.model_validate_json(raw)
    except ValueError:
        raise HTTPException(422, "ATTACHMENT_INVALID") from None
    del raw
    sub, actor = await _authenticate_channel_sub(
        request, subscription_id=req.subscription_id, authorization=authorization, x_api_key=x_api_key
    )
    if sub.mode == "official_agent" and actor == "external_agent":
        raise HTTPException(403, "MODE_DISABLED")
    try:
        media = await asyncio.to_thread(req.attachment.decode)
    except ValueError:
        raise HTTPException(422, "ATTACHMENT_INVALID") from None
    return await execute_idempotent_outbound_send(
        request.app.state.db, request.app.state.ws_hub, sub=sub, actor=actor,
        **req.model_dump(exclude={"subscription_id", "attachment"}),
        reply_text=media.label, attachment=media, verify_ui=True, matched_rule_name="SuperBots 附件",
        dispatcher=getattr(request.app.state, "dispatcher", None), webhooks=getattr(request.app.state, "webhooks", None),
    )


class ChannelSendMessageRequest(BaseModel):
    subscription_id: str = ""
    client_request_id: str = Field(..., min_length=1, max_length=128)
    customer_name: str = Field(default="", max_length=128)
    customer_ref: str = Field(default="", max_length=160)
    stable_contact_id: str = Field(default="", max_length=128)
    reply_text: str = Field(..., min_length=1, max_length=4000)
    incoming_text: str = ""
    matched_rule_name: str = "SuperBots 回复"
    expected_binding_version: int | None = None
    expected_takeover_version: int | None = None
    expected_last_inbound_seq: int | None = None
    verify_ui: bool = True


@router.post("/api/v1/services/wechat-cs/channel/messages/send")
async def send_wechat_cs_channel_message(
    req: ChannelSendMessageRequest,
    request: Request,
    authorization: str | None = Header(default=None),
    x_api_key: str | None = Header(default=None, alias="X-API-Key"),
):
    sub, actor = await _authenticate_channel_sub(
        request, subscription_id=req.subscription_id, authorization=authorization, x_api_key=x_api_key
    )
    if sub.mode == "official_agent" and actor == "external_agent":
        raise HTTPException(
            status_code=403,
            detail="MODE_DISABLED: 当前实例处于「官方全托管」模式，禁止外部发送",
        )
    if not (req.customer_name.strip() or req.customer_ref.strip() or req.stable_contact_id.strip()):
        raise HTTPException(status_code=422, detail="customer_name or customer_ref is required")
    res = await execute_idempotent_outbound_send(
        request.app.state.db,
        request.app.state.ws_hub,
        sub=sub,
        customer_name=req.customer_name,
        customer_ref=req.customer_ref,
        stable_contact_id=req.stable_contact_id,
        reply_text=req.reply_text,
        client_request_id=req.client_request_id,
        incoming_text=req.incoming_text,
        matched_rule_name=req.matched_rule_name,
        actor=actor,
        expected_binding_version=req.expected_binding_version,
        expected_takeover_version=req.expected_takeover_version,
        expected_last_inbound_seq=req.expected_last_inbound_seq,
        verify_ui=req.verify_ui,
        dispatcher=getattr(request.app.state, "dispatcher", None),
        webhooks=getattr(request.app.state, "webhooks", None),
    )
    return res


@router.get("/api/v1/services/wechat-cs/channel/messages/{client_request_id}")
async def get_wechat_cs_channel_message_status(
    client_request_id: str,
    request: Request,
    subscription_id: str = "",
    authorization: str | None = Header(default=None),
    x_api_key: str | None = Header(default=None, alias="X-API-Key"),
):
    sub, _ = await _authenticate_channel_sub(
        request, subscription_id=subscription_id, authorization=authorization, x_api_key=x_api_key
    )
    async with request.app.state.db.session_factory() as session:
        row = (
            await session.execute(
                select(WeChatCsOutboundMessage).where(
                    WeChatCsOutboundMessage.subscription_id == sub.id,
                    or_(
                        WeChatCsOutboundMessage.client_request_id == client_request_id,
                        WeChatCsOutboundMessage.id == client_request_id,
                    ),
                ).limit(1)
            )
        ).scalar_one_or_none()
        if row is None:
            raise HTTPException(status_code=404, detail="发送请求记录不存在")
        return {"outbound": serialize_outbound_message(row)}


class ChannelTakeoverRequest(BaseModel):
    subscription_id: str = ""
    customer_ref: str = ""
    stable_contact_id: str = ""
    reason: str = ""
    operator: str = ""
    is_group: bool = False


@router.post("/api/v1/services/wechat-cs/channel/customers/{customer_name}/takeover")
async def takeover_wechat_cs_channel_customer(
    customer_name: str,
    req: ChannelTakeoverRequest,
    request: Request,
    authorization: str | None = Header(default=None),
    x_api_key: str | None = Header(default=None, alias="X-API-Key"),
):
    from contextlib import nullcontext
    from app.services.wechat_operator_relay import issue_relay_handle_serial_lock

    sub, actor = await _authenticate_channel_sub(
        request, subscription_id=req.subscription_id, authorization=authorization, x_api_key=x_api_key
    )
    eff_ref = req.customer_ref.strip() or (customer_name if customer_name.startswith("stable:") else "")
    eff_name = "" if customer_name.startswith("stable:") else customer_name
    db = request.app.state.db
    dialect = db.engine.dialect.name
    lock_cm = issue_relay_handle_serial_lock(f"{id(db)}:{sub.id}") if dialect == "sqlite" else nullcontext()
    async with lock_cm:
        async with db.session_factory() as session:
            if dialect == "sqlite":
                await session.execute(text("BEGIN IMMEDIATE"))
            stmt = select(ServiceSubscription).where(ServiceSubscription.id == sub.id)
            if dialect != "sqlite":
                stmt = stmt.with_for_update()
            fresh = (await session.execute(stmt)).scalar_one_or_none()
            if fresh is None:
                raise HTTPException(status_code=404, detail="Subscription not found")
            try:
                cust, cancelled_cnt, ev = await apply_customer_takeover_or_release(
                    session,
                    sub=fresh,
                    customer_name=eff_name,
                    stable_contact_id=req.stable_contact_id,
                    customer_ref=eff_ref,
                    enabled=True,
                    reason=req.reason or "人工接管会话",
                    operator=req.operator.strip() or actor,
                    actor="human_operator",
                    is_group=req.is_group,
                )
            except (AmbiguousCustomerError, CustomerIdentityConflictError) as exc:
                raise HTTPException(status_code=409, detail=str(exc))
            await session.commit()
            return {
                "ok": True,
                "cancelled_queued_count": cancelled_cnt,
                "customer": _serialize_customer(cust),
                "event": serialize_inbound_event(ev),
            }


@router.post("/api/v1/services/wechat-cs/channel/customers/{customer_name}/release")
async def release_wechat_cs_channel_customer(
    customer_name: str,
    req: ChannelTakeoverRequest,
    request: Request,
    authorization: str | None = Header(default=None),
    x_api_key: str | None = Header(default=None, alias="X-API-Key"),
):
    from contextlib import nullcontext
    from app.services.wechat_operator_relay import issue_relay_handle_serial_lock

    sub, actor = await _authenticate_channel_sub(
        request, subscription_id=req.subscription_id, authorization=authorization, x_api_key=x_api_key
    )
    eff_ref = req.customer_ref.strip() or (customer_name if customer_name.startswith("stable:") else "")
    eff_name = "" if customer_name.startswith("stable:") else customer_name
    db = request.app.state.db
    dialect = db.engine.dialect.name
    lock_cm = issue_relay_handle_serial_lock(f"{id(db)}:{sub.id}") if dialect == "sqlite" else nullcontext()
    async with lock_cm:
        async with db.session_factory() as session:
            if dialect == "sqlite":
                await session.execute(text("BEGIN IMMEDIATE"))
            stmt = select(ServiceSubscription).where(ServiceSubscription.id == sub.id)
            if dialect != "sqlite":
                stmt = stmt.with_for_update()
            fresh = (await session.execute(stmt)).scalar_one_or_none()
            if fresh is None:
                raise HTTPException(status_code=404, detail="Subscription not found")
            try:
                cust, _, ev = await apply_customer_takeover_or_release(
                    session,
                    sub=fresh,
                    customer_name=eff_name,
                    stable_contact_id=req.stable_contact_id,
                    customer_ref=eff_ref,
                    enabled=False,
                    reason="",
                    operator=req.operator.strip() or actor,
                    actor="human_operator",
                    is_group=req.is_group,
                )
            except (AmbiguousCustomerError, CustomerIdentityConflictError) as exc:
                raise HTTPException(status_code=409, detail=str(exc))
            await session.commit()
            return {
                "ok": True,
                "customer": _serialize_customer(cust),
                "event": serialize_inbound_event(ev),
            }


# ==================== Phase 2 Pilot: Native WeChat Operator Relay (Default OFF) ====================


class OperatorRelayConfigUpdateRequest(BaseModel):
    subscription_id: str = ""
    enabled: bool | None = None
    operator_id: str | None = None
    operator_display_name: str | None = None
    operator_wechat_id: str | None = None
    binding_state: str | None = None
    identity_confidence: str | None = None
    allow_simulated_identity: bool | None = None
    default_handle_ttl_sec: int | None = None


@router.get("/api/v1/services/wechat-cs/operator-relay/config")
async def get_wechat_cs_operator_relay_config(
    request: Request,
    subscription_id: str = "",
    authorization: str | None = Header(default=None),
    x_api_key: str | None = Header(default=None, alias="X-API-Key"),
):
    from app.services.wechat_cs_channel import evaluate_device_verification_capability
    from app.services.wechat_operator_relay import (
        get_latest_operator_pairing,
        get_operator_relay_config,
        serialize_operator_pairing,
    )

    sub, _ = await _authenticate_channel_sub(
        request, subscription_id=subscription_id, authorization=authorization, x_api_key=x_api_key
    )
    ws_hub = request.app.state.ws_hub
    async with request.app.state.db.session_factory() as session:
        fresh = await session.get(ServiceSubscription, sub.id)
        if fresh is None:
            raise HTTPException(status_code=404, detail="Subscription not found")
        dev = await session.get(Device, fresh.bound_device_id) if fresh.bound_device_id else None
        cfg = get_operator_relay_config(fresh)
        cap = evaluate_device_verification_capability(dev, ws_hub, fresh)
        latest_pair = await get_latest_operator_pairing(session, subscription_id=fresh.id)
        return {
            "subscription_id": fresh.id,
            "binding_version": int(fresh.binding_version or 1),
            "relay_binding_version": int(cfg["relay_binding_version"]),
            "operator_relay": cfg,
            "device_verification_capability": cap,
            "latest_pairing": serialize_operator_pairing(latest_pair) if latest_pair else None,
            "quote_routing_status": "blocked_pending_real_device_verification",
        }


@router.put("/api/v1/services/wechat-cs/operator-relay/config")
async def put_wechat_cs_operator_relay_config(
    req: OperatorRelayConfigUpdateRequest,
    request: Request,
    authorization: str | None = Header(default=None),
    x_api_key: str | None = Header(default=None, alias="X-API-Key"),
):
    from app.services.wechat_operator_relay import update_operator_relay_config

    sub, actor = await _authenticate_channel_sub(
        request,
        subscription_id=req.subscription_id,
        authorization=authorization,
        x_api_key=x_api_key,
        allow_superbots_token=False,
    )
    if actor == "external_agent":
        raise HTTPException(status_code=403, detail="仅控制台会话 JWT 可修改操作员微信绑定配置")
    async with request.app.state.db.session_factory() as session:
        fresh = await session.get(ServiceSubscription, sub.id)
        if fresh is None:
            raise HTTPException(status_code=404, detail="Subscription not found")
        try:
            cfg, changed, invalidated = await update_operator_relay_config(
                session,
                sub=fresh,
                enabled=req.enabled,
                operator_id=req.operator_id,
                operator_display_name=req.operator_display_name,
                operator_wechat_id=req.operator_wechat_id,
                binding_state=req.binding_state,
                identity_confidence=req.identity_confidence,
                allow_simulated_identity=req.allow_simulated_identity,
                default_handle_ttl_sec=req.default_handle_ttl_sec,
                ws_hub=request.app.state.ws_hub,
            )
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc))
        await session.commit()
        if changed:
            request.app.state.ws_hub.clear_wechat_verifications(
                subscription_id=fresh.id,
                live_role="operator",
            )
        return {
            "ok": True,
            "subscription_id": fresh.id,
            "binding_version": int(fresh.binding_version or 1),
            "relay_binding_version": int(cfg["relay_binding_version"]),
            "binding_changed": changed,
            "invalidated_handle_count": invalidated,
            "operator_relay": cfg,
        }


@router.get("/api/v1/services/wechat-cs/operator-relay/handles")
async def list_wechat_cs_operator_relay_handles(
    request: Request,
    subscription_id: str = "",
    status: str = "",
    authorization: str | None = Header(default=None),
    x_api_key: str | None = Header(default=None, alias="X-API-Key"),
):
    from app.db.models import WeChatCsCustomer, WeChatCsRelaySession, utcnow
    from app.services.wechat_operator_relay import (
        get_operator_relay_config,
        is_relay_handle_active,
        serialize_relay_session,
    )

    sub, _ = await _authenticate_channel_sub(
        request, subscription_id=subscription_id, authorization=authorization, x_api_key=x_api_key
    )
    async with request.app.state.db.session_factory() as session:
        fresh_sub = await session.get(ServiceSubscription, sub.id) or sub
        clean_status = status.strip()
        stmt = select(WeChatCsRelaySession).where(WeChatCsRelaySession.subscription_id == fresh_sub.id)
        if clean_status == "active_takeover":
            cfg = get_operator_relay_config(fresh_sub)
            if not cfg["enabled"] or cfg["binding_state"] != "bound" or not cfg["operator_id"]:
                return {"items": []}
            rows = list(
                (
                    await session.execute(
                        stmt.where(WeChatCsRelaySession.status == "active_takeover").order_by(
                            WeChatCsRelaySession.round_seq.desc()
                        )
                    )
                ).scalars().all()
            )
            cust_ids = {r.customer_id for r in rows if r.customer_id}
            cust_map: dict[str, WeChatCsCustomer] = {}
            if cust_ids:
                cust_rows = list(
                    (
                        await session.execute(
                            select(WeChatCsCustomer).where(WeChatCsCustomer.id.in_(cust_ids))
                        )
                    ).scalars().all()
                )
                cust_map = {c.id: c for c in cust_rows}
            now = utcnow()
            active_rows = [
                r
                for r in rows
                if is_relay_handle_active(
                    r,
                    sub=fresh_sub,
                    cfg=cfg,
                    cust=cust_map.get(r.customer_id),
                    now=now,
                )
            ][:100]
            return {"items": [serialize_relay_session(r) for r in active_rows]}
        if clean_status:
            stmt = stmt.where(WeChatCsRelaySession.status == clean_status)
        rows = list((await session.execute(stmt.order_by(WeChatCsRelaySession.round_seq.desc()).limit(100))).scalars().all())
        return {"items": [serialize_relay_session(r) for r in rows]}


class IssueRelayHandleRequest(BaseModel):
    subscription_id: str = ""
    customer_name: str = Field(default="", max_length=128)
    customer_ref: str = Field(default="", max_length=160)
    stable_contact_id: str = Field(default="", max_length=128)
    is_group: bool = False
    round_seq_hint: int | None = Field(default=None, ge=1, le=999999)
    ttl_sec: int | None = Field(default=None, ge=60, le=604800)
    client_request_id: str = ""
    pause_customer: bool = False
    reason: str = ""
    expected_binding_version: int | None = None
    expected_device_id: str | None = None
    expected_relay_binding_version: int | None = None


@router.post("/api/v1/services/wechat-cs/operator-relay/handles/issue", status_code=201)
async def issue_wechat_cs_operator_relay_handle(
    req: IssueRelayHandleRequest,
    request: Request,
    authorization: str | None = Header(default=None),
    x_api_key: str | None = Header(default=None, alias="X-API-Key"),
):
    from contextlib import nullcontext
    from sqlalchemy import text
    from app.db.models import WeChatCsCustomer
    from app.services.wechat_operator_relay import (
        issue_relay_handle,
        issue_relay_handle_serial_lock,
        serialize_issued_relay_handle,
    )

    sub, _ = await _authenticate_channel_sub(
        request, subscription_id=req.subscription_id, authorization=authorization, x_api_key=x_api_key
    )
    if not (req.customer_name.strip() or req.customer_ref.strip() or req.stable_contact_id.strip()):
        raise HTTPException(status_code=422, detail="customer_name or customer_ref is required")
    db = request.app.state.db
    dialect = db.engine.dialect.name
    lock_cm = issue_relay_handle_serial_lock(f"{id(db)}:{sub.id}") if dialect == "sqlite" else nullcontext()
    async with lock_cm:
        async with db.session_factory() as session:
            if dialect == "sqlite":
                await session.execute(text("BEGIN IMMEDIATE"))
            stmt = select(ServiceSubscription).where(ServiceSubscription.id == sub.id)
            if dialect != "sqlite":
                stmt = stmt.with_for_update()
            fresh = (await session.execute(stmt)).scalar_one_or_none()
            if fresh is None:
                raise HTTPException(status_code=404, detail="Subscription not found")
            try:
                row = await issue_relay_handle(
                    session,
                    sub=fresh,
                    customer_name=req.customer_name,
                    customer_ref=req.customer_ref,
                    stable_contact_id=req.stable_contact_id,
                    is_group=req.is_group,
                    round_seq_hint=req.round_seq_hint,
                    ttl_sec=req.ttl_sec,
                    client_request_id=req.client_request_id,
                    pause_customer=req.pause_customer,
                    reason=req.reason,
                    expected_binding_version=req.expected_binding_version,
                    expected_device_id=req.expected_device_id,
                    expected_relay_binding_version=req.expected_relay_binding_version,
                )
            except ValueError as exc:
                raise HTTPException(status_code=409, detail=str(exc))
            locked_sub = await session.get(ServiceSubscription, fresh.id) or fresh
            cust_row = await session.get(WeChatCsCustomer, row.customer_id)
            await session.commit()
            return {
                "ok": True,
                "handle": serialize_issued_relay_handle(row, sub=locked_sub, cust=cust_row),
            }


class CancelPendingRelayHandleRequest(BaseModel):
    subscription_id: StrictStr = Field(...)
    handle_code: StrictStr = Field(...)
    client_request_id: StrictStr = Field(...)
    customer_ref: StrictStr = Field(...)
    expected_device_id: StrictStr = Field(...)
    expected_binding_version: StrictInt = Field(...)
    expected_relay_binding_version: StrictInt = Field(...)
    expected_takeover_version: StrictInt = Field(...)


@router.post("/api/v1/services/wechat-cs/operator-relay/handles/cancel-pending")
async def cancel_pending_wechat_cs_operator_relay_handle(
    req: CancelPendingRelayHandleRequest,
    request: Request,
    authorization: str | None = Header(default=None),
    x_api_key: str | None = Header(default=None, alias="X-API-Key"),
):
    from contextlib import nullcontext
    from app.services.wechat_operator_relay import (
        cancel_pending_relay_handle,
        issue_relay_handle_serial_lock,
        serialize_issued_relay_handle,
    )

    clean_sub_id = req.subscription_id.strip()
    if not clean_sub_id:
        raise HTTPException(status_code=409, detail="SUBSCRIPTION_ID_REQUIRED: 缺少 subscription_id")
    sub, _ = await _authenticate_channel_sub(
        request, subscription_id=clean_sub_id, authorization=authorization, x_api_key=x_api_key
    )
    if sub.id != clean_sub_id:
        raise HTTPException(status_code=403, detail="Token does not match requested subscription_id")

    db = request.app.state.db
    dialect = db.engine.dialect.name
    lock_cm = issue_relay_handle_serial_lock(f"{id(db)}:{sub.id}") if dialect == "sqlite" else nullcontext()
    async with lock_cm:
        async with db.session_factory() as session:
            if dialect == "sqlite":
                await session.execute(text("BEGIN IMMEDIATE"))
            try:
                row, cust_row, locked_sub, already_cancelled = await cancel_pending_relay_handle(
                    session,
                    sub=sub,
                    handle_code=req.handle_code,
                    client_request_id=req.client_request_id,
                    customer_ref=req.customer_ref,
                    expected_device_id=req.expected_device_id,
                    expected_binding_version=req.expected_binding_version,
                    expected_relay_binding_version=req.expected_relay_binding_version,
                    expected_takeover_version=req.expected_takeover_version,
                )
            except ValueError as exc:
                await session.rollback()
                raise HTTPException(status_code=409, detail=str(exc))
            if not already_cancelled:
                await session.commit()
            return {
                "ok": True,
                "cancelled": not already_cancelled,
                "already_cancelled": already_cancelled,
                "handle": serialize_issued_relay_handle(row, sub=locked_sub, cust=cust_row),
            }


class IssueOperatorPairingRequest(BaseModel):
    subscription_id: str = ""
    expected_operator_display_name: str = ""
    expected_operator_wechat_id: str = ""
    ttl_sec: int = Field(default=600, ge=60, le=3600)


@router.post("/api/v1/services/wechat-cs/operator-relay/pairings", status_code=201)
async def issue_wechat_cs_operator_relay_pairing(
    req: IssueOperatorPairingRequest,
    request: Request,
    authorization: str | None = Header(default=None),
    x_api_key: str | None = Header(default=None, alias="X-API-Key"),
):
    from app.services.wechat_operator_relay import issue_operator_pairing, serialize_operator_pairing

    sub, _ = await _authenticate_channel_sub(
        request, subscription_id=req.subscription_id, authorization=authorization, x_api_key=x_api_key
    )
    async with request.app.state.db.session_factory() as session:
        fresh = await session.get(ServiceSubscription, sub.id)
        if fresh is None:
            raise HTTPException(status_code=404, detail="Subscription not found")
        try:
            row, code, cap = await issue_operator_pairing(
                session,
                sub=fresh,
                ws_hub=request.app.state.ws_hub,
                expected_operator_display_name=req.expected_operator_display_name,
                expected_operator_wechat_id=req.expected_operator_wechat_id,
                ttl_sec=req.ttl_sec,
            )
        except ValueError as exc:
            raise HTTPException(status_code=409, detail=str(exc))
        await session.commit()
        return {
            "ok": True,
            "pairing_code": code,
            "instruction": f"绑定 {code}",
            "pairing": serialize_operator_pairing(row),
            "device_verification_capability": cap,
        }


@router.get("/api/v1/services/wechat-cs/operator-relay/pairings/latest")
async def get_latest_wechat_cs_operator_relay_pairing(
    request: Request,
    subscription_id: str = "",
    authorization: str | None = Header(default=None),
    x_api_key: str | None = Header(default=None, alias="X-API-Key"),
):
    from app.services.wechat_cs_channel import evaluate_device_verification_capability
    from app.services.wechat_operator_relay import get_latest_operator_pairing, serialize_operator_pairing

    sub, _ = await _authenticate_channel_sub(
        request, subscription_id=subscription_id, authorization=authorization, x_api_key=x_api_key
    )
    ws_hub = request.app.state.ws_hub
    async with request.app.state.db.session_factory() as session:
        fresh = await session.get(ServiceSubscription, sub.id) or sub
        dev = await session.get(Device, fresh.bound_device_id) if fresh.bound_device_id else None
        cap = evaluate_device_verification_capability(dev, ws_hub, fresh)
        latest_pair = await get_latest_operator_pairing(session, subscription_id=fresh.id)
        return {
            "subscription_id": fresh.id,
            "pairing": serialize_operator_pairing(latest_pair) if latest_pair else None,
            "device_verification_capability": cap,
        }


class ConfirmOperatorPairingRequest(BaseModel):
    subscription_id: str = ""
    admin_confirmed_receipt: StrictBool = False
    allow_simulated_identity: bool = False


@router.post("/api/v1/services/wechat-cs/operator-relay/pairings/{pairing_id}/confirm")
async def confirm_wechat_cs_operator_relay_pairing(
    pairing_id: str,
    req: ConfirmOperatorPairingRequest,
    request: Request,
    authorization: str | None = Header(default=None),
    x_api_key: str | None = Header(default=None, alias="X-API-Key"),
):
    from app.services.wechat_operator_relay import confirm_operator_pairing, serialize_operator_pairing

    sub, _ = await _authenticate_channel_sub(
        request,
        subscription_id=req.subscription_id,
        authorization=authorization,
        x_api_key=x_api_key,
        allow_superbots_token=False,
    )
    async with request.app.state.db.session_factory() as session:
        fresh = await session.get(ServiceSubscription, sub.id)
        if fresh is None:
            raise HTTPException(status_code=404, detail="Subscription not found")
        try:
            row, cfg, invalidated = await confirm_operator_pairing(
                session,
                sub=fresh,
                pairing_id=pairing_id,
                admin_confirmed_receipt=req.admin_confirmed_receipt,
                allow_simulated_identity=req.allow_simulated_identity,
            )
        except ValueError as exc:
            raise HTTPException(status_code=409, detail=str(exc))
        await session.commit()
        # Preserve matching permanent verification for the confirmed operator on the same binding_version;
        # only clear mismatched/stale operator verifications from ws_hub.
        op_wxid = str(cfg.get("operator_wechat_id") or "").strip()
        if not op_wxid:
            request.app.state.ws_hub.clear_wechat_verifications(
                subscription_id=fresh.id,
                live_role="operator",
            )
        return {
            "ok": True,
            "subscription_id": fresh.id,
            "binding_version": int(fresh.binding_version or 1),
            "relay_binding_version": int(cfg["relay_binding_version"]),
            "invalidated_handle_count": invalidated,
            "pairing": serialize_operator_pairing(row),
            "operator_relay": cfg,
        }


class RestrictedOperatorNoticeRequest(BaseModel):
    model_config = {"extra": "forbid"}
    subscription_id: str = ""
    kind: str = Field(default="handoff_notice", pattern="^(binding_test_notice|handoff_notice|customer_followup)$")
    text: str = Field(..., min_length=1, max_length=2000)
    client_request_id: str = Field(..., min_length=1, max_length=128)
    handle_code: str = ""
    deliver_to_device: bool = True


@router.post("/api/v1/services/wechat-cs/operator-relay/notices")
async def send_wechat_cs_operator_relay_notice(
    req: RestrictedOperatorNoticeRequest,
    request: Request,
    authorization: str | None = Header(default=None),
    x_api_key: str | None = Header(default=None, alias="X-API-Key"),
):
    from app.services.wechat_operator_relay import send_restricted_operator_notice

    sub, _ = await _authenticate_channel_sub(
        request, subscription_id=req.subscription_id, authorization=authorization, x_api_key=x_api_key
    )
    try:
        return await send_restricted_operator_notice(
            request.app.state.db,
            request.app.state.ws_hub,
            sub_id=sub.id,
            kind=req.kind,
            text=req.text,
            client_request_id=req.client_request_id,
            handle_code=req.handle_code.strip(),
            deliver_to_device=req.deliver_to_device,
        )
    except ValueError as exc:
        raise HTTPException(status_code=409, detail=str(exc))


class OperatorRelayInboundRequest(BaseModel):
    subscription_id: str = ""
    text: str = Field(..., min_length=1, max_length=4000)
    sender_display_name: str = ""
    sender_wechat_id: str = ""
    device_id: str = ""
    clone_slot: str = ""
    source_msg_id: str = ""
    dedupe_key: str = ""
    stable_contact_id: str = ""
    identity_confidence: str = "unverified"
    is_self_echo: bool = False
    is_quote_reply: bool = False
    quoted_msg_id: str = ""
    quoted_sender_account: str = ""
    deliver_receipt_to_device: bool = False


@router.post("/api/v1/services/wechat-cs/operator-relay/inbound")
async def ingest_wechat_cs_operator_relay_inbound(
    req: OperatorRelayInboundRequest,
    request: Request,
    authorization: str | None = Header(default=None),
    x_api_key: str | None = Header(default=None, alias="X-API-Key"),
):
    from app.services.wechat_operator_relay import handle_operator_message_event

    sub, _ = await _authenticate_channel_sub(
        request,
        subscription_id=req.subscription_id,
        authorization=authorization,
        x_api_key=x_api_key,
        allow_superbots_token=False,
    )
    return await handle_operator_message_event(
        request.app.state.db,
        request.app.state.ws_hub,
        sub_id=sub.id,
        text=req.text,
        sender_display_name=req.sender_display_name,
        sender_wechat_id=req.sender_wechat_id,
        device_id=req.device_id,
        clone_slot=req.clone_slot,
        source_msg_id=req.source_msg_id,
        dedupe_key=req.dedupe_key,
        stable_contact_id=req.stable_contact_id,
        stable_contact_id_verified=False,
        identity_confidence=req.identity_confidence,
        from_authenticated_device_ws=False,
        is_self_echo=req.is_self_echo,
        is_quote_reply=req.is_quote_reply,
        quoted_msg_id=req.quoted_msg_id,
        quoted_sender_account=req.quoted_sender_account,
        deliver_receipt_to_device=req.deliver_receipt_to_device,
        dispatcher=getattr(request.app.state, "dispatcher", None),
        webhooks=getattr(request.app.state, "webhooks", None),
    )


@router.get("/api/v1/services/wechat-cs/operator-relay/commands")
async def list_wechat_cs_operator_relay_commands(
    request: Request,
    subscription_id: str = "",
    limit: int = Query(default=50, ge=1, le=200),
    authorization: str | None = Header(default=None),
    x_api_key: str | None = Header(default=None, alias="X-API-Key"),
):
    from app.db.models import WeChatCsOperatorCommand
    from app.services.wechat_operator_relay import serialize_operator_command

    sub, _ = await _authenticate_channel_sub(
        request, subscription_id=subscription_id, authorization=authorization, x_api_key=x_api_key
    )
    async with request.app.state.db.session_factory() as session:
        rows = list(
            (
                await session.execute(
                    select(WeChatCsOperatorCommand)
                    .where(WeChatCsOperatorCommand.subscription_id == sub.id)
                    .order_by(WeChatCsOperatorCommand.created_at.desc())
                    .limit(limit)
                )
            ).scalars().all()
        )
        return {"items": [serialize_operator_command(r) for r in rows]}


@router.get("/api/v1/services/wechat-cs/operator-relay/messages")
async def list_wechat_cs_operator_relay_messages(
    request: Request,
    subscription_id: str = "",
    limit: int = Query(default=50, ge=1, le=200),
    authorization: str | None = Header(default=None),
    x_api_key: str | None = Header(default=None, alias="X-API-Key"),
):
    from app.db.models import WeChatCsOperatorMessage

    sub, _ = await _authenticate_channel_sub(
        request, subscription_id=subscription_id, authorization=authorization, x_api_key=x_api_key
    )
    async with request.app.state.db.session_factory() as session:
        rows = list(
            (
                await session.execute(
                    select(WeChatCsOperatorMessage)
                    .where(WeChatCsOperatorMessage.subscription_id == sub.id)
                    .order_by(WeChatCsOperatorMessage.created_at.desc())
                    .limit(limit)
                )
            ).scalars().all()
        )
        return {
            "items": [
                {
                    "id": m.id,
                    "direction": m.direction,
                    "operator_id": m.operator_id,
                    "handle_code": m.handle_code,
                    "source_msg_id": m.source_msg_id,
                    "content_text": redact_sensitive_text(m.content_text),
                    "delivery_status": m.delivery_status,
                    "meta": m.meta_json or {},
                    "created_at": m.created_at.isoformat() if m.created_at else None,
                }
                for m in rows
            ]
        }


class Esp32PinyinDraftRequest(BaseModel):
    model_config = {"extra": "forbid"}
    subscription_id: str = ""
    action: str = Field(default="draft", pattern="^(draft|approve|cancel)$")
    stable_contact_id: str = ""
    target_text: str = ""
    segments: list[dict[str, Any]] | None = None
    draft_id: str = ""
    clear_on_abort: bool = True


@router.post("/api/v1/services/wechat-cs/esp32-pinyin-draft")
async def control_wechat_cs_esp32_pinyin_draft(
    req: Esp32PinyinDraftRequest,
    request: Request,
    authorization: str | None = Header(default=None),
    x_api_key: str | None = Header(default=None, alias="X-API-Key"),
):
    from app.gateway.ws_hub import RpcCallError

    sub, _ = await _authenticate_channel_sub(
        request, subscription_id=req.subscription_id, authorization=authorization, x_api_key=x_api_key
    )
    dev_id = (sub.bound_device_id or "").strip()
    if not dev_id:
        raise HTTPException(status_code=409, detail="DEVICE_UNBOUND: 当前客服实例未绑定专属设备")
    ws_hub = request.app.state.ws_hub
    sess = ws_hub.get_session(dev_id)
    if sess is None or not sess.registered:
        raise HTTPException(status_code=409, detail="DEVICE_OFFLINE: 绑定客服手机当前离线")

    rpc_method = (
        "wechat.esp32PinyinDraft"
        if req.action == "draft"
        else ("wechat.esp32PinyinApproveSend" if req.action == "approve" else "wechat.esp32PinyinCancel")
    )
    planned_segments = req.segments
    if req.action == "draft" and not planned_segments:
        from app.services.wechat_esp32_pinyin import PinyinPlanError, plan_esp32_pinyin_segments

        try:
            planned_segments = plan_esp32_pinyin_segments(req.target_text)
        except PinyinPlanError as exc:
            async with request.app.state.db.session_factory() as session:
                record_audit_log(
                    session,
                    sub=sub,
                    actor="controlled_hardware_pinyin",
                    action_taken="esp32_pinyin.draft",
                    action_detail=redact_sensitive_text(f"action=draft ok=False status=aborted code={exc.code}"),
                    status="aborted",
                    device_id=dev_id,
                )
                await session.commit()
            return {
                "ok": False,
                "status": "aborted",
                "error_code": exc.code,
                "error_detail": exc.reason_zh,
                "reason_zh": exc.reason_zh,
                "partial_typed": False,
                "input_cleared": True,
                "send_dispatched": False,
            }

    rpc_params: dict[str, Any] = {
        "stable_contact_id": req.stable_contact_id.strip(),
        "target_text": req.target_text,
        "draft_id": req.draft_id.strip(),
        "clear_on_abort": req.clear_on_abort,
    }
    if planned_segments is not None:
        rpc_params["segments"] = planned_segments

    from app.services.wechat_ui_locator import device_exec_lock

    try:
        async with device_exec_lock.serial_hold(dev_id, f"esp32-pinyin:{req.action}:{sub.id}", wait_timeout_sec=15.0):
            res = await ws_hub.call_rpc(dev_id, rpc_method, rpc_params, timeout=75.0, session=sess)
    except RpcCallError as exc:
        raise HTTPException(status_code=502, detail=f"ESP32_PINYIN_RPC_FAILED: {exc}") from exc
    except RuntimeError as exc:
        if not str(exc).startswith("DEVICE_BUSY:"):
            raise
        raise HTTPException(status_code=409, detail="DEVICE_BUSY: 绑定客服手机当前正在执行其他操作，请稍后重试") from exc

    async with request.app.state.db.session_factory() as session:
        record_audit_log(
            session,
            sub=sub,
            actor="controlled_hardware_pinyin",
            action_taken=f"esp32_pinyin.{req.action}",
            action_detail=redact_sensitive_text(
                f"action={req.action} ok={bool(res.get('ok'))} draft_id={res.get('draft_id') or req.draft_id or ''} "
                f"status={res.get('status') or res.get('delivery_status') or ''} code={res.get('error_code') or ''}"
            ),
            status="ok" if bool(res.get("ok")) else "aborted",
            device_id=dev_id,
        )
        await session.commit()
    return res
