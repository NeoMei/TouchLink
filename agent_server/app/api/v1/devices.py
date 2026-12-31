from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Request
from pydantic import BaseModel, Field
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import settings
from app.core.auth import get_current_tenant, get_db_session, require_admin
from app.core.security import generate_token, hash_secret
from app.db.models import Device, Tenant, resolve_device_type

router = APIRouter(prefix="/api/v1/devices", tags=["devices"])


class ProvisionDeviceRequest(BaseModel):
    device_id: str = Field(min_length=2, max_length=64)
    tenant_id: str | None = None  # None => shared pool
    pool_name: str = "standard"
    supported_app_groups: list[str] = Field(default_factory=list)


@router.post("/provision", dependencies=[Depends(require_admin)])
async def provision_device(
    req: ProvisionDeviceRequest,
    session: AsyncSession = Depends(get_db_session),
):
    raw_token = generate_token("devtok")
    dev = await session.get(Device, req.device_id)
    if dev is None:
        dev = Device(
            id=req.device_id,
            tenant_id=req.tenant_id,
            pool_name=req.pool_name,
            token_hash=hash_secret(raw_token),
            supported_app_groups=req.supported_app_groups,
            status="offline",
        )
        session.add(dev)
    else:
        dev.tenant_id = req.tenant_id
        dev.pool_name = req.pool_name
        dev.token_hash = hash_secret(raw_token)
        dev.supported_app_groups = req.supported_app_groups

    await session.commit()
    return {
        "device_id": dev.id,
        "tenant_id": dev.tenant_id,
        "pool_name": dev.pool_name,
        "device_token": raw_token,  # Paste into Android app Settings -> Device Bearer Token
    }


@router.get("")
async def list_devices(
    request: Request,
    tenant: Tenant = Depends(get_current_tenant),
    session: AsyncSession = Depends(get_db_session),
):
    res = await session.execute(
        select(Device).where(
            (Device.tenant_id == tenant.id) | ((Device.tenant_id.is_(None)) & (Device.owner_user_id.is_(None)))
        )
    )
    ws_hub = request.app.state.ws_hub
    results = []
    for d in res.scalars().all():
        is_dedicated = d.tenant_id == tenant.id
        sess = ws_hub.get_session(d.id)
        hide_shared_details = (not is_dedicated) and settings.is_prod
        results.append(
            {
                "device_id": d.id,
                "device_type": resolve_device_type(d),
                "tenant_id": d.tenant_id,
                "scope": "dedicated" if is_dedicated else "shared",
                "pool_name": d.pool_name,
                "model_name": d.model_name,
                "status": d.status,
                "ws_connected": ws_hub.is_connected(d.id),
                "paused": ws_hub.is_paused(d.id),
                "protocol_version": sess.protocol_version if sess else "",
                "firmware_version": sess.firmware_version if sess else "",
                "supported_methods": list(sess.supported_methods) if sess else [],
                "capabilities": d.capabilities,
                "installed_packages": [] if hide_shared_details else d.installed_packages,
                "foreground_pkg": "" if hide_shared_details else d.foreground_pkg,
                "phone_battery": d.phone_battery,
                "esp32_ready": d.esp32_ready,
                "esp32_touch_ready": d.esp32_touch_ready,
                "esp32_battery": d.esp32_battery,
                "runtime_health": (
                    {
                        "uptime_s": sess.uptime_s,
                        "rssi": sess.rssi,
                        "wifi_channel": sess.wifi_channel,
                        "wifi_disconnects": sess.wifi_disconnects,
                        "min_free_heap": sess.min_free_heap,
                        "largest_dma_block": sess.largest_dma_block,
                        "psram_free": sess.psram_free,
                        "cmd_executed": sess.cmd_executed,
                        "cmd_errors": sess.cmd_errors,
                        "cmd_max_us": sess.cmd_max_us,
                        "reset_reason": sess.reset_reason,
                    }
                    if sess and not hide_shared_details
                    else None
                ),
                "last_heartbeat_at": d.last_heartbeat_at.isoformat() if d.last_heartbeat_at else None,
            }
        )
    return results


@router.post("/{device_id}/pause")
async def pause_device(
    device_id: str,
    request: Request,
    tenant: Tenant = Depends(get_current_tenant),
    session: AsyncSession = Depends(get_db_session),
):
    dev = await session.get(Device, device_id)
    if (
        dev is None
        or (dev.tenant_id is not None and dev.tenant_id != tenant.id)
        or (dev.tenant_id is None and dev.owner_user_id is not None)
    ):
        raise HTTPException(status_code=404, detail="Device not found")
    await request.app.state.dispatcher.handle_device_event(device_id, "DEVICE_PAUSED", {})
    return {"ok": True, "device_id": device_id, "paused": True}


@router.post("/{device_id}/resume")
async def resume_device(
    device_id: str,
    request: Request,
    tenant: Tenant = Depends(get_current_tenant),
    session: AsyncSession = Depends(get_db_session),
):
    dev = await session.get(Device, device_id)
    if (
        dev is None
        or (dev.tenant_id is not None and dev.tenant_id != tenant.id)
        or (dev.tenant_id is None and dev.owner_user_id is not None)
    ):
        raise HTTPException(status_code=404, detail="Device not found")
    await request.app.state.dispatcher.handle_device_event(device_id, "DEVICE_RESUMED", {})
    return {"ok": True, "device_id": device_id, "paused": False}


@router.post("/{device_id}/stop")
async def emergency_stop_device(
    device_id: str,
    request: Request,
    tenant: Tenant = Depends(get_current_tenant),
    session: AsyncSession = Depends(get_db_session),
):
    dev = await session.get(Device, device_id)
    if (
        dev is None
        or (dev.tenant_id is not None and dev.tenant_id != tenant.id)
        or (dev.tenant_id is None and dev.owner_user_id is not None)
    ):
        raise HTTPException(status_code=404, detail="Device not found")
    ws_hub = request.app.state.ws_hub
    if not ws_hub.is_connected(device_id):
        return {"ok": False, "detail": "Device offline"}
    res: dict[str, Any] = await ws_hub.call_rpc(
        device_id, "emergency.stop", {"reason": "Remote API emergency stop"}, timeout=5.0
    )
    return {"ok": True, "device_reply": res}
