from __future__ import annotations

import asyncio
from contextlib import asynccontextmanager
import json
import uuid
from typing import Any

from fastapi import APIRouter, Depends, Request, Response
from sqlalchemy import or_, select

from app.core.auth import get_current_tenant
from app.core.protocol import ObservationEnvelope
from app.core.safety_gate import blocked_action_from_rpc, evaluate_action_safety, mask_sensitive_otp_text, redact_observation
from app.db.models import AppGroup, Device, Task, Tenant, resolve_device_type
from app.gateway.ws_hub import DeviceWsHub, RpcCallError
from app.handlers.agentic_brain import format_compact_ui_tree

router = APIRouter(tags=["mcp"])

MCP_PROTOCOL_VERSION = "2025-03-26"

MCP_TOOLS: list[dict[str, Any]] = [
    {
        "name": "mobile_list_devices",
        "description": "List Android & ESP32 devices available to this tenant, including online status and L1/L2/L3 capabilities.",
        "inputSchema": {
            "type": "object",
            "properties": {},
            "additionalProperties": False,
        },
    },
    {
        "name": "mobile_list_apps",
        "description": "List launchable Android apps (label and package name) installed on an online device.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "device_id": {"type": "string", "description": "Target online device ID (optional if only 1 device is online)."},
                "query": {"type": "string", "description": "Optional app name or package filter."},
                "limit": {"type": "integer", "default": 80},
            },
            "additionalProperties": False,
        },
    },
    {
        "name": "mobile_observe",
        "description": "Capture current screen multi-window UI tree and optional Set-of-Mark (SoM) annotated screenshot.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "device_id": {"type": "string", "description": "Target online device ID (optional if only 1 device is online)."},
                "include_tree": {"type": "boolean", "default": True},
                "include_screenshot": {"type": "boolean", "default": True},
                "som_overlay": {"type": "boolean", "default": True, "description": "Draw numeric SoM boxes matching UI node IDs on screenshot."},
                "max_nodes": {"type": "integer", "default": 120},
            },
            "additionalProperties": False,
        },
    },
    {
        "name": "mobile_act",
        "description": "Execute a single hybrid mobile action with automatic L1 Intent -> L2 A11y -> L3 ESP32 HID fallback.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "device_id": {"type": "string"},
                "action": {
                    "type": "object",
                    "description": "Action object, e.g. {type:'open_app', package:'com.android.settings'} or {type:'click_node', selector:{node_id:12}, x:500, y:500}.",
                },
                "executor": {"type": "string", "enum": ["auto", "intent", "a11y", "esp32"], "default": "auto"},
                "fallback": {"type": "string", "enum": ["esp32", "none"], "default": "esp32"},
                "humanize": {"type": "string", "enum": ["stealth", "natural", "off"], "default": "stealth", "description": "Anti-risk-control humanization level (stealth uses ESP32 physical HID first)."},
                "safety_mode": {"type": "string", "enum": ["payments", "commits", "off"], "default": "payments"},
                "approval_tree_hash": {"type": "string", "description": "Only after human confirmation of the last blocked action on this device. Re-submit that exact action once with the reported tree_hash."},
                "return_observe": {"type": "boolean", "default": True},
                "include_screenshot": {"type": "boolean", "default": False},
                "som_overlay": {"type": "boolean", "default": True},
            },
            "required": ["action"],
            "additionalProperties": False,
        },
    },
    {
        "name": "mobile_read_list",
        "description": "Scroll and collect deduplicated rows across multiple pages of a mobile list in a single RPC with zero-fling braking and optional on-device Chinese OCR.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "device_id": {"type": "string"},
                "direction": {"type": "string", "enum": ["down", "up", "left", "right"], "default": "down"},
                "max_scrolls": {"type": "integer", "default": 4},
                "max_items": {"type": "integer", "default": 60},
                "query": {"type": "string", "description": "Optional case-insensitive row text filter."},
                "fuse_ocr": {"type": "boolean", "default": True},
            },
            "additionalProperties": False,
        },
    },
    {
        "name": "mobile_batch",
        "description": "Execute a multi-step on-device macro (action.batch) with optional local wait_node steps and final observation.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "device_id": {"type": "string"},
                "steps": {"type": "array", "items": {"type": "object"}},
                "stop_on_error": {"type": "boolean", "default": True},
                "safety_mode": {"type": "string", "enum": ["payments", "commits", "off"], "default": "payments"},
                "approval_tree_hash": {"type": "string", "description": "Human confirmation for one previously blocked action. Send only that step."},
                "include_screenshot": {"type": "boolean", "default": False},
                "som_overlay": {"type": "boolean", "default": True},
            },
            "required": ["steps"],
            "additionalProperties": False,
        },
    },
    {
        "name": "mobile_run_task",
        "description": "Delegate a high-level natural-language mobile goal to TouchLink's autonomous AgenticMobileHandler.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "goal": {"type": "string", "description": "Natural-language task goal for the mobile agent."},
                "app_group_code": {"type": "string", "default": "general_agent"},
                "package": {"type": "string", "description": "Optional initial target Android package."},
                "humanize": {"type": "string", "enum": ["stealth", "natural", "off"], "default": "stealth", "description": "Human-like behavior profile (stealth prefers ESP32 physical HID)."},
                "max_steps": {"type": "integer", "default": 20},
                "wait_seconds": {"type": "number", "default": 0, "description": "Optional seconds to wait for task completion before returning."},
            },
            "required": ["goal"],
            "additionalProperties": False,
        },
    },
]


def _jsonrpc_ok(req_id: Any, result: dict[str, Any]) -> dict[str, Any]:
    return {"jsonrpc": "2.0", "id": req_id, "result": result}


def _jsonrpc_err(req_id: Any, code: int, message: str) -> dict[str, Any]:
    return {"jsonrpc": "2.0", "id": req_id, "error": {"code": code, "message": message}}


def _tool_result(content: list[dict[str, Any]], is_error: bool = False) -> dict[str, Any]:
    return {"content": content, "isError": is_error}


async def _resolve_device(request: Request, tenant: Tenant, device_id: str | None) -> tuple[Device | None, str | None]:
    db = request.app.state.db
    ws_hub = request.app.state.ws_hub
    lease = request.app.state.lease
    online_ids = [did for did in ws_hub.connected_device_ids() if not ws_hub.is_paused(did)]
    async with db.session_factory() as session:
        if device_id:
            dev = await session.get(Device, device_id)
            if (
                dev is None
                or (dev.tenant_id is not None and dev.tenant_id != tenant.id)
                or (dev.tenant_id is None and dev.owner_user_id is not None)
            ):
                return None, f"Device '{device_id}' not found or not accessible by tenant"
            if not ws_hub.is_connected(device_id):
                return None, f"Device '{device_id}' is currently offline"
            if ws_hub.is_paused(device_id) or dev.status == "paused":
                return None, f"Device '{device_id}' is currently paused"
            owner = await lease.owner(device_id)
            if owner is not None or dev.status == "busy":
                return None, f"Device '{device_id}' is busy executing another task"
            return dev, None

        if not online_ids:
            return None, "No online devices connected"

        res = await session.execute(
            select(Device).where(
                Device.id.in_(online_ids),
                Device.status == "idle",
                or_(
                    (Device.tenant_id.is_(None) & Device.owner_user_id.is_(None)),
                    Device.tenant_id == tenant.id,
                ),
            )
        )
        candidates = []
        for d in res.scalars().all():
            if await lease.owner(d.id) is None:
                candidates.append(d)
        if not candidates:
            return None, "No idle online devices accessible by this tenant"
        # Prefer tenant-dedicated idle device first
        candidates.sort(key=lambda d: (1 if d.tenant_id == tenant.id else 0, 1 if d.esp32_touch_ready else 0), reverse=True)
        return candidates[0], None


@asynccontextmanager
async def _acquire_mcp_lease(request: Request, device_id: str, ttl_sec: int = 45):
    lease = request.app.state.lease
    token = f"mcp_{uuid.uuid4().hex[:12]}"
    ok = await lease.acquire(device_id, token, ttl_sec)
    if not ok:
        raise RpcCallError(f"Device '{device_id}' is busy (lease held)", code=-32011)
    try:
        yield token
    finally:
        await lease.release(device_id, token)


@router.post("/mcp")
async def mcp_streamable_http(
    request: Request,
    tenant: Tenant = Depends(get_current_tenant),
):
    """
    Standard Model Context Protocol (MCP 2025-03-26) Streamable HTTP JSON-RPC 2.0 endpoint.
    Authenticate with `X-API-Key: <tenant_api_key>`.
    """
    try:
        body = await request.json()
    except Exception:
        return _jsonrpc_err(None, -32700, "Parse error: invalid JSON")

    if not isinstance(body, dict):
        return _jsonrpc_err(None, -32600, "Invalid Request")

    req_id = body.get("id")
    method = str(body.get("method") or "")
    params = body.get("params") if isinstance(body.get("params"), dict) else {}

    # Notifications have no id -> acknowledge cleanly
    if method.startswith("notifications/"):
        return Response(status_code=202)

    if method == "initialize":
        return _jsonrpc_ok(
            req_id,
            {
                "protocolVersion": MCP_PROTOCOL_VERSION,
                "capabilities": {"tools": {"listChanged": False}},
                "serverInfo": {"name": "touchlink-mobile-mcp", "version": "0.6.14"},
            },
        )

    if method == "ping":
        return _jsonrpc_ok(req_id, {})

    if method == "tools/list":
        return _jsonrpc_ok(req_id, {"tools": MCP_TOOLS})

    if method == "tools/call":
        tool_name = str(params.get("name") or "")
        args = params.get("arguments") if isinstance(params.get("arguments"), dict) else {}
        res = await _dispatch_mcp_tool(request, tenant, tool_name, args)
        return _jsonrpc_ok(req_id, res)

    return _jsonrpc_err(req_id, -32601, f"Method not found: {method}")


async def _call_guarded_action(
    hub: DeviceWsHub, device_id: str, tenant_id: str, method: str, params: dict[str, Any], timeout: float,
) -> dict[str, Any]:
    """Under the device lease, consume the pending action before I/O, even if the reply is lost."""
    session = hub.get_session(device_id)
    if session is None:
        raise RpcCallError("Device disconnected")
    pending, session.pending_mcp_action = session.pending_mcp_action, None
    policy = params.get("policy", params)
    approval = policy.get("approval_tree_hash")
    if approval:
        action = params.get("action")
        if method == "action.batch":
            step = params["steps"][0]
            action = step.get("action", step)
        if pending != (tenant_id, approval, action):
            return {"ok": False, "error_code": "SAFETY_GATE_BLOCKED", "detail": "No matching pending action"}
    result = await hub.call_rpc(device_id, method, params, timeout=timeout)
    if not approval and result.get("error_code") == "SAFETY_GATE_BLOCKED":
        blocked = blocked_action_from_rpc(params, result)
        if blocked["_pending_safety_action"]:
            session.pending_mcp_action = (tenant_id, blocked["_pending_safety_tree_hash"], blocked["_pending_safety_action"])
    return result


async def _dispatch_mcp_tool(
    request: Request,
    tenant: Tenant,
    name: str,
    args: dict[str, Any],
) -> dict[str, Any]:
    db = request.app.state.db
    ws_hub = request.app.state.ws_hub
    dispatcher = request.app.state.dispatcher

    if name == "mobile_list_devices":
        online_set = set(ws_hub.connected_device_ids())
        async with db.session_factory() as session:
            res = await session.execute(
                select(Device).where(or_(Device.tenant_id.is_(None), Device.tenant_id == tenant.id))
            )
            devs = [
                {
                    "device_id": d.id,
                    "device_type": resolve_device_type(d),
                    "pool_name": d.pool_name,
                    "online": d.id in online_set,
                    "status": d.status,
                    "model": d.model_name,
                    "capabilities": d.capabilities or [],
                    "esp32_touch_ready": d.esp32_touch_ready,
                    "phone_battery": d.phone_battery,
                    "esp32_battery": d.esp32_battery,
                }
                for d in res.scalars().all()
            ]
        return _tool_result([{"type": "text", "text": json.dumps({"devices": devs}, ensure_ascii=False, indent=2)}])

    if name == "mobile_list_apps":
        dev, err = await _resolve_device(request, tenant, args.get("device_id"))
        if err or dev is None:
            return _tool_result([{"type": "text", "text": err or "Device unavailable"}], is_error=True)
        try:
            async with _acquire_mcp_lease(request, dev.id, ttl_sec=20):
                rpc_res = await ws_hub.call_rpc(
                    dev.id,
                    "device.list_apps",
                    {"query": str(args.get("query") or ""), "limit": int(args.get("limit") or 80)},
                    timeout=15.0,
                )
            return _tool_result([{"type": "text", "text": json.dumps(rpc_res, ensure_ascii=False, indent=2)}])
        except RpcCallError as exc:
            return _tool_result([{"type": "text", "text": f"RPC error: {exc}"}], is_error=True)

    if name == "mobile_observe":
        dev, err = await _resolve_device(request, tenant, args.get("device_id"))
        if err or dev is None:
            return _tool_result([{"type": "text", "text": err or "Device unavailable"}], is_error=True)
        try:
            async with _acquire_mcp_lease(request, dev.id, ttl_sec=25):
                rpc_res = await ws_hub.call_rpc(
                    dev.id,
                    "observe.snapshot",
                    {
                        "include_tree": bool(args.get("include_tree", True)),
                        "include_screenshot": bool(args.get("include_screenshot", True)),
                        "som_overlay": bool(args.get("som_overlay", True)),
                        "max_nodes": int(args.get("max_nodes") or 120),
                    },
                    timeout=20.0,
                )
                session = ws_hub.get_session(dev.id)
                if session and session.pending_mcp_action:
                    observed = rpc_res.get("observation") or {}
                    if observed.get("tree_hash") != session.pending_mcp_action[1] or observed.get("screenshot_blocked"):
                        session.pending_mcp_action = None
        except RpcCallError as exc:
            return _tool_result([{"type": "text", "text": f"RPC error: {exc}"}], is_error=True)

        obs = redact_observation(ObservationEnvelope.model_validate(rpc_res.get("observation") or {}))
        summary_text = (
            f"device={dev.id} snapshot_id={obs.snapshot_id} pkg={obs.pkg} activity={obs.activity} "
            f"windows={obs.window_count} ime_visible={obs.ime_visible} "
            f"nodes={obs.node_count} som_overlay={obs.som_overlay} blocked={obs.screenshot_blocked}\n"
            f"{format_compact_ui_tree(obs.nodes, limit=100)}"
        )
        content: list[dict[str, Any]] = [{"type": "text", "text": summary_text}]
        if obs.screenshot_b64:
            content.append({"type": "image", "data": obs.screenshot_b64, "mimeType": "image/jpeg"})
        if rpc_res.get("ok") is True:
            ws_hub.record_feature(dev.id, "mobile_observed")
        return _tool_result(content)

    if name == "mobile_act":
        action = args.get("action")
        if not isinstance(action, dict):
            return _tool_result([{"type": "text", "text": "Missing valid 'action' object"}], is_error=True)
        safety_mode = str(args.get("safety_mode") or "payments")
        approval_hash = str(args.get("approval_tree_hash") or "").strip() or None
        if approval_hash == "*":
            return _tool_result([{"type": "text", "text": "SAFETY_GATE_BLOCKED: invalid approval"}], is_error=True)
        static_check = evaluate_action_safety(action, None, mode=safety_mode)
        if not static_check.allowed:
            return _tool_result(
                [
                    {
                        "type": "text",
                        "text": json.dumps(
                            {"ok": False, "error_code": "SAFETY_GATE_BLOCKED", "safety": static_check.to_dict()},
                            ensure_ascii=False,
                            indent=2,
                        ),
                    }
                ],
                is_error=True,
            )
        dev, err = await _resolve_device(request, tenant, args.get("device_id"))
        if err or dev is None:
            return _tool_result([{"type": "text", "text": err or "Device unavailable"}], is_error=True)
        try:
            async with _acquire_mcp_lease(request, dev.id, ttl_sec=35):
                rpc_params: dict[str, Any] = {
                    "executor": str(args.get("executor") or "auto"),
                    "fallback": str(args.get("fallback") or "esp32"),
                    "humanize": str(args.get("humanize") or "stealth"),
                    "safety_mode": safety_mode,
                    "return_observe": bool(args.get("return_observe", True)),
                    "include_screenshot": bool(args.get("include_screenshot", False)),
                    "som_overlay": bool(args.get("som_overlay", True)),
                    "action": action,
                }
                if approval_hash:
                    rpc_params.update(approval_tree_hash=approval_hash, fallback="none", idempotent=False)
                rpc_res = await _call_guarded_action(
                    ws_hub, dev.id, tenant.id, "action.exec",
                    rpc_params,
                    timeout=30.0,
                )
        except RpcCallError as exc:
            return _tool_result([{"type": "text", "text": f"RPC error: {exc}"}], is_error=True)

        obs_raw = rpc_res.get("observation")
        shot_b64 = None
        if isinstance(obs_raw, dict):
            redacted_obs = redact_observation(ObservationEnvelope.model_validate(obs_raw))
            shot_b64 = redacted_obs.screenshot_b64
            rpc_res["observation"] = redacted_obs.model_dump(exclude={"screenshot_b64"}, exclude_none=True)
        content = [{"type": "text", "text": json.dumps(rpc_res, ensure_ascii=False, indent=2)}]
        if shot_b64:
            content.append({"type": "image", "data": shot_b64, "mimeType": "image/jpeg"})
        if rpc_res.get("ok") is True:
            ws_hub.record_feature(dev.id, "mobile_action_succeeded")
        return _tool_result(content, is_error=not bool(rpc_res.get("ok", False)))

    if name == "mobile_read_list":
        dev, err = await _resolve_device(request, tenant, args.get("device_id"))
        if err or dev is None:
            return _tool_result([{"type": "text", "text": err or "Device unavailable"}], is_error=True)
        try:
            async with _acquire_mcp_lease(request, dev.id, ttl_sec=75):
                session = ws_hub.get_session(dev.id)
                if session:
                    session.pending_mcp_action = None
                rpc_res = await ws_hub.call_rpc(
                    dev.id,
                    "action.read_list",
                    {
                        "direction": str(args.get("direction") or "down"),
                        "max_scrolls": int(args["max_scrolls"]) if args.get("max_scrolls") is not None else 4,
                        "max_items": int(args.get("max_items") or 60),
                        "query": str(args.get("query") or ""),
                        "fuse_ocr": bool(args.get("fuse_ocr", True)),
                        "return_observe": False,
                    },
                    timeout=70.0,
                )
        except RpcCallError as exc:
            return _tool_result([{"type": "text", "text": f"RPC error: {exc}"}], is_error=True)
        for item in rpc_res.get("items") or []:
            if isinstance(item, dict) and isinstance(item.get("text"), str):
                item["text"] = mask_sensitive_otp_text(item["text"])[0]
        return _tool_result(
            [{"type": "text", "text": json.dumps(rpc_res, ensure_ascii=False, indent=2)}],
            is_error=not bool(rpc_res.get("ok", False)),
        )

    if name == "mobile_batch":
        steps = args.get("steps")
        if not isinstance(steps, list) or not steps:
            return _tool_result([{"type": "text", "text": "Missing non-empty 'steps' array"}], is_error=True)
        safety_mode = str(args.get("safety_mode") or "payments")
        approval_hash = str(args.get("approval_tree_hash") or "").strip() or None
        if approval_hash and (approval_hash == "*" or len(steps) != 1):
            return _tool_result([{"type": "text", "text": "SAFETY_GATE_BLOCKED: approve only a single action"}], is_error=True)
        for st in steps:
            options = st.get("policy", {}) if isinstance(st, dict) else None
            if not isinstance(options, dict) or "approval_tree_hash" in options:
                return _tool_result([{"type": "text", "text": "SAFETY_GATE_BLOCKED: invalid step policy"}], is_error=True)
            act_item = st.get("action") if isinstance(st.get("action"), dict) else st
            if isinstance(act_item, dict):
                s_chk = evaluate_action_safety(act_item, None, mode=safety_mode)
                if not s_chk.allowed:
                    return _tool_result(
                        [
                            {
                                "type": "text",
                                "text": json.dumps(
                                    {"ok": False, "error_code": "SAFETY_GATE_BLOCKED", "safety": s_chk.to_dict()},
                                    ensure_ascii=False,
                                    indent=2,
                                ),
                            }
                        ],
                        is_error=True,
                    )
        dev, err = await _resolve_device(request, tenant, args.get("device_id"))
        if err or dev is None:
            return _tool_result([{"type": "text", "text": err or "Device unavailable"}], is_error=True)
        try:
            async with _acquire_mcp_lease(request, dev.id, ttl_sec=60):
                batch_policy: dict[str, Any] = {"safety_mode": safety_mode}
                if approval_hash:
                    batch_policy.update(approval_tree_hash=approval_hash, fallback="none", idempotent=False)
                rpc_res = await _call_guarded_action(
                    ws_hub, dev.id, tenant.id, "action.batch",
                    {
                        "steps": steps,
                        "policy": batch_policy,
                        "stop_on_error": bool(args.get("stop_on_error", True)),
                        "return_final_observe": True,
                        "include_screenshot": bool(args.get("include_screenshot", False)),
                        "som_overlay": bool(args.get("som_overlay", True)),
                    },
                    timeout=45.0,
                )
        except RpcCallError as exc:
            return _tool_result([{"type": "text", "text": f"RPC error: {exc}"}], is_error=True)

        obs_raw = rpc_res.get("observation")
        shot_b64 = None
        if isinstance(obs_raw, dict):
            redacted_obs = redact_observation(ObservationEnvelope.model_validate(obs_raw))
            shot_b64 = redacted_obs.screenshot_b64
            rpc_res["observation"] = redacted_obs.model_dump(exclude={"screenshot_b64"}, exclude_none=True)
        content = [{"type": "text", "text": json.dumps(rpc_res, ensure_ascii=False, indent=2)}]
        if shot_b64:
            content.append({"type": "image", "data": shot_b64, "mimeType": "image/jpeg"})
        if rpc_res.get("ok") is True:
            ws_hub.record_feature(dev.id, "mobile_batch_succeeded")
        return _tool_result(content, is_error=not bool(rpc_res.get("ok", False)))

    if name == "mobile_run_task":
        goal = str(args.get("goal") or "").strip()
        if not goal:
            return _tool_result([{"type": "text", "text": "Missing 'goal'"}], is_error=True)
        group_code = str(args.get("app_group_code") or "general_agent")
        max_steps = int(args.get("max_steps") or 20)
        wait_seconds = float(args.get("wait_seconds") or 0.0)

        async with db.session_factory() as session:
            grp_res = await session.execute(
                select(AppGroup).where(AppGroup.tenant_id == tenant.id, AppGroup.code == group_code)
            )
            group = grp_res.scalar_one_or_none()
            if group is None:
                return _tool_result(
                    [{"type": "text", "text": f"AppGroup '{group_code}' not found for tenant"}],
                    is_error=True,
                )
            payload: dict[str, Any] = {"goal": goal}
            if args.get("package"):
                payload["package"] = str(args["package"])
            if args.get("humanize"):
                payload["humanize"] = str(args["humanize"])
            task = Task(
                tenant_id=tenant.id,
                app_group_id=group.id,
                input_payload=payload,
                max_steps=max(1, min(60, max_steps)),
                status="queued",
            )
            session.add(task)
            await session.commit()
            await session.refresh(task)
            task_id = task.id

        await dispatcher.dispatch_once()

        if wait_seconds > 0:
            deadline = asyncio.get_event_loop().time() + min(wait_seconds, 120.0)
            while asyncio.get_event_loop().time() < deadline:
                async with db.session_factory() as session:
                    t = await session.get(Task, task_id)
                    if t is not None and t.status in ("succeeded", "failed", "cancelled", "human_intervention"):
                        return _tool_result(
                            [
                                {
                                    "type": "text",
                                    "text": json.dumps(
                                        {
                                            "task_id": t.id,
                                            "status": t.status,
                                            "step_count": t.step_count,
                                            "output_result": t.output_result,
                                            "error_code": t.error_code,
                                            "error_message": t.error_message,
                                        },
                                        ensure_ascii=False,
                                        indent=2,
                                    ),
                                }
                            ],
                            is_error=(t.status == "failed"),
                        )
                await asyncio.sleep(0.25)

        return _tool_result(
            [
                {
                    "type": "text",
                    "text": json.dumps(
                        {"task_id": task_id, "status": "queued", "app_group_code": group_code},
                        ensure_ascii=False,
                    ),
                }
            ]
        )

    return _tool_result([{"type": "text", "text": f"Unknown MCP tool: {name}"}], is_error=True)
