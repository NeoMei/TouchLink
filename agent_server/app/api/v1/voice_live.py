from __future__ import annotations

import json
from typing import Any

import httpx
from fastapi import APIRouter, Depends, Header, HTTPException, Query, Request, Response, status
from pydantic import BaseModel, Field
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import settings
from app.core.auth import get_db_session
from app.core.security import constant_time_equals, hash_secret
from app.db.models import AppGroup, Device, Task, Tenant, resolve_device_type

router = APIRouter(prefix="/api/v1/voice/live", tags=["voice-live"])

LIVE_MAX_SDP_BYTES = 8192
LIVE_MAX_TOOLS_JSON_BYTES = 4096
LIVE_MAX_TOOL_COUNT = 8
LIVE_MAX_TOOL_ARGS_BYTES = 512
LIVE_MAX_TOOL_RESULT_BYTES = 1024

DEFAULT_FRONTEND_INSTRUCTIONS = (
    "你是 TouchLink（灵指）桌面语音指挥官。回答保持简短清晰；涉及查询设备、下发手机任务、"
    "查看任务进度或急停手机操作时，必须调用对应的 TouchLink 工具并根据真实返回播报。"
)

DEFAULT_RESPONSES_INSTRUCTIONS = (
    "使用 TouchLink 工具安全调度租户名下的 Android 与 ESP32-S3 节点。遇到紧急停止请求立即调用 "
    "touchlink_emergency_stop；任务处于 human_intervention 时提醒用户查看手机屏幕处理验证码或受保护界面。"
)

TOUCHLINK_VOICE_TOOLS: list[dict[str, Any]] = [
    {
        "type": "function",
        "name": "touchlink_list_devices",
        "description": "查询当前租户可用的手机与 ESP32-S3 硬件节点在线状态、电量及 L3 触控就绪情况。",
        "parameters": {
            "type": "object",
            "properties": {
                "online_only": {"type": "boolean"},
            },
            "additionalProperties": False,
        },
    },
    {
        "type": "function",
        "name": "touchlink_run_task",
        "description": "向指定应用组（如 wechat_msg_check、wechat_video_archive、general_agent）提交手机自动化任务。",
        "parameters": {
            "type": "object",
            "properties": {
                "app_group_code": {"type": "string"},
                "goal": {"type": "string"},
                "priority": {"type": "integer", "minimum": 1, "maximum": 20},
            },
            "required": ["app_group_code"],
            "additionalProperties": False,
        },
    },
    {
        "type": "function",
        "name": "touchlink_get_task",
        "description": "查询指定 task_id（或留空查最新一条任务）的执行状态、步数及人工介入提示。",
        "parameters": {
            "type": "object",
            "properties": {
                "task_id": {"type": "string"},
            },
            "additionalProperties": False,
        },
    },
    {
        "type": "function",
        "name": "touchlink_emergency_stop",
        "description": "物理级紧急停止：立即取消正在运行的任务并向在线设备推送 <5ms emergency.stop 释放全部触点按键。",
        "parameters": {
            "type": "object",
            "properties": {
                "device_id": {"type": "string"},
            },
            "additionalProperties": False,
        },
    },
]


class LiveCallerContext:
    def __init__(self, tenant: Tenant, device: Device | None = None) -> None:
        self.tenant = tenant
        self.device = device


async def resolve_live_caller(
    x_api_key: str = Header(default="", alias="X-API-Key"),
    authorization: str = Header(default="", alias="Authorization"),
    x_device_id: str = Header(default="", alias="X-Device-Id"),
    device_id: str = Query(default=""),
    session: AsyncSession = Depends(get_db_session),
) -> LiveCallerContext:
    """Authenticate either a Tenant (`X-API-Key`) or an ESP32/Android device (`Bearer <device_token>`)."""
    resolved_tenant: Tenant | None = None
    if x_api_key.strip():
        key_hash = hash_secret(x_api_key.strip())
        res = await session.execute(
            select(Tenant).where(Tenant.api_key_hash == key_hash, Tenant.status == "active")
        )
        resolved_tenant = res.scalar_one_or_none()
        if resolved_tenant is None:
            raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Invalid X-API-Key")

    dev_id = (x_device_id or device_id).strip()
    raw_auth = authorization.strip()
    bearer_tok = raw_auth[7:].strip() if raw_auth.lower().startswith("bearer ") else ""

    resolved_device: Device | None = None
    if dev_id and bearer_tok:
        dev = await session.get(Device, dev_id)
        if dev is None or not constant_time_equals(dev.token_hash, hash_secret(bearer_tok)):
            raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Invalid device credentials")
        resolved_device = dev
        if dev.tenant_id:
            dev_tenant = await session.get(Tenant, dev.tenant_id)
            if dev_tenant is None or dev_tenant.status != "active":
                raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="Device tenant inactive")
            if resolved_tenant is not None and resolved_tenant.id != dev_tenant.id:
                raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="Tenant/device mismatch")
            resolved_tenant = dev_tenant
        elif resolved_tenant is None:
            # Shared-pool standalone ESP32 in single-tenant dev setup: allow only when unambiguous
            active_tenants = list(
                (await session.execute(select(Tenant).where(Tenant.status == "active").limit(2))).scalars().all()
            )
            if len(active_tenants) == 1 and not settings.is_prod:
                resolved_tenant = active_tenants[0]
            else:
                raise HTTPException(
                    status_code=status.HTTP_403_FORBIDDEN,
                    detail="Shared device requires dedicated tenant binding or X-API-Key",
                )

    if resolved_tenant is None:
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Provide X-API-Key or device Bearer token + X-Device-Id",
        )
    return LiveCallerContext(tenant=resolved_tenant, device=resolved_device)


def _validate_sdp_offer(sdp: str) -> str:
    if not sdp or "\x00" in sdp:
        raise HTTPException(status_code=400, detail="Empty or NUL-containing SDP offer")
    sdp_bytes = len(sdp.encode("utf-8"))
    if sdp_bytes > LIVE_MAX_SDP_BYTES:
        raise HTTPException(status_code=400, detail=f"SDP offer exceeds {LIVE_MAX_SDP_BYTES} bytes")
    stripped = sdp.lstrip()
    if not stripped.startswith("v=0"):
        raise HTTPException(status_code=400, detail="Invalid SDP offer: must begin with v=0")
    return sdp


def _validate_tools_list(tools: list[dict[str, Any]]) -> list[dict[str, Any]]:
    if len(tools) > LIVE_MAX_TOOL_COUNT:
        raise HTTPException(status_code=400, detail=f"At most {LIVE_MAX_TOOL_COUNT} function tools allowed")
    seen: set[str] = set()
    for t in tools:
        if not isinstance(t, dict) or t.get("type") != "function":
            raise HTTPException(status_code=400, detail="Every custom tool must have type='function'")
        name = t.get("name")
        params = t.get("parameters")
        if not isinstance(name, str) or not (1 <= len(name) <= 64) or not isinstance(params, dict):
            raise HTTPException(status_code=400, detail="Invalid tool name or parameters schema")
        if name in seen:
            raise HTTPException(status_code=400, detail=f"Duplicate tool name: {name}")
        seen.add(name)
    encoded = json.dumps(tools, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    if len(encoded) > LIVE_MAX_TOOLS_JSON_BYTES:
        raise HTTPException(status_code=400, detail="Serialized tools exceed 4096-byte SDK limit")
    return tools


def build_live_offer_payload(
    *,
    sdp: str,
    model: str | None = None,
    voice: str | None = None,
    instructions: str | None = None,
    responses_model: str | None = None,
    responses_instructions: str | None = None,
    responses_service_tier: str | None = None,
    responses_web_search: bool = False,
    wake_on_speech: bool = True,
    idle_timeout_s: int = 30,
    include_touchlink_tools: bool = True,
    extra_tools: list[dict[str, Any]] | None = None,
) -> dict[str, Any]:
    """Build `/v1/live/sessions` or `/v1/live/connections` JSON body matching `openai-live-esp32`."""
    _validate_sdp_offer(sdp)
    eff_model = (model or settings.voice_live_model).strip() or "gpt-live-1.2"
    eff_resp_model = (responses_model or settings.voice_live_responses_model).strip()
    eff_inst = (instructions if instructions is not None else DEFAULT_FRONTEND_INSTRUCTIONS).strip()
    eff_resp_inst = (
        responses_instructions if responses_instructions is not None else DEFAULT_RESPONSES_INSTRUCTIONS
    ).strip()

    if len(eff_inst.encode("utf-8")) > 4096 or len(eff_resp_inst.encode("utf-8")) > 4096:
        raise HTTPException(status_code=400, detail="Instructions exceed 4096-byte SDK limit")

    session_obj: dict[str, Any] = {"model": eff_model}
    if eff_inst:
        session_obj["instructions"] = eff_inst
    if voice and voice.strip():
        session_obj["audio"] = {"output": {"voice": voice.strip()[:63]}}
    if wake_on_speech:
        wake: dict[str, Any] = {"type": "speech"}
        if idle_timeout_s > 0:
            if not (5 <= idle_timeout_s <= 60):
                raise HTTPException(status_code=400, detail="idle_timeout_s must be 0 or 5..60")
            wake["idle_timeout_seconds"] = idle_timeout_s
        session_obj["wake_policy"] = wake

    merged_tools: list[dict[str, Any]] = []
    if include_touchlink_tools:
        merged_tools.extend(TOUCHLINK_VOICE_TOOLS)
    if extra_tools:
        merged_tools.extend(extra_tools)
    if merged_tools:
        _validate_tools_list(merged_tools)

    if eff_resp_model:
        responses_cfg: dict[str, Any] = {"model": eff_resp_model}
        tier = (responses_service_tier or settings.voice_live_service_tier).strip()
        if tier:
            responses_cfg["service_tier"] = tier[:31]
        # Follow GPT-6.2 prompt-caching guidance (seed developer message in session.input)
        if eff_resp_inst:
            if eff_resp_model.startswith("gpt-6.2-"):
                session_obj["input"] = [
                    {
                        "type": "message",
                        "role": "developer",
                        "content": [{"type": "input_text", "text": eff_resp_inst}],
                    }
                ]
            else:
                responses_cfg["instructions"] = eff_resp_inst
        wire_tools: list[dict[str, Any]] = []
        if responses_web_search:
            wire_tools.append({"type": "web_search"})
        wire_tools.extend(merged_tools)
        if wire_tools:
            responses_cfg["tools"] = wire_tools
            responses_cfg["tool_choice"] = "auto"
        session_obj["delegation"] = {"responses": responses_cfg}

    return {"sdp": sdp, "session": session_obj}


def _truncate_utf8(text: str, max_bytes: int = LIVE_MAX_TOOL_RESULT_BYTES - 1) -> str:
    raw = text.encode("utf-8")
    if len(raw) <= max_bytes:
        return text
    clipped = raw[: max_bytes - 3].decode("utf-8", errors="ignore")
    return clipped + "..."


class LiveSdpExchangeRequest(BaseModel):
    sdp: str
    prepare: bool = False  # True -> POST /v1/live/connections (Instant Connect); False -> /v1/live/sessions
    session: dict[str, Any] | None = None  # Optional pre-built session object from live_esp32 exchange_sdp
    model: str | None = None
    voice: str | None = None
    instructions: str | None = None
    responses_model: str | None = None
    responses_instructions: str | None = None
    responses_service_tier: str | None = None
    responses_web_search: bool = False
    wake_on_speech: bool = True
    idle_timeout_s: int = 30
    include_touchlink_tools: bool = True
    extra_tools: list[dict[str, Any]] = Field(default_factory=list)


class VoiceToolCallRequest(BaseModel):
    name: str = Field(min_length=1, max_length=64)
    arguments: dict[str, Any] | str = Field(default_factory=dict)


@router.get("/tools")
async def get_voice_live_tools(caller: LiveCallerContext = Depends(resolve_live_caller)):
    tools_json = json.dumps(TOUCHLINK_VOICE_TOOLS, ensure_ascii=False, separators=(",", ":"))
    return {
        "tenant_code": caller.tenant.code,
        "device_id": caller.device.id if caller.device else None,
        "default_model": settings.voice_live_model,
        "default_responses_model": settings.voice_live_responses_model,
        "instructions": DEFAULT_FRONTEND_INSTRUCTIONS,
        "responses_instructions": DEFAULT_RESPONSES_INSTRUCTIONS,
        "tools": TOUCHLINK_VOICE_TOOLS,
        "tools_json": tools_json,
        "tools_json_bytes": len(tools_json.encode("utf-8")),
    }


@router.post("/sdp")
async def exchange_live_sdp(
    req: LiveSdpExchangeRequest,
    request: Request,
    caller: LiveCallerContext = Depends(resolve_live_caller),
):
    """Server-side `exchange_sdp` proxy for ESP32-S3 / App nodes: keeps Live API keys off devices."""
    api_key = (settings.voice_live_api_key or settings.llm_api_key).strip()
    if not api_key:
        raise HTTPException(
            status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
            detail="VOICE_LIVE_API_KEY is not configured on TouchLink Server",
        )

    if req.session is not None:
        _validate_sdp_offer(req.sdp)
        session_copy = json.loads(json.dumps(req.session))
        if req.include_touchlink_tools:
            delegation = session_copy.setdefault("delegation", {})
            resp_cfg = delegation.setdefault("responses", {"model": settings.voice_live_responses_model})
            existing_tools = list(resp_cfg.get("tools") or [])
            existing_names = {t.get("name") for t in existing_tools if isinstance(t, dict)}
            for tl_tool in TOUCHLINK_VOICE_TOOLS:
                if tl_tool["name"] not in existing_names:
                    existing_tools.append(tl_tool)
            fn_only = [t for t in existing_tools if isinstance(t, dict) and t.get("type") == "function"]
            _validate_tools_list(fn_only)
            resp_cfg["tools"] = existing_tools
            resp_cfg.setdefault("tool_choice", "auto")
        upstream_body = {"sdp": req.sdp, "session": session_copy}
    else:
        upstream_body = build_live_offer_payload(
            sdp=req.sdp,
            model=req.model,
            voice=req.voice,
            instructions=req.instructions,
            responses_model=req.responses_model,
            responses_instructions=req.responses_instructions,
            responses_service_tier=req.responses_service_tier,
            responses_web_search=req.responses_web_search,
            wake_on_speech=req.wake_on_speech,
            idle_timeout_s=req.idle_timeout_s,
            include_touchlink_tools=req.include_touchlink_tools,
            extra_tools=req.extra_tools,
        )

    base = settings.voice_live_base_url.rstrip("/")
    endpoint = "/v1/live/connections" if req.prepare else "/v1/live/sessions"
    target_url = f"{base}{endpoint}"

    transport = getattr(request.app.state, "voice_live_http_transport", None)
    try:
        async with httpx.AsyncClient(
            timeout=settings.voice_live_timeout_sec,
            follow_redirects=False,  # Never forward Bearer API keys across HTTP redirects
            transport=transport,
        ) as client:
            upstream_resp = await client.post(
                target_url,
                headers={
                    "Authorization": f"Bearer {api_key}",
                    "Content-Type": "application/json",
                },
                json=upstream_body,
            )
    except httpx.HTTPError as exc:
        raise HTTPException(status_code=status.HTTP_502_BAD_GATEWAY, detail=f"Live signaling upstream error: {exc}") from exc

    if caller.device is not None:
        request.app.state.ws_hub.record_feature(caller.device.id, "voice_live_sdp")

    # Return verbatim upstream status + JSON answer body so live_esp32 exchange_sdp pins DTLS fingerprint cleanly
    return Response(
        content=upstream_resp.content,
        status_code=upstream_resp.status_code,
        media_type=upstream_resp.headers.get("content-type", "application/json"),
    )


@router.post("/tool-call")
async def execute_voice_tool_call(
    req: VoiceToolCallRequest,
    request: Request,
    caller: LiveCallerContext = Depends(resolve_live_caller),
    session: AsyncSession = Depends(get_db_session),
):
    """Execute a TouchLink voice tool call and return a bounded <=1024B summary for Live Responses."""
    if isinstance(req.arguments, str):
        raw_str = req.arguments.strip()
        if len(raw_str.encode("utf-8")) > LIVE_MAX_TOOL_ARGS_BYTES:
            raise HTTPException(status_code=400, detail="Tool arguments exceed 512-byte SDK limit")
        try:
            args = json.loads(raw_str) if raw_str else {}
        except json.JSONDecodeError as exc:
            raise HTTPException(status_code=400, detail="Invalid JSON in tool arguments") from exc
        if not isinstance(args, dict):
            raise HTTPException(status_code=400, detail="Tool arguments must decode to a JSON object")
    else:
        encoded_args = json.dumps(req.arguments, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        if len(encoded_args) > LIVE_MAX_TOOL_ARGS_BYTES:
            raise HTTPException(status_code=400, detail="Tool arguments exceed 512-byte SDK limit")
        args = req.arguments

    ws_hub = request.app.state.ws_hub
    dispatcher = request.app.state.dispatcher
    tenant = caller.tenant

    if req.name == "touchlink_list_devices":
        online_only = bool(args.get("online_only", False))
        res = await session.execute(
            select(Device).where((Device.tenant_id == tenant.id) | (Device.tenant_id.is_(None)))
        )
        items = []
        for d in res.scalars().all():
            online = ws_hub.is_connected(d.id)
            if online_only and not online:
                continue
            items.append(
                {
                    "device_id": d.id,
                    "type": resolve_device_type(d),
                    "status": d.status,
                    "online": online,
                    "esp32_touch": d.esp32_touch_ready,
                    "phone_bat": d.phone_battery,
                    "esp32_bat": d.esp32_battery,
                }
            )
        online_cnt = sum(1 for x in items if x["online"])
        summary = f"共找到 {len(items)} 台设备（在线 {online_cnt} 台）：" + "；".join(
            f"{x['device_id']}[{x['type']}/{'在线' if x['online'] else '离线'}/{x['status']}]"
            for x in items[:6]
        )
        return {"ok": True, "name": req.name, "result_text": _truncate_utf8(summary), "data": {"devices": items}}

    if req.name == "touchlink_run_task":
        code = str(args.get("app_group_code") or "").strip()
        if not code:
            raise HTTPException(status_code=400, detail="Missing app_group_code")
        goal = str(args.get("goal") or "").strip()
        prio_raw = args.get("priority", 5)
        if not isinstance(prio_raw, int) or isinstance(prio_raw, bool) or not (1 <= prio_raw <= 20):
            raise HTTPException(status_code=400, detail="priority must be integer 1..20")

        grp = (
            await session.execute(
                select(AppGroup).where(
                    AppGroup.tenant_id == tenant.id,
                    AppGroup.code == code,
                    AppGroup.enabled.is_(True),
                )
            )
        ).scalar_one_or_none()
        if grp is None:
            return {
                "ok": False,
                "name": req.name,
                "result_text": _truncate_utf8(f"未找到可用的应用组 {code}，请确认应用组代码。"),
                "data": {"error": "app_group_not_found"},
            }

        payload: dict[str, Any] = {"source": "voice_live"}
        if goal:
            payload["goal"] = goal
            payload["instruction"] = goal

        task = Task(
            tenant_id=tenant.id,
            app_group_id=grp.id,
            priority=prio_raw,
            status="queued",
            input_payload=payload,
            max_steps=grp.default_max_steps,
            callback_url=tenant.default_callback_url,
        )
        session.add(task)
        await session.commit()
        await session.refresh(task)
        await dispatcher.dispatch_once()
        await session.refresh(task)
        summary = (
            f"已创建任务 {task.id}（应用组 {grp.name}），当前状态 {task.status}"
            + (f"，已分配设备 {task.assigned_device_id}。" if task.assigned_device_id else "，正在等待空闲设备。")
        )
        return {
            "ok": True,
            "name": req.name,
            "result_text": _truncate_utf8(summary),
            "data": {"task_id": task.id, "status": task.status, "assigned_device_id": task.assigned_device_id},
        }

    if req.name == "touchlink_get_task":
        tid = str(args.get("task_id") or "").strip()
        if tid:
            task = await session.get(Task, tid)
            if task is None or task.tenant_id != tenant.id:
                return {
                    "ok": False,
                    "name": req.name,
                    "result_text": f"未找到任务 {tid}。",
                    "data": {"error": "task_not_found"},
                }
        else:
            task = (
                await session.execute(
                    select(Task).where(Task.tenant_id == tenant.id).order_by(Task.created_at.desc()).limit(1)
                )
            ).scalar_one_or_none()
            if task is None:
                return {"ok": True, "name": req.name, "result_text": "当前还没有任何任务记录。", "data": {"task": None}}

        extra = ""
        if task.status == "human_intervention":
            extra = f"，需要人工介入（{task.error_message or '请查看手机屏幕'}）"
        elif task.error_message:
            extra = f"，备注：{task.error_message}"
        summary = f"任务 {task.id} 状态为 {task.status}，已执行 {task.step_count}/{task.max_steps} 步{extra}。"
        return {
            "ok": True,
            "name": req.name,
            "result_text": _truncate_utf8(summary),
            "data": {
                "task_id": task.id,
                "status": task.status,
                "step_count": task.step_count,
                "max_steps": task.max_steps,
                "assigned_device_id": task.assigned_device_id,
                "output_result": task.output_result,
            },
        }

    if req.name == "touchlink_emergency_stop":
        target_dev = str(args.get("device_id") or "").strip()
        active_tasks = list(
            (
                await session.execute(
                    select(Task).where(
                        Task.tenant_id == tenant.id,
                        Task.status.in_(("queued", "running", "human_intervention")),
                    )
                )
            ).scalars().all()
        )
        cancelled_ids: list[str] = []
        target_devices: set[str] = set()
        for t in active_tasks:
            if target_dev and t.assigned_device_id and t.assigned_device_id != target_dev:
                continue
            if t.assigned_device_id:
                target_devices.add(t.assigned_device_id)
            if await dispatcher.cancel_task(t.id, reason="Voice emergency stop"):
                cancelled_ids.append(t.id)

        if target_dev:
            dev_obj = await session.get(Device, target_dev)
            if dev_obj is not None and (dev_obj.tenant_id == tenant.id or dev_obj.tenant_id is None):
                target_devices.add(target_dev)
        else:
            # Also include all dedicated online devices owned by this tenant
            ded_devs = (
                await session.execute(select(Device).where(Device.tenant_id == tenant.id))
            ).scalars().all()
            for d in ded_devs:
                if ws_hub.is_connected(d.id):
                    target_devices.add(d.id)

        stopped_devs: list[str] = []
        for did in sorted(target_devices):
            if ws_hub.is_connected(did):
                try:
                    await ws_hub.call_rpc(did, "emergency.stop", {"reason": "Voice emergency stop"}, timeout=2.5)
                    stopped_devs.append(did)
                except Exception:
                    pass

        summary = f"已执行紧急停止：取消任务 {len(cancelled_ids)} 个，向 {len(stopped_devs)} 台在线设备下发物理触点释放。"
        return {
            "ok": True,
            "name": req.name,
            "result_text": _truncate_utf8(summary),
            "data": {"cancelled_tasks": cancelled_ids, "stopped_devices": stopped_devs},
        }

    raise HTTPException(status_code=400, detail=f"Unknown voice tool: {req.name}")
