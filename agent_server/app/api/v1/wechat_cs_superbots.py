from __future__ import annotations

from fastapi import APIRouter, Body, Depends, Request
from pydantic import BaseModel, Field
from sqlalchemy.ext.asyncio import AsyncSession

from app.api.v1 import superbots_events, superbots_clone, superbots_group
from app.api.v1.dispatch import router as dispatch_router
from app.api.v1.handoff_bridge import router as handoff_router
from app.core.auth import get_current_user, get_db_session
from app.db.models import User
from app.services.wechat_cs_superbots import (
    approve_device_authorization,
    cancel_device_authorization,
    create_device_authorization,
    deny_device_authorization,
    enforce_rate_limit,
    extract_client_ip,
    get_consent_context_for_user,
    get_superbots_grant_status,
    poll_device_authorization,
    revoke_superbots_grant,
)

router = APIRouter(prefix="/api/v1/services/wechat-cs/superbots", tags=["wechat-cs-superbots"])
router.include_router(superbots_events.router)
router.include_router(superbots_clone.router)
router.include_router(superbots_group.router)
router.include_router(dispatch_router)
router.include_router(handoff_router)


class DeviceAuthCreateRequest(BaseModel):
    pass


class DeviceAuthCodeRequest(BaseModel):
    device_code: str = Field(..., min_length=1, max_length=256)


class ConsentApproveRequest(BaseModel):
    user_code: str = Field(..., min_length=1, max_length=32)
    subscription_id: str = Field(..., min_length=1, max_length=64)


class ConsentDenyRequest(BaseModel):
    user_code: str = Field(..., min_length=1, max_length=32)


class SuperBotsRevokeRequest(BaseModel):
    subscription_id: str = Field(default="", max_length=64)


@router.post("/device")
async def create_superbots_device_auth(
    request: Request,
    _: DeviceAuthCreateRequest | None = Body(default=None),
    session: AsyncSession = Depends(get_db_session),
):
    ip = extract_client_ip(request)
    enforce_rate_limit(request, scope="device_create", subject=ip, limit=20, window_sec=60)
    return await create_device_authorization(session, client_ip=ip)


@router.post("/poll")
async def poll_superbots_device_auth(
    req: DeviceAuthCodeRequest,
    request: Request,
):
    ip = extract_client_ip(request)
    enforce_rate_limit(request, scope="device_poll", subject=ip, limit=60, window_sec=60)
    return await poll_device_authorization(request.app.state.db, raw_device_code=req.device_code)


@router.post("/cancel")
async def cancel_superbots_device_auth(
    req: DeviceAuthCodeRequest,
    request: Request,
    session: AsyncSession = Depends(get_db_session),
):
    ip = extract_client_ip(request)
    enforce_rate_limit(request, scope="device_cancel", subject=ip, limit=60, window_sec=60)
    return await cancel_device_authorization(session, raw_device_code=req.device_code)


@router.get("/consent")
async def get_superbots_consent_context(
    request: Request,
    user_code: str = "",
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    enforce_rate_limit(request, scope="consent_lookup", subject=user.id, limit=30, window_sec=60)
    return await get_consent_context_for_user(
        session,
        user=user,
        raw_user_code=user_code,
        ws_hub=request.app.state.ws_hub,
    )


@router.post("/consent/approve")
async def approve_superbots_consent(
    req: ConsentApproveRequest,
    request: Request,
    user: User = Depends(get_current_user),
):
    enforce_rate_limit(request, scope="consent_decide", subject=user.id, limit=20, window_sec=60)
    return await approve_device_authorization(
        request.app.state.db,
        user=user,
        raw_user_code=req.user_code,
        subscription_id=req.subscription_id,
    )


@router.post("/consent/deny")
async def deny_superbots_consent(
    req: ConsentDenyRequest,
    request: Request,
    user: User = Depends(get_current_user),
):
    enforce_rate_limit(request, scope="consent_decide", subject=user.id, limit=20, window_sec=60)
    return await deny_device_authorization(
        request.app.state.db,
        user=user,
        raw_user_code=req.user_code,
    )


@router.get("/status")
async def get_superbots_status(
    subscription_id: str = "",
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    return await get_superbots_grant_status(session, user=user, subscription_id=subscription_id)


@router.post("/revoke")
async def revoke_superbots_consent(
    req: SuperBotsRevokeRequest | None = Body(default=None),
    subscription_id: str = "",
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    eff_sub_id = (req.subscription_id if req else "") or subscription_id
    return await revoke_superbots_grant(session, user=user, subscription_id=eff_sub_id)
