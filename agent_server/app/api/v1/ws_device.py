from __future__ import annotations

import logging

from fastapi import APIRouter, Query, WebSocket, WebSocketDisconnect

from app.core.protocol import DeviceEventPush, DeviceHeartbeatParams, DeviceRegisterParams
from app.core.security import hash_secret
from app.db.models import Device, utcnow

logger = logging.getLogger("agent_server.ws_device")

router = APIRouter(tags=["device-ws"])


@router.websocket("/ws/v1/device")
async def device_ws_endpoint(
    websocket: WebSocket,
    device_id: str = Query(..., min_length=2, max_length=64),
):
    auth_header = websocket.headers.get("authorization", "")
    token = auth_header.removeprefix("Bearer ").strip() if auth_header.lower().startswith("bearer ") else ""
    if not token:
        token = websocket.query_params.get("token", "").strip()

    db = websocket.app.state.db
    ws_hub = websocket.app.state.ws_hub
    dispatcher = websocket.app.state.dispatcher

    # Verify device_id + bearer token against provisioned Device table
    async with db.session_factory() as session:
        dev = await session.get(Device, device_id)
        if dev is None or not token or dev.token_hash != hash_secret(token):
            await websocket.close(code=4401, reason="Unauthorized device credentials")
            return

    await websocket.accept()
    session_obj = await ws_hub.attach(device_id, websocket)
    logger.info("Device %s connected via Reverse WebSocket", device_id)

    try:
        while True:
            frame = await websocket.receive_json()
            if not isinstance(frame, dict):
                continue

            ws_hub.touch(device_id)
            method = frame.get("method")
            req_id = frame.get("id")

            # RPC response to a server-initiated call
            if not method and req_id:
                ws_hub.resolve_response(device_id, frame)
                continue

            params = frame.get("params") or {}
            if method == "device.register":
                reg = DeviceRegisterParams.model_validate(params)
                async with db.session_factory() as db_sess:
                    dev_row = await db_sess.get(Device, device_id)
                    if dev_row is not None:
                        dev_row.pool_name = reg.pool_name or dev_row.pool_name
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
                        dev_row.status = "idle"
                        dev_row.last_heartbeat_at = utcnow()
                        await db_sess.commit()

                ws_hub.mark_registered(device_id)
                if req_id:
                    await ws_hub.send_raw(
                        device_id,
                        {"jsonrpc": "2.0", "id": req_id, "result": {"ok": True, "device_id": device_id}},
                    )
                # Trigger scheduler right away in case tasks were waiting for this device
                await dispatcher.dispatch_once()

            elif method == "device.heartbeat":
                hb = DeviceHeartbeatParams.model_validate(params)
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
                        if dev_row.status == "offline":
                            dev_row.status = "idle"
                        await db_sess.commit()

            elif method == "event.push":
                evt = DeviceEventPush.model_validate(params)
                await dispatcher.handle_device_event(device_id, evt.type, evt.payload)

    except WebSocketDisconnect:
        logger.info("Device %s disconnected", device_id)
    except Exception as exc:
        logger.warning("Device %s WS loop error: %s", device_id, exc)
    finally:
        await ws_hub.detach(device_id, session_obj)
        async with db.session_factory() as db_sess:
            dev_row = await db_sess.get(Device, device_id)
            if dev_row is not None:
                dev_row.status = "offline"
                await db_sess.commit()
