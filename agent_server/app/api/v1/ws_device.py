from __future__ import annotations

import asyncio
import json
import logging
import time
from typing import Any

from fastapi import APIRouter, Query, WebSocket, WebSocketDisconnect
from pydantic import ValidationError

from app.config import settings
from app.core.protocol import DeviceEventPush, DeviceHeartbeatParams, DeviceRegisterParams
from app.core.security import constant_time_equals, hash_secret
from app.db.models import Device, infer_device_type, utcnow
from app.gateway.ws_hub import RpcCallError
from app.services.dispatch import CAP as DISPATCH_CAP
from app.services import owner_events
from app.services.login_verification import CAPABILITY, OWNER_CAPABILITY, REPORT, Evidence, accept_evidence, check_pending_prompt
from app.services.wechat_cs_device_assignment import (
    MANAGED_PROFILE_CAPABILITY,
    SHARED_POOL_NAMES,
    resolve_device_managed_profile,
)

logger = logging.getLogger("agent_server.ws_device")

router = APIRouter(tags=["device-ws"])


@router.websocket("/ws/v1/device")
async def device_ws_endpoint(
    websocket: WebSocket,
    device_id: str = Query(..., min_length=2, max_length=64),
):
    auth_header = websocket.headers.get("authorization", "")
    token = auth_header.removeprefix("Bearer ").strip() if auth_header.lower().startswith("bearer ") else ""
    if not token and not settings.is_prod:
        token = websocket.query_params.get("token", "").strip()

    db = websocket.app.state.db
    ws_hub = websocket.app.state.ws_hub
    dispatcher = websocket.app.state.dispatcher

    # Verify device_id + bearer token against provisioned Device table (constant-time)
    async with db.session_factory() as session:
        dev = await session.get(Device, device_id)
        if dev is None or not token or not constant_time_equals(dev.token_hash, hash_secret(token)):
            await websocket.close(code=4401, reason="Unauthorized device credentials")
            return

    await websocket.accept()
    session_obj = await ws_hub.attach(
        device_id,
        websocket,
        authenticated=True,
        auth_token_hash=dev.token_hash,
    )
    logger.info("Device %s connected via Reverse WebSocket", device_id)

    try:
        while True:
            try:
                if not session_obj.registered:
                    raw_text = await asyncio.wait_for(
                        websocket.receive_text(),
                        timeout=settings.ws_handshake_timeout_sec,
                    )
                else:
                    raw_text = await websocket.receive_text()
            except asyncio.TimeoutError:
                logger.warning("Device %s failed to send device.register within %.1fs", device_id, settings.ws_handshake_timeout_sec)
                await websocket.close(code=4408, reason="Registration handshake timeout")
                break

            if len(raw_text.encode("utf-8", errors="ignore")) > settings.ws_max_frame_bytes:
                ws_hub.frames_rejected += 1
                logger.warning("Device %s sent oversized frame (%d chars)", device_id, len(raw_text))
                continue

            try:
                frame = json.loads(raw_text)
            except json.JSONDecodeError:
                ws_hub.frames_rejected += 1
                await _safe_send_error(ws_hub, session_obj, None, -32700, "Parse error: invalid JSON")
                continue

            if not isinstance(frame, dict):
                ws_hub.frames_rejected += 1
                continue

            if ws_hub.get_session(device_id) is not session_obj:
                break

            ws_hub.touch(device_id, session=session_obj)
            method = frame.get("method")
            req_id = frame.get("id")

            # RPC response to a server-initiated call
            if not method and req_id:
                ws_hub.resolve_response(device_id, frame, session=session_obj)
                continue

            params = frame.get("params") or {}
            if not isinstance(params, dict):
                ws_hub.frames_rejected += 1
                await _safe_send_error(ws_hub, session_obj, req_id, -32602, "Invalid params: expected object")
                continue

            try:
                if method == "device.register":
                    reg = DeviceRegisterParams.model_validate(params)
                    session_obj.registered_tasks = tuple(
                        cap for cap in reg.capabilities if cap.startswith("superbots_task_")
                        and reg.device_id == device_id and reg.device_type == "phone" and reg.android_api >= 29
                        and "simulated_test_device" not in reg.capabilities
                    )
                    session_obj.reception.pop("tasks", None)
                    session_obj.registered_readers = tuple(
                        c for c in reg.capabilities if c.startswith("passive_")
                        and reg.device_id == device_id and reg.device_type == "phone" and reg.android_api >= 29
                    )
                    session_obj.reception.pop("readers", None)
                    session_obj.login_registration_valid = (
                        reg.device_id == device_id and CAPABILITY in reg.capabilities and reg.android_api >= 29
                        and dev.pool_name.strip().lower() not in SHARED_POOL_NAMES | {"clean_hw"}
                        and dev.device_type not in ("esp32", "esp", "hardware")
                    )
                    session_obj.owner_registration_valid = (
                        session_obj.login_registration_valid and reg.device_type == "phone"
                        and OWNER_CAPABILITY in reg.capabilities
                    )
                    session_obj.reception.pop("owner_capable", None)
                    session_obj.dispatch_registration_valid = (
                        session_obj.login_registration_valid and DISPATCH_CAP in reg.capabilities
                    )
                    auth_ok = True
                    async with db.session_factory() as db_sess:
                        dev_row = await db_sess.get(Device, device_id)
                        if dev_row is None or not constant_time_equals(dev_row.token_hash, session_obj.auth_token_hash):
                            auth_ok = False
                        elif ws_hub.get_session(device_id) is session_obj:
                            dev_row.pool_name = reg.pool_name or dev_row.pool_name
                            dev_row.device_type = infer_device_type(
                                reg.device_type,
                                model_name=reg.model,
                                android_api=reg.android_api,
                                capabilities=reg.capabilities,
                                pool_name=dev_row.pool_name,
                                device_id=device_id,
                            )
                            esp = dev_row.device_type == "esp32"
                            session_obj.monitor_platform = "esp32" if esp else "android"
                            session_obj.monitor_version = (reg.firmware_version if esp else "") or reg.app_version
                            session_obj.monitor_battery = reg.esp32_battery if esp else reg.phone_battery
                            dev_row.model_name = reg.model
                            dev_row.android_api = reg.android_api
                            dev_row.screen_w = reg.screen_w
                            dev_row.screen_h = reg.screen_h
                            dev_row.capabilities = reg.capabilities
                            dev_row.installed_packages = reg.installed_packages
                            dev_row.esp32_ready = reg.esp32_ready
                            dev_row.esp32_touch_ready = reg.esp32_touch_ready
                            dev_row.esp32_battery = reg.esp32_battery
                            dev_row.phone_battery = reg.phone_battery
                            # Keep "busy" if a task is currently holding lease on this device across brief reconnect
                            if dev_row.status != "busy":
                                dev_row.status = "idle"
                            dev_row.last_heartbeat_at = utcnow()
                            await db_sess.commit()

                    if not auth_ok:
                        await websocket.close(code=4401, reason="Unauthorized device credentials")
                        break
                    if ws_hub.get_session(device_id) is not session_obj:
                        break

                    try:
                        from app.services.wechat_cs_channel import record_device_connection_change

                        await record_device_connection_change(db, device_id=device_id, connected=True)
                    except Exception:
                        logger.warning("Failed to record reconnect event for device %s", device_id)

                    supports_managed = MANAGED_PROFILE_CAPABILITY in (reg.capabilities or [])
                    if not ws_hub.mark_registered(
                        device_id,
                        protocol_version=reg.protocol_version,
                        supported_methods=reg.supported_methods,
                        capabilities=reg.capabilities,
                        firmware_version=reg.firmware_version,
                        reset_reason=reg.reset_reason,
                        min_free_heap=reg.min_free_heap,
                        largest_dma_block=reg.largest_dma_block,
                        psram_free=reg.psram_free,
                        wifi_channel=reg.wifi_channel,
                        wifi_disconnects=reg.wifi_disconnects,
                        cmd_executed=reg.cmd_executed,
                        cmd_errors=reg.cmd_errors,
                        cmd_max_us=reg.cmd_max_us,
                        supports_wechat_managed_profile=supports_managed,
                        session=session_obj,
                        wake_waiters=False,
                    ):
                        break
                    try:
                        from app.services.wechat_cs_channel import rehydrate_device_permanent_verifications

                        await rehydrate_device_permanent_verifications(
                            db,
                            ws_hub,
                            device_id=device_id,
                        )
                    except Exception:
                        logger.warning("Failed to rehydrate permanent WeChat verifications for device %s", device_id)
                    if req_id:
                        reg_result: dict[str, object] = {
                            "ok": True,
                            "device_id": device_id,
                            "server_protocol_version": "1.1",
                            "heartbeat_interval_sec": 15,
                        }
                        if supports_managed:
                            async with db.session_factory() as mp_sess:
                                reg_result["wechat_managed_profile"] = await resolve_device_managed_profile(
                                    mp_sess,
                                    device_id=device_id,
                                    expected_token_hash=session_obj.auth_token_hash,
                                )
                                await mp_sess.commit()
                        sent = await ws_hub.send_session_raw(
                            session_obj,
                            {
                                "jsonrpc": "2.0",
                                "id": req_id,
                                "result": reg_result,
                            },
                            require_registered=True,
                        )
                        if not sent:
                            break
                    ws_hub.notify_reconnected(device_id, session=session_obj)
                    # Non-blocking wake-up so WS receive loop never stalls waiting on DB/scheduler
                    dispatcher.request_dispatch()

                elif method == "device.heartbeat":
                    if ws_hub.get_session(device_id) is not session_obj:
                        break
                    if not session_obj.registered:
                        await _safe_send_error(ws_hub, session_obj, req_id, -32002, "Device not registered")
                        continue
                    hb = DeviceHeartbeatParams.model_validate(params)
                    if (ws_hub.on_usage and session_obj.registered and "app_usage" in params
                            and ws_hub.get_session(device_id) is session_obj):
                        try:
                            ws_hub.on_usage(session_obj, params["app_usage"])
                        except Exception:
                            logger.warning("Skipped optional device usage batch")
                    esp = session_obj.monitor_platform == "esp32"
                    battery = hb.esp32_battery if esp else hb.phone_battery
                    if (0 <= session_obj.monitor_battery <= 10) != (0 <= battery <= 10):
                        session_obj.monitor_due = 0
                    session_obj.monitor_battery = battery
                    if esp and hb.firmware_version and hb.firmware_version != session_obj.monitor_version:
                        session_obj.monitor_version = hb.firmware_version
                        session_obj.monitor_due = 0
                    session_obj.reception_mono = time.monotonic()
                    session_obj.reception = {
                        "readers": tuple(c for c in hb.capabilities if c.startswith("passive_")),
                        "tasks": tuple(c for c in hb.capabilities if c.startswith("superbots_task_")),
                        "window_ocr": hb.wechat_window_ocr,
                        "listener_enabled": hb.wechat_listener_enabled,
                        "listener_connected": hb.wechat_listener_connected,
                        "a11y": hb.a11y_enabled, "screen_on": hb.screen_on,
                        "unlocked": hb.wechat_unlocked, "paused": hb.paused,
                        "patrol_age_ms": hb.wechat_patrol_age_ms, "scan_age_ms": hb.wechat_scan_age_ms,
                        "managed": "wechat_scoped_ingress_v1" in hb.capabilities,
                    }
                    if settings.superbots_login_verification:
                        session_obj.reception["login_capable"] = CAPABILITY in hb.capabilities
                        session_obj.reception["owner_capable"] = OWNER_CAPABILITY in hb.capabilities
                    session_obj.paused = hb.paused
                    session_obj.uptime_s = hb.uptime_s
                    session_obj.min_free_heap = hb.min_free_heap
                    session_obj.largest_dma_block = hb.largest_dma_block
                    session_obj.psram_free = hb.psram_free
                    session_obj.wifi_channel = hb.wifi_channel
                    session_obj.wifi_disconnects = hb.wifi_disconnects
                    session_obj.cmd_executed = hb.cmd_executed
                    session_obj.cmd_errors = hb.cmd_errors
                    session_obj.cmd_max_us = hb.cmd_max_us
                    session_obj.rssi = hb.rssi
                    if hb.capabilities:
                        session_obj.capabilities = list(hb.capabilities)
                    if hb.firmware_version:
                        session_obj.firmware_version = hb.firmware_version

                    # Throttle DB writes: flush only on meaningful telemetry change or periodic interval
                    bat_bucket_phone = hb.phone_battery // 5 if hb.phone_battery >= 0 else -1
                    bat_bucket_esp = hb.esp32_battery // 5 if hb.esp32_battery >= 0 else -1
                    snapshot_key = (
                        hb.foreground_pkg,
                        tuple(hb.capabilities) if hb.capabilities else (),
                        hb.esp32_ready,
                        hb.esp32_touch_ready,
                        hb.paused,
                        bat_bucket_phone,
                        bat_bucket_esp,
                    )
                    now_mono = time.monotonic()
                    need_flush = (
                        snapshot_key != session_obj.last_flushed_snapshot
                        or (now_mono - session_obj.last_db_flush_mono) >= settings.heartbeat_db_flush_sec
                    )
                    if need_flush:
                        resumed_from_pause = False
                        async with db.session_factory() as db_sess:
                            dev_row = await db_sess.get(Device, device_id)
                            if dev_row is not None:
                                dev_row.foreground_pkg = hb.foreground_pkg
                                if hb.capabilities:
                                    dev_row.capabilities = hb.capabilities
                                dev_row.esp32_ready = hb.esp32_ready
                                dev_row.esp32_touch_ready = hb.esp32_touch_ready
                                dev_row.esp32_battery = hb.esp32_battery
                                dev_row.phone_battery = hb.phone_battery
                                dev_row.last_heartbeat_at = utcnow()
                                if hb.paused and dev_row.status == "idle":
                                    dev_row.status = "paused"
                                elif not hb.paused and dev_row.status in ("offline", "paused"):
                                    resumed_from_pause = dev_row.status == "paused"
                                    dev_row.status = "idle"
                                await db_sess.commit()
                        session_obj.last_flushed_snapshot = snapshot_key
                        session_obj.last_db_flush_mono = now_mono
                        if resumed_from_pause:
                            dispatcher.request_dispatch()

                    if req_id:
                        if ws_hub.get_session(device_id) is not session_obj or not session_obj.registered:
                            break
                        if session_obj.login_cancel_params:
                            await check_pending_prompt(db, ws_hub, session_obj)
                        hb_result: dict[str, object] = {"ok": True}
                        if session_obj.supports_wechat_managed_profile:
                            async with db.session_factory() as mp_sess:
                                hb_result["wechat_managed_profile"] = await resolve_device_managed_profile(
                                    mp_sess,
                                    device_id=device_id,
                                    expected_token_hash=session_obj.auth_token_hash,
                                )
                                await mp_sess.commit()
                        if not await ws_hub.send_session_raw(
                            session_obj,
                            {
                                "jsonrpc": "2.0",
                                "id": req_id,
                                "result": hb_result,
                            },
                            require_registered=True,
                        ):
                            break

                elif method == REPORT and settings.superbots_login_verification:
                    evidence = Evidence.model_validate(params)
                    result = await accept_evidence(db, ws_hub, session_obj, evidence)
                    if req_id and not await ws_hub.send_session_raw(
                        session_obj, {"jsonrpc": "2.0", "id": req_id, "result": result},
                        require_registered=True,
                    ):
                        break

                elif method == "wechat.managedProfile":
                    if ws_hub.get_session(device_id) is not session_obj:
                        break
                    if not session_obj.registered:
                        await _safe_send_error(ws_hub, session_obj, req_id, -32002, "Device not registered")
                        continue
                    if req_id:
                        async with db.session_factory() as mp_sess:
                            managed_profile = await resolve_device_managed_profile(
                                mp_sess,
                                device_id=device_id,
                                expected_token_hash=session_obj.auth_token_hash,
                            )
                            await mp_sess.commit()
                        if not await ws_hub.send_session_raw(
                            session_obj,
                            {
                                "jsonrpc": "2.0",
                                "id": req_id,
                                "result": {
                                    "ok": True,
                                    "wechat_managed_profile": managed_profile,
                                },
                            },
                            require_registered=True,
                        ):
                            break

                elif method in ("event.push", "event.pushEventWithAck"):
                    if ws_hub.get_session(device_id) is not session_obj:
                        break
                    evt = DeviceEventPush.model_validate(params)
                    if evt.type == owner_events.EVENT:
                        # Never overtake an earlier WECHAT_CHAT_LIVE on this connection.
                        if not _enqueue_rpc_event(
                            ws_hub=ws_hub, dispatcher=dispatcher, device_id=device_id, session_obj=session_obj,
                            req_id=req_id, event_type=evt.type, payload=evt.payload, owner_db=db,
                        ):
                            await _safe_send_error(ws_hub, session_obj, req_id, -32010, "Session disconnected")
                    elif evt.type == "WECHAT_CHAT_LIVE":
                        if not _enqueue_live_chat_event(
                            ws_hub=ws_hub,
                            dispatcher=dispatcher,
                            device_id=device_id,
                            session_obj=session_obj,
                            req_id=req_id,
                            event_type=evt.type,
                            payload=evt.payload,
                        ):
                            await _safe_send_error(ws_hub, session_obj, req_id, -32010, "Session disconnected")
                    elif evt.type in ("NOTIFICATION_RECEIVED", "WECHAT_OPERATOR_COMMAND"):
                        if _enqueue_queued_event(
                            ws_hub=ws_hub,
                            dispatcher=dispatcher,
                            device_id=device_id,
                            session_obj=session_obj,
                            event_type=evt.type,
                            payload=evt.payload,
                        ):
                            if req_id:
                                if not await ws_hub.send_session_raw(
                                    session_obj,
                                    {"jsonrpc": "2.0", "id": req_id, "result": {"ok": True, "queued": True}},
                                ):
                                    break
                        else:
                            await _safe_send_error(ws_hub, session_obj, req_id, -32010, "Session disconnected")
                    elif evt.type in ("WECHAT_CHAT_BACKFILL", "WECHAT_PATROL_HOME_CLEAN"):
                        if not _enqueue_rpc_event(
                            ws_hub=ws_hub,
                            dispatcher=dispatcher,
                            device_id=device_id,
                            session_obj=session_obj,
                            req_id=req_id,
                            event_type=evt.type,
                            payload=evt.payload,
                        ):
                            await _safe_send_error(ws_hub, session_obj, req_id, -32010, "Session disconnected")
                    elif evt.type == "WECHAT_CONTACT_VERIFIED":
                        if not _enqueue_rpc_event(
                            ws_hub=ws_hub,
                            dispatcher=dispatcher,
                            device_id=device_id,
                            session_obj=session_obj,
                            req_id=req_id,
                            event_type=evt.type,
                            payload=evt.payload,
                            enqueue_fn=ws_hub.enqueue_contact_verify_job,
                        ):
                            await _safe_send_error(ws_hub, session_obj, req_id, -32010, "Session disconnected")
                    else:
                        evt_res = await dispatcher.handle_device_event(device_id, evt.type, evt.payload)
                        if req_id:
                            if not await ws_hub.send_session_raw(
                                session_obj,
                                {
                                    "jsonrpc": "2.0",
                                    "id": req_id,
                                    "result": evt_res if isinstance(evt_res, dict) else {"ok": True},
                                },
                            ):
                                break

                elif method == "device.ping":
                    if ws_hub.get_session(device_id) is not session_obj:
                        break
                    if req_id:
                        if not await ws_hub.send_session_raw(
                            session_obj,
                            {"jsonrpc": "2.0", "id": req_id, "result": {"ok": True, "ts_ms": int(time.time() * 1000)}},
                        ):
                            break

                else:
                    ws_hub.frames_rejected += 1
                    await _safe_send_error(ws_hub, session_obj, req_id, -32601, f"Unknown method: {method}")

            except ValidationError as exc:
                ws_hub.frames_rejected += 1
                err_type = exc.errors()[0].get("type", "validation_error") if exc.errors() else type(exc).__name__
                logger.warning(
                    "Device %s sent invalid params for %s (error_code=WS_INVALID_PARAMS, err_type=%s)",
                    device_id,
                    method,
                    err_type,
                )
                await _safe_send_error(ws_hub, session_obj, req_id, -32602, f"Invalid params for {method}")
            except Exception as exc:
                logger.warning(
                    "Device %s frame handler error for %s (error_code=WS_FRAME_HANDLER_ERROR, exc_type=%s)",
                    device_id,
                    method,
                    type(exc).__name__,
                )
                await _safe_send_error(ws_hub, session_obj, req_id, -32000, "WS_FRAME_HANDLER_ERROR")

    except WebSocketDisconnect:
        logger.info("Device %s disconnected", device_id)
    except Exception as exc:
        logger.warning("Device %s WS loop error (error_code=WS_LOOP_ERROR, exc_type=%s)", device_id, type(exc).__name__)
    finally:
        was_current = await ws_hub.detach(device_id, session_obj)
        # Only mark offline if no newer replacement session has already taken over this device_id
        if was_current and ws_hub.get_session(device_id) is None:
            async with db.session_factory() as db_sess:
                if ws_hub.get_session(device_id) is None:
                    dev_row = await db_sess.get(Device, device_id)
                    if dev_row is not None and dev_row.status != "busy":
                        dev_row.status = "offline"
                        await db_sess.commit()
            if ws_hub.get_session(device_id) is None:
                try:
                    from app.services.wechat_cs_channel import record_device_connection_change

                    await record_device_connection_change(db, device_id=device_id, connected=False)
                except Exception:
                    logger.warning("Failed to record disconnect event for device %s", device_id)


def _enqueue_queued_event(
    *,
    ws_hub,
    dispatcher,
    device_id: str,
    session_obj,
    event_type: str,
    payload: dict[str, Any],
) -> bool:
    async def _run_queued_event() -> None:
        if session_obj.closed or ws_hub.get_session(device_id) is not session_obj:
            return
        await dispatcher.handle_device_event(device_id, event_type, payload)

    return ws_hub.enqueue_session_job(device_id, session_obj, _run_queued_event)


def _enqueue_rpc_event(
    *,
    ws_hub,
    dispatcher,
    device_id: str,
    session_obj,
    req_id: Any,
    event_type: str,
    payload: dict[str, Any],
    enqueue_fn=None,
    owner_db=None,
) -> bool:
    async def _send_res(res_payload: dict[str, Any]) -> None:
        if req_id and not session_obj.closed and ws_hub.get_session(device_id) is session_obj:
            try:
                await ws_hub.send_raw(
                    device_id,
                    {"jsonrpc": "2.0", "id": req_id, "result": res_payload},
                    session=session_obj,
                )
            except RpcCallError:
                pass

    async def _run_rpc_event() -> None:
        if session_obj.closed or ws_hub.get_session(device_id) is not session_obj:
            return
        try:
            if owner_db is not None and event_type == owner_events.EVENT:
                evt_res = await owner_events.manual(owner_db, ws_hub, session_obj, device_id, payload)
            else:
                evt_res = await dispatcher.handle_device_event(device_id, event_type, payload)
            await _send_res(evt_res if isinstance(evt_res, dict) else {"ok": True})
        except Exception as exc:
            logger.warning(
                "Ordered %s handler failed for device %s (error_code=DEVICE_EVENT_SERVER_ERROR, exc_type=%s)",
                event_type,
                device_id,
                type(exc).__name__,
            )
            await _send_res({"ok": False, "error_code": "DEVICE_EVENT_SERVER_ERROR"})

    target_enqueue = enqueue_fn or ws_hub.enqueue_session_job
    return target_enqueue(device_id, session_obj, _run_rpc_event)


def _enqueue_live_chat_event(
    *,
    ws_hub,
    dispatcher,
    device_id: str,
    session_obj,
    req_id: Any,
    event_type: str,
    payload: dict[str, Any],
) -> bool:
    acked = False

    async def _send_live_ack(res_payload: dict[str, Any]) -> None:
        nonlocal acked
        if req_id and not acked:
            acked = True
            if session_obj.closed or ws_hub.get_session(device_id) is not session_obj:
                return
            try:
                await ws_hub.send_raw(
                    device_id,
                    {"jsonrpc": "2.0", "id": req_id, "result": res_payload},
                    session=session_obj,
                )
            except RpcCallError:
                pass

    async def _run_live_event() -> None:
        if session_obj.closed or ws_hub.get_session(device_id) is not session_obj:
            return
        try:
            evt_res = await dispatcher.handle_device_event(
                device_id,
                event_type,
                payload,
                ack_sender=_send_live_ack,
            )
            if req_id and not acked:
                await _send_live_ack(
                    evt_res
                    if isinstance(evt_res, dict)
                    else {
                        "ok": False,
                        "accepted": False,
                        "error_code": "LIVE_CHAT_UNHANDLED",
                        "error_detail": "实时消息未能受理，请重试",
                        "recovery_hint": "实时消息未能受理，请重试",
                    }
                )
        except Exception as exc:
            logger.warning(
                "Ordered WECHAT_CHAT_LIVE handler failed for device %s (error_code=LIVE_CHAT_SERVER_ERROR, exc_type=%s)",
                device_id,
                type(exc).__name__,
            )
            if req_id and not acked:
                await _send_live_ack(
                    {
                        "ok": False,
                        "accepted": False,
                        "error_code": "LIVE_CHAT_SERVER_ERROR",
                        "error_detail": "服务端处理实时消息异常，请稍后重试",
                        "recovery_hint": "请稍后重试或重新核验当前联系人",
                    }
                )

    return ws_hub.enqueue_session_job(device_id, session_obj, _run_live_event)


async def _safe_send_error(ws_hub, session_obj, req_id, code: int, message: str) -> None:
    if req_id is None:
        return
    try:
        await ws_hub.send_session_raw(
            session_obj,
            {"jsonrpc": "2.0", "id": req_id, "error": {"code": code, "message": message}},
        )
    except Exception:
        pass
