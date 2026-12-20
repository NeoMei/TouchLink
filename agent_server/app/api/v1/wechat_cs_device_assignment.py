from __future__ import annotations

from fastapi import APIRouter, Body, Depends, Request
from pydantic import BaseModel, Field
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.auth import get_current_user, get_db_session
from app.db.models import User
from app.services.wechat_cs_device_assignment import (
    disable_managed_device_assignment,
    enable_managed_device_assignment,
    get_managed_device_assignment_status,
)
from app.services.wechat_cs_superbots import enforce_rate_limit

router = APIRouter(prefix="/api/v1/services/wechat-cs/managed-device", tags=["wechat-cs-managed-device"])


class ManagedDeviceEnableRequest(BaseModel):
    subscription_id: str = Field(..., min_length=1, max_length=64)
    confirm_primary_only: bool = False


class ManagedDeviceDisableRequest(BaseModel):
    subscription_id: str = Field(..., min_length=1, max_length=64)


@router.get("/status")
async def get_managed_device_status(
    subscription_id: str = "",
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    return await get_managed_device_assignment_status(
        session,
        user=user,
        subscription_id=subscription_id,
    )


@router.post("/enable")
async def enable_managed_device_sync(
    req: ManagedDeviceEnableRequest,
    request: Request,
    user: User = Depends(get_current_user),
):
    enforce_rate_limit(request, scope="managed_device_sync", subject=user.id, limit=20, window_sec=60)
    return await enable_managed_device_assignment(
        request.app.state.db,
        user=user,
        subscription_id=req.subscription_id,
        confirm_primary_only=req.confirm_primary_only,
    )


@router.post("/disable")
async def disable_managed_device_sync(
    request: Request,
    req: ManagedDeviceDisableRequest | None = Body(default=None),
    subscription_id: str = "",
    user: User = Depends(get_current_user),
):
    enforce_rate_limit(request, scope="managed_device_sync", subject=user.id, limit=20, window_sec=60)
    eff_sub_id = (req.subscription_id if req else "") or subscription_id
    return await disable_managed_device_assignment(
        request.app.state.db,
        user=user,
        subscription_id=eff_sub_id,
    )
