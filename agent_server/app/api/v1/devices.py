from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Request
from pydantic import BaseModel, Field
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.auth import get_current_tenant, get_db_session, require_admin
from app.core.security import generate_token, hash_secret
from app.db.models import Device, Tenant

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
        select(Device).where((Device.tenant_id == tenant.id) | (Device.tenant_id.is_(None)))
    )
    ws_hub = request.app.state.ws_hub
    return [
        {
            "device_id": d.id,
            "tenant_id": d.tenant_id,
            "scope": "dedicated" if d.tenant_id == tenant.id else "shared",
            "pool_name": d.pool_name,
            "model_name": d.model_name,
            "status": d.status,
            "ws_connected": ws_hub.is_connected(d.id),
            "capabilities": d.capabilities,
            "installed_packages": d.installed_packages,
            "foreground_pkg": d.foreground_pkg,
            "phone_battery": d.phone_battery,
            "esp32_ready": d.esp32_ready,
            "esp32_touch_ready": d.esp32_touch_ready,
            "esp32_battery": d.esp32_battery,
            "last_heartbeat_at": d.last_heartbeat_at.isoformat() if d.last_heartbeat_at else None,
        }
        for d in res.scalars().all()
    ]


@router.post("/{device_id}/stop")
async def emergency_stop_device(
    device_id: str,
    request: Request,
    tenant: Tenant = Depends(get_current_tenant),
    session: AsyncSession = Depends(get_db_session),
):
    dev = await session.get(Device, device_id)
    if dev is None or (dev.tenant_id is not None and dev.tenant_id != tenant.id):
        raise HTTPException(status_code=404, detail="Device not found")
    ws_hub = request.app.state.ws_hub
    if not ws_hub.is_connected(device_id):
        return {"ok": False, "detail": "Device offline"}
    res: dict[str, Any] = await ws_hub.call_rpc(
        device_id, "emergency.stop", {"reason": "Remote API emergency stop"}, timeout=5.0
    )
    return {"ok": True, "device_reply": res}
