"""Server-to-server adapter. Never accept an operator JWT or a legacy MCP key."""
from __future__ import annotations

from contextlib import nullcontext
from typing import Annotated, Literal

from fastapi import APIRouter, Depends, Header, HTTPException, Request, Response
from sqlalchemy import or_, select

from app.config import settings
from app.core.security import hash_secret
from app.db.models import LoginVerification, WeChatCsChannelGrant
from app.services.login_verification import (
    OWNER_PREFIX, Identifier, Login, OwnerRequest, finish, get_check, load_target, read_confirmed,
    send_command, start, start_owner, transaction,
)
from app.services.wechat_cs_superbots import enforce_rate_limit

router = APIRouter(prefix="/api/v1/services/wechat-cs/superbots", tags=["superbots-login"])
IdempotencyKey = Annotated[Identifier, Header(alias="Idempotency-Key")]


async def _scope(request: Request, response: Response, authorization: str = Header("")):
    if not settings.superbots_login_verification:
        raise HTTPException(404, "NOT_ENABLED")
    response.headers["Cache-Control"] = "no-store"
    scheme, _, token = authorization.partition(" ")
    if scheme.lower() != "bearer" or not token.startswith("tl_sb_"):
        raise HTTPException(401, "INVALID_GRANT")
    token_hash = hash_secret(token)
    async with request.app.state.db.session_factory() as session:
        grant = (await session.execute(select(
            WeChatCsChannelGrant.id, WeChatCsChannelGrant.bound_device_id,
        ).where(
            WeChatCsChannelGrant.token_hash == token_hash,
            WeChatCsChannelGrant.revoked_at.is_(None),
        ))).one_or_none()
    if not grant:
        raise HTTPException(401, "INVALID_GRANT")
    return grant.id, token_hash, request.app.state.ws_hub.get_session(grant.bound_device_id)


@router.get("/login-candidates")
async def list_candidates(
    request: Request, scope=Depends(_scope),
    app: Literal["wechat", "xiaohongshu"] | None = None, deviceRef: Identifier | None = None,
):
    grant_id, token_hash, _ = scope
    async with transaction(request.app.state.db) as session:
        target = await load_target(session, request.app.state.ws_hub, grant_id, token_hash)
        item = target.candidate()
        matches = app in (None, "wechat") and deviceRef in (None, item["deviceRef"])
        return {"items": [item] if matches else [], "viewRev": item["inventoryRev"]}


def _purpose(verification_id: str, owner: bool):
    if (owner and not settings.superbots_owner_confirmation) or (
        verification_id and verification_id.startswith(OWNER_PREFIX) != owner
    ):
        raise HTTPException(404, "UNKNOWN_VERIFICATION")


async def _write(request, scope, key, *, login: Login | OwnerRequest | None = None,
                 verification_id: str = "", owner: bool = False):
    _purpose(verification_id, owner)
    grant_id, token_hash, phone = scope
    db, hub = request.app.state.db, request.app.state.ws_hub
    digest = hash_secret(f"{grant_id}:{key}")
    if login:
        enforce_rate_limit(request, scope="login_verify", subject=grant_id, limit=20)
    # Keep wire order identical to commit order for this device, without holding
    # a database lock while waiting on socket I/O.
    async with phone.login_command_lock if phone else nullcontext():
        async with transaction(db) as session:
            target = await load_target(session, hub, grant_id, token_hash)
            conflict_filter = LoginVerification.cancel_key == digest
            if not login:
                conflict_filter = or_(
                    LoginVerification.start_key == digest,
                    (LoginVerification.cancel_key == digest) & (LoginVerification.id != verification_id),
                )
            conflict = await session.scalar(select(LoginVerification.id).where(conflict_filter))
            if conflict:
                raise HTTPException(409, "IDEMPOTENCY_CONFLICT")
            if login:
                if target.phone is not phone:
                    raise HTTPException(409, "STALE_INVENTORY")
                if isinstance(login, OwnerRequest):
                    check, dispatch = await start_owner(session, target, login, key)
                else:
                    check, dispatch = await start(session, target, login, digest)
            else:
                check = await get_check(session, target, verification_id)
                dispatch = bool(check.active_device_id)
                if dispatch:
                    check.cancel_key = digest
                    finish(check, "cancelled")
            result = target.result(check)
        if dispatch:
            sent = await send_command(hub, target, check, "verify" if login else "cancel")
            if login and not sent:
                async with transaction(db) as session:
                    check = await get_check(session, target, check.id)
                    if check.active_device_id:
                        finish(check, "rejected", "OFFLINE")
                    result = target.result(check)
    if result["state"] == "confirmed":
        return await read_confirmed(db, hub, target, check, token_hash)
    return result


@router.post("/login-verifications", status_code=202)
async def start_verification(request: Request, login: Login, key: IdempotencyKey, scope=Depends(_scope)):
    return await _write(request, scope, key, login=login)


@router.get("/login-verifications/{verificationId}")
async def get_verification(request: Request, verificationId: Identifier, scope=Depends(_scope)):
    return await _read(request, verificationId, scope, False)


async def _read(request, verificationId, scope, owner: bool):
    _purpose(verificationId, owner)
    grant_id, token_hash, _ = scope
    db, hub = request.app.state.db, request.app.state.ws_hub
    async with transaction(db) as session:
        target = await load_target(session, hub, grant_id, token_hash)
        check = await get_check(session, target, verificationId)
        if check.state != "confirmed":
            return target.result(check)
    return await read_confirmed(db, hub, target, check, token_hash)


@router.post("/login-verifications/{verificationId}/cancel")
async def cancel_verification(
    request: Request, verificationId: Identifier, key: IdempotencyKey, scope=Depends(_scope),
):
    return await _write(request, scope, key, verification_id=verificationId)


@router.post("/owner-verifications", status_code=202)
async def start_owner_verification(request: Request, body: OwnerRequest, key: IdempotencyKey, scope=Depends(_scope)):
    return await _write(request, scope, key, login=body, owner=True)


@router.get("/owner-verifications/{verificationId}")
async def get_owner_verification(request: Request, verificationId: Identifier, scope=Depends(_scope)):
    return await _read(request, verificationId, scope, True)


@router.post("/owner-verifications/{verificationId}/cancel")
async def cancel_owner_verification(
    request: Request, verificationId: Identifier, key: IdempotencyKey, scope=Depends(_scope),
):
    return await _write(request, scope, key, verification_id=verificationId, owner=True)
