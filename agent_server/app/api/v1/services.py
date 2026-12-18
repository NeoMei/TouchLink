from __future__ import annotations

import asyncio
from collections import deque
import time
from typing import Any

from fastapi import APIRouter, Depends, Header, HTTPException, Request, Response
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.auth import get_current_user, get_db_session
from app.core.security import generate_token, hash_secret
from app.db.models import (
    Device,
    ServiceScriptRule,
    ServiceSubscription,
    Task,
    User,
    WeChatCsEventLog,
    new_id,
    resolve_device_type,
    utcnow,
)
from app.services.wechat_cs_engine import (
    ensure_wechat_cs_subscription,
    generate_official_agent_reply,
    match_customer_message,
)

router = APIRouter(tags=["official-services-wechat-cs"])

MCP_PROTOCOL_VERSION = "2025-03-26"
AGENT_ONLINE_WINDOW_SEC = 300  # 5 minutes -> "online", beyond -> "idle" (still occupying the exclusive 1/1 slot)

# In-memory live telemetry per subscription (in-flight tool execution + recent MCP lifecycle events)
_AGENT_LIVE_STATE: dict[str, dict[str, Any]] = {}


def _get_live_state(sub_id: str) -> dict[str, Any]:
    st = _AGENT_LIVE_STATE.get(sub_id)
    if st is None:
        st = {
            "in_flight": 0,
            "current_tool": "",
            "started_at": None,
            "last_duration_ms": 0,
            "recent_events": deque(maxlen=12),
        }
        _AGENT_LIVE_STATE[sub_id] = st
    return st


def _push_agent_event(
    sub_id: str,
    *,
    event: str,
    status: str = "ok",
    tool: str = "",
    duration_ms: int = 0,
    detail: str = "",
) -> None:
    live = _get_live_state(sub_id)
    live["recent_events"].appendleft(
        {
            "at": utcnow().isoformat(),
            "event": event,
            "tool": tool,
            "status": status,
            "duration_ms": duration_ms,
            "detail": detail,
        }
    )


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
        "recent_events": list(live["recent_events"]),
    }

OFFICIAL_SERVICES_CATALOG: list[dict[str, Any]] = [
    {
        "service_code": "wechat_cs",
        "name": "微信智能客服（官方全托管 + 专属 MCP）",
        "tagline": "登录客服微信并绑定手机+ESP32，即刻支持官方 Agent 24h 自动接待或接入自有智能体",
        "modes": [
            {"id": "official_agent", "name": "官方客服 Agent 全托管", "desc": "按话术库与动作规则自动巡检未读、智能回复、敏感词转人工"},
            {"id": "external_mcp", "name": "接入自有 Agent (MCP)", "desc": "提供专属 /mcp/wechat-cs 端点，让 SuperWagie/Claude/Dify/Coze 直接操作微信客服"},
            {"id": "hybrid", "name": "官方规则 + 自有 Agent 混合协作", "desc": "同时保留话术库、官方托管巡检与专属 MCP 接入通道"},
        ],
        "plans": ["tl_svc_wechat_cs_mcp", "tl_svc_wechat_cs_managed", "tl_svc_wechat_cs_pro_year"],
    },
]

WECHAT_CS_MCP_TOOLS: list[dict[str, Any]] = [
    {
        "name": "wechat_cs_get_profile",
        "description": "获取当前绑定的微信客服账号（昵称、微信号、主微信/分身）、在线手机与 ESP32 硬件状态、客服人设与转人工敏感词。",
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
        "description": "驱动已绑定的 Android + ESP32 真机打开客服微信，以拟人模式观察屏幕并读取当前未读客户消息列表。",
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
        "description": "在已绑定的客服微信中搜索并打开指定客户的聊天窗口，采集当前聊天界面语义树与截屏供外部 Agent 阅读。",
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
        "description": "通过 TouchLink 软硬协同（L2 + ESP32 物理 HID）向指定微信客户发送回复，并自动记入客服接待日志。",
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
        "description": "当客户咨询涉及投诉、退款或超出权限时，登记转人工事件并停止自动打扰，留存记录至 TouchLink 控制台。",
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
]


def _as_utc(dt):
    if dt is None:
        return None
    if dt.tzinfo is None:
        from datetime import timezone

        return dt.replace(tzinfo=timezone.utc)
    return dt


def _serialize_sub(sub: ServiceSubscription, device: Device | None, ws_online: bool) -> dict[str, Any]:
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
        "mcp_endpoint": "https://touchlink.quukk.com/mcp/wechat-cs",
        "agent_persona": sub.agent_persona,
        "greeting_text": sub.greeting_text,
        "escalation_keywords": sub.escalation_keywords or [],
        "poll_interval_sec": sub.poll_interval_sec,
        "auto_reply_enabled": sub.auto_reply_enabled,
        "working_hours": sub.working_hours_json or {},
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
        "status": l.status,
        "created_at": l.created_at.isoformat() if l.created_at else None,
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
        .limit(30)
    )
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
        "subscription": _serialize_sub(sub, dev, ws_online),
        "new_mcp_token": new_token or None,
        "rules": [_serialize_rule(r) for r in rules_res.scalars().all()],
        "logs": [_serialize_log(l) for l in logs_res.scalars().all()],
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
    poll_interval_sec: int | None = Field(default=None, ge=10, le=3600)
    auto_reply_enabled: bool | None = None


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
    if req.poll_interval_sec is not None:
        sub.poll_interval_sec = req.poll_interval_sec
    if req.auto_reply_enabled is not None:
        sub.auto_reply_enabled = req.auto_reply_enabled
    sub.updated_at = utcnow()
    await session.commit()

    ws_hub = request.app.state.ws_hub
    dev = await session.get(Device, sub.bound_device_id) if sub.bound_device_id else None
    return {"subscription": _serialize_sub(sub, dev, bool(sub.bound_device_id and ws_hub.is_connected(sub.bound_device_id)))}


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
        "subscription": _serialize_sub(sub, dev, bool(sub.bound_device_id and ws_hub.is_connected(sub.bound_device_id))),
    }


@router.post("/api/v1/services/wechat-cs/mcp-token/rotate")
async def rotate_wechat_cs_mcp_token(
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    sub, _ = await ensure_wechat_cs_subscription(session, user=user)
    prev_agent = sub.active_agent_name
    plaintext = generate_token("tl_mcp")
    sub.mcp_token_hash = hash_secret(plaintext)
    sub.mcp_token_prefix = f"{plaintext[:14]}..."
    _clear_agent_binding(sub)
    sub.updated_at = utcnow()
    await session.commit()
    if prev_agent:
        _push_agent_event(sub.id, event="token_rotated", status="ok", detail=f"重置密钥并自动解绑原 Agent「{prev_agent}」")
    return {
        "mcp_token": plaintext,
        "mcp_token_prefix": sub.mcp_token_prefix,
        "mcp_endpoint": "https://touchlink.quukk.com/mcp/wechat-cs",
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
    sub.updated_at = utcnow()
    await session.commit()

    live = _get_live_state(sub.id)
    live["in_flight"] = 0
    live["current_tool"] = ""
    live["started_at"] = None
    if prev_name:
        _push_agent_event(sub.id, event="disconnected", status="ok", detail=f"控制台已手动断开并释放「{prev_name}」占用的名额")

    ws_hub = request.app.state.ws_hub
    dev = await session.get(Device, sub.bound_device_id) if sub.bound_device_id else None
    return {
        "ok": True,
        "message": f"已断开 Agent「{prev_name}」并释放接入名额" if prev_name else "当前无已接入 Agent",
        "subscription": _serialize_sub(sub, dev, bool(sub.bound_device_id and ws_hub.is_connected(sub.bound_device_id))),
    }


class ScriptRulePayload(BaseModel):
    rule_type: str = "faq_script"  # faq_script | action_rule | quick_reply
    name: str = Field(..., min_length=1, max_length=160)
    trigger_keywords: list[str] = Field(default_factory=list)
    match_mode: str = "any_keyword"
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
    rule = ServiceScriptRule(
        subscription_id=sub.id,
        user_id=user.id,
        rule_type=req.rule_type,
        name=req.name.strip(),
        trigger_keywords=[k.strip() for k in req.trigger_keywords if k.strip()],
        match_mode=req.match_mode,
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
    rule.match_mode = req.match_mode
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


class SimulateCsRequest(BaseModel):
    customer_name: str = "测试客户"
    message: str = Field(..., min_length=1, max_length=1000)


@router.post("/api/v1/services/wechat-cs/simulate")
async def simulate_wechat_cs_reply(
    req: SimulateCsRequest,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    """Live simulator so users can test their customer scripts, action rules, and official Agent reply."""
    sub, _ = await ensure_wechat_cs_subscription(session, user=user)
    rules_res = await session.execute(
        select(ServiceScriptRule)
        .where(ServiceScriptRule.subscription_id == sub.id, ServiceScriptRule.enabled.is_(True))
        .order_by(ServiceScriptRule.priority.desc())
    )
    rules = list(rules_res.scalars().all())
    result = await generate_official_agent_reply(
        sub=sub,
        rules=rules,
        customer_name=req.customer_name,
        incoming_text=req.message,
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
    ws_hub = request.app.state.ws_hub

    target_dev_id = sub.bound_device_id
    if not target_dev_id or not ws_hub.is_connected(target_dev_id):
        online_ids = ws_hub.connected_device_ids()
        if online_ids:
            target_dev_id = online_ids[0]
        else:
            raise HTTPException(status_code=409, detail="当前没有在线的 Android + ESP32 客服节点，请先在手机 App 开启 Server 托管")

    from app.db.models import AppGroup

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
            handler_config={},
        )
        session.add(ag)
        await session.flush()

    task = Task(
        tenant_id=tenant_id,
        app_group_id=ag.id if ag else "",
        app_group_code="wechat_cs_agent",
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
        max_steps=18,
    )
    session.add(task)
    await session.commit()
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
            await session.commit()
            _push_agent_event(
                sub.id,
                event="connected",
                status="ok",
                detail=f"Agent「{agent_name}」已独占接入 ({client_ip})",
            )
            return sid, None

        # 2. Slot is occupied -> verify whether caller is the SAME Agent or a 2nd conflicting Agent
        is_same_session = bool(incoming_sid and incoming_sid == db_sub.active_agent_session_id)
        is_same_fingerprint = bool(fingerprint and db_sub.active_agent_fingerprint == fingerprint)
        # Allow stateless follow-up calls from same IP+UA only if caller did not supply a conflicting session id or conflicting explicit/clientInfo identity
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
            # Same Agent reconnecting cleanly (e.g. SuperWagie/Cursor process restart)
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
            await session.commit()
            _push_agent_event(
                sub.id,
                event="reconnected",
                status="ok",
                detail=f"Agent「{agent_name}」已重新建立会话",
            )
            return new_sid, None

        if same_client_no_sid:
            db_sub.active_agent_last_seen_at = now
            db_sub.active_agent_last_method = method
            await session.commit()
            return db_sub.active_agent_session_id, None

        # 3. Conflict! A second Agent (or stale/mismatched session) tried to use an occupied 1/1 subscription slot
        st = dict(db_sub.stats_json or {})
        st["rejected_agent_attempts"] = int(st.get("rejected_agent_attempts", 0)) + 1
        db_sub.stats_json = st
        await session.commit()
        _push_agent_event(
            sub.id,
            event="rejected",
            status="error",
            detail=f"已拦截第 2 个 Agent「{agent_name}」({client_ip})：当前名额由「{db_sub.active_agent_name}」独占",
        )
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
            await session.commit()
            _push_agent_event(sub.id, event="disconnected", status="ok", detail=f"Agent「{prev}」主动断开会话，名额已释放")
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
    Enforces strict 1-subscription = max-1-Agent exclusivity and reports live connection/runtime status.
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
                    "serverInfo": {"name": "touchlink-wechat-cs-mcp", "version": "0.5.0"},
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
            _push_agent_event(
                sub.id,
                event="tool_call",
                tool=tool_name,
                status="error" if is_err else "ok",
                duration_ms=dur_ms,
                detail=err_msg if is_err else f"执行 {tool_name} 完成",
            )
            async with request.app.state.db.session_factory() as session:
                db_sub = await session.get(ServiceSubscription, sub.id)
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
    import json

    db = request.app.state.db
    ws_hub = request.app.state.ws_hub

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
            dev = await session.get(Device, sub.bound_device_id) if sub.bound_device_id else None
        online = bool(sub.bound_device_id and ws_hub.is_connected(sub.bound_device_id))
        return ok_json(_serialize_sub(sub, dev, online))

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

    if name == "wechat_cs_log_escalation":
        cname = str(args.get("customer_name") or "微信客户").strip()
        inc = str(args.get("incoming_text") or "").strip()
        reason = str(args.get("reason") or "外部 Agent 触发转人工").strip()
        async with db.session_factory() as session:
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
                    status="escalated",
                )
            )
            db_sub = await session.get(ServiceSubscription, sub.id)
            if db_sub:
                st = dict(db_sub.stats_json or {})
                st["escalations"] = int(st.get("escalations", 0)) + 1
                db_sub.stats_json = st
            await session.commit()
        return ok_json({"ok": True, "escalated": True, "customer_name": cname, "reason": reason})

    # Live device actions below require an online bound device
    dev_id = sub.bound_device_id
    if not dev_id or not ws_hub.is_connected(dev_id):
        online_ids = ws_hub.connected_device_ids()
        if online_ids:
            dev_id = online_ids[0]
        else:
            return err_text("绑定的客服手机当前不在线，请先在手机 App 开启 Server 托管并保持蓝牙连接 ESP32")

    if name == "wechat_cs_check_unread":
        include_ss = bool(args.get("include_screenshot", True))
        try:
            await ws_hub.rpc_call(
                dev_id,
                "action.execute",
                {"action": {"type": "open_app", "package": "com.tencent.mm"}, "executor": "auto", "fallback": "esp32", "humanize": "stealth"},
            )
            await asyncio.sleep(1.2)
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
        except Exception as exc:
            return err_text(f"读取微信未读失败: {exc}")

    if name == "wechat_cs_open_and_read_chat":
        cname = str(args.get("customer_name") or "").strip()
        if not cname:
            return err_text("customer_name is required")
        include_ss = bool(args.get("include_screenshot", True))
        try:
            await ws_hub.rpc_call(dev_id, "action.execute", {"action": {"type": "open_app", "package": "com.tencent.mm"}, "executor": "auto", "fallback": "esp32", "humanize": "stealth"})
            await asyncio.sleep(0.9)
            await ws_hub.rpc_call(dev_id, "action.execute", {"action": {"type": "tap", "x": 820, "y": 74}, "executor": "auto", "fallback": "esp32", "humanize": "stealth"})
            await asyncio.sleep(0.7)
            await ws_hub.rpc_call(dev_id, "action.execute", {"action": {"type": "set_text", "x": 450, "y": 76, "text": cname, "clear_first": True, "submit": False}, "executor": "auto", "fallback": "esp32", "humanize": "stealth"})
            await asyncio.sleep(0.9)
            await ws_hub.rpc_call(dev_id, "action.execute", {"action": {"type": "tap", "x": 420, "y": 235}, "executor": "auto", "fallback": "esp32", "humanize": "stealth"})
            await asyncio.sleep(0.9)
            obs = await ws_hub.rpc_call(dev_id, "device.observe", {"include_tree": True, "include_screenshot": include_ss, "som_overlay": True, "max_nodes": 120})
            content = [{"type": "text", "text": json.dumps({"device_id": dev_id, "customer_name": cname, "nodes": (obs.get("nodes") or [])[:50]}, ensure_ascii=False)}]
            if include_ss and obs.get("screenshot_b64"):
                content.append({"type": "image", "data": obs["screenshot_b64"], "mimeType": "image/jpeg"})
            return {"content": content, "isError": False}
        except Exception as exc:
            return err_text(f"打开客户聊天窗失败: {exc}")

    if name == "wechat_cs_send_reply":
        cname = str(args.get("customer_name") or "").strip()
        reply = str(args.get("reply_text") or "").strip()
        incoming = str(args.get("incoming_text") or "").strip()
        rule_name = str(args.get("matched_rule_name") or "外部 Agent 回复").strip()
        if not cname or not reply:
            return err_text("customer_name and reply_text are required")
        try:
            await ws_hub.rpc_call(dev_id, "action.execute", {"action": {"type": "open_app", "package": "com.tencent.mm"}, "executor": "auto", "fallback": "esp32", "humanize": "stealth"})
            await asyncio.sleep(0.8)
            await ws_hub.rpc_call(dev_id, "action.execute", {"action": {"type": "tap", "x": 820, "y": 74}, "executor": "auto", "fallback": "esp32", "humanize": "stealth"})
            await asyncio.sleep(0.6)
            await ws_hub.rpc_call(dev_id, "action.execute", {"action": {"type": "set_text", "x": 450, "y": 76, "text": cname, "clear_first": True, "submit": False}, "executor": "auto", "fallback": "esp32", "humanize": "stealth"})
            await asyncio.sleep(0.9)
            await ws_hub.rpc_call(dev_id, "action.execute", {"action": {"type": "tap", "x": 420, "y": 235}, "executor": "auto", "fallback": "esp32", "humanize": "stealth"})
            await asyncio.sleep(0.7)
            await ws_hub.rpc_call(dev_id, "action.execute", {"action": {"type": "set_text", "x": 420, "y": 948, "text": reply, "clear_first": False, "submit": False}, "executor": "auto", "fallback": "esp32", "humanize": "stealth"})
            await asyncio.sleep(0.4)
            await ws_hub.rpc_call(dev_id, "action.execute", {"action": {"type": "tap", "x": 935, "y": 948}, "executor": "auto", "fallback": "esp32", "humanize": "stealth"})
        except Exception as exc:
            return err_text(f"发送微信客服回复失败: {exc}")

        async with db.session_factory() as session:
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
            db_sub = await session.get(ServiceSubscription, sub.id)
            if db_sub:
                st = dict(db_sub.stats_json or {})
                st["replies_sent"] = int(st.get("replies_sent", 0)) + 1
                db_sub.stats_json = st
            await session.commit()
        return ok_json({"ok": True, "device_id": dev_id, "customer_name": cname, "reply_text": reply})

    if name == "wechat_cs_execute_action":
        action = args.get("action")
        if not isinstance(action, dict):
            return err_text("action object is required")
        humanize = str(args.get("humanize") or "stealth")
        try:
            res = await ws_hub.rpc_call(
                dev_id,
                "action.execute",
                {"action": action, "executor": "auto", "fallback": "esp32", "humanize": humanize},
            )
            return ok_json({"ok": True, "device_id": dev_id, "result": res})
        except Exception as exc:
            return err_text(f"执行动作失败: {exc}")

    return err_text(f"Unknown WeChat CS MCP tool: {name}")
