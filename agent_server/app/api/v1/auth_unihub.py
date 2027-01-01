from __future__ import annotations

import secrets
import time
from datetime import timedelta
from typing import Any
from urllib.parse import parse_qsl, urlencode, urlsplit, urlunsplit

from fastapi import APIRouter, Depends, HTTPException, Query, Request, status
from fastapi.responses import RedirectResponse
from pydantic import BaseModel, Field
from sqlalchemy import delete, select
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import settings
from app.core.auth import get_current_user, get_db_session
from app.core.security import create_session_token, generate_token, hash_secret
from app.db.models import Device, PendingPhone, Tenant, User, resolve_device_type, utcnow
from app.services.unihub_client import (
    UniHubClient,
    UniHubError,
    format_auth_status_error,
    sanitize_upstream_message,
)
from app.services.wallet_ledger import ensure_wallet

router = APIRouter(prefix="/api/v1/auth", tags=["auth-unihub"])

# Short-lived in-memory state store for UniHub Web SSO CSRF protection (10 min TTL)
_OAUTH_STATES: dict[str, tuple[float, str]] = {}


def _prune_states() -> None:
    now = time.time()
    expired = [k for k, (exp, _) in _OAUTH_STATES.items() if exp < now]
    for k in expired:
        _OAUTH_STATES.pop(k, None)


def _get_unihub_client(request: Request) -> UniHubClient:
    client = getattr(request.app.state, "unihub", None)
    return client if isinstance(client, UniHubClient) else UniHubClient()


async def _default_tenant_id(session: AsyncSession) -> str | None:
    res = await session.execute(select(Tenant).order_by(Tenant.created_at.asc()).limit(1))
    t = res.scalar_one_or_none()
    return t.id if t else None


async def _upsert_unihub_user(
    session: AsyncSession,
    *,
    unihub_user_id: str,
    account_id: str = "",
    access_tier: str = "paid",
    name: str = "",
    email: str = "",
    phone: str = "",
    default_role: str = "user",
) -> User:
    res = await session.execute(select(User).where(User.unihub_user_id == unihub_user_id))
    user = res.scalar_one_or_none()
    if user is None:
        short = unihub_user_id.replace("-", "")[:10]
        base_username = (email.split("@")[0] if email else f"uh_{short}")[:48]
        tenant_id = await _default_tenant_id(session)
        for attempt in range(4):
            existing_u = (await session.execute(select(User).where(User.username == base_username))).scalar_one_or_none()
            if attempt == 0 and existing_u is None:
                username = base_username
            elif attempt == 0:
                username = f"{base_username}_{short[:4]}"
            else:
                username = f"{base_username[:40]}_{secrets.token_hex(4)}"
            try:
                async with session.begin_nested():
                    user = User(
                        unihub_user_id=unihub_user_id,
                        unihub_account_id=account_id,
                        unihub_access_tier=access_tier or "paid",
                        username=username,
                        display_name=name or username,
                        email=email,
                        phone=phone,
                        role=default_role,
                        tenant_id=tenant_id,
                    )
                    session.add(user)
                    await session.flush()
                break
            except IntegrityError:
                existing_by_uh = (
                    await session.execute(select(User).where(User.unihub_user_id == unihub_user_id))
                ).scalar_one_or_none()
                if existing_by_uh is not None:
                    user = existing_by_uh
                    break
                if attempt == 3:
                    raise
        await ensure_wallet(session, user.id)
    else:
        if account_id:
            user.unihub_account_id = account_id
        if access_tier:
            user.unihub_access_tier = access_tier
        if name:
            user.display_name = name
        if email:
            user.email = email
        if phone:
            user.phone = phone
    return user


class PhoneEnrollmentRequest(BaseModel, extra="forbid"):
    # A per-install random value generated locally. It never appears in a printed code or URL.
    installation_key: str = Field(pattern=r"^[a-f0-9]{64}$", repr=False)


def _enrollment_id(key: str) -> str:
    return "tl-qr-" + hash_secret("touchlink-installation:" + key)[:32]


@router.post("/phone-enrollment")
async def enroll_phone(
    req: PhoneEnrollmentRequest,
    request: Request,
    session: AsyncSession = Depends(get_db_session),
):
    from app.services.wechat_cs_superbots import enforce_rate_limit, extract_client_ip

    enforce_rate_limit(request, scope="phone_enroll", subject=extract_client_ip(request), limit=30)
    enforce_rate_limit(request, scope="phone_enroll_total", subject="all", limit=600)
    device_id = _enrollment_id(req.installation_key)
    now = utcnow()
    # Keep anonymous installations outside the scheduler. No MAC address or Wi-Fi data is needed.
    await session.execute(delete(PendingPhone).where(PendingPhone.expires_at <= now))
    if await session.get(Device, device_id) is not None:
        await session.commit()
        return {"device_id": device_id, "state": "registered", "online": request.app.state.ws_hub.is_connected(device_id)}
    if await session.get(PendingPhone, device_id) is None:
        session.add(PendingPhone(id=device_id, expires_at=now + timedelta(days=1)))
        try:
            await session.commit()
        except IntegrityError:
            await session.rollback()
            if await session.get(PendingPhone, device_id) is None:
                raise HTTPException(status_code=409, detail="请重新确认手机注册") from None
    else:
        await session.commit()
    return {"device_id": device_id, "state": "pending_owner", "online": False}


async def _ensure_user_device(
    session: AsyncSession,
    *,
    user: User,
    preferred_device_id: str = "",
    installation_key: str = "",
    model_name: str = "",
    pool_name: str = "standard",
) -> dict[str, Any]:
    """Auto-provisions or rebinds an Android device for the signed-in user (no manual token copying)."""
    dev: Device | None = None
    preferred_id = preferred_device_id.strip()
    if len(preferred_id) > 64:
        raise HTTPException(status_code=422, detail="Device ID exceeds 64 characters")
    enrolled = preferred_id.startswith("tl-qr-")
    if enrolled and (not installation_key or _enrollment_id(installation_key) != preferred_id):
        raise HTTPException(status_code=403, detail="请使用登记时的手机确认归属")
    preferred_taken_by_other = False
    if preferred_id:
        candidate = await session.get(Device, preferred_id)
        if candidate is not None:
            # A pooled or tenant-provisioned device without a personal owner is
            # already allocated. Only reuse a device belonging to this account.
            if candidate.owner_user_id == user.id:
                dev = candidate
            elif enrolled:
                raise HTTPException(status_code=409, detail="这台手机已有归属，请使用原账号登录")
            else:
                preferred_taken_by_other = True
        elif enrolled:
            # Consume this receipt in the same transaction as creating the owned phone.
            result = await session.execute(delete(PendingPhone).where(
                PendingPhone.id == preferred_id, PendingPhone.expires_at > utcnow(),
            ))
            if result.rowcount != 1:
                raise HTTPException(status_code=409, detail="登记已过期或已确认，请刷新后重试")
    if dev is None and (not preferred_id or preferred_taken_by_other):
        res = await session.execute(
            select(Device)
            .where(Device.owner_user_id == user.id, ~Device.id.startswith("tl-qr-"))
            .order_by(Device.created_at.asc()).limit(1)
        )
        dev = res.scalar_one_or_none()

    fresh_token = generate_token("devtok")
    if dev is None:
        if preferred_id and not preferred_taken_by_other:
            dev_id = preferred_id
        else:
            dev_id = f"tl-{user.id[-8:]}-{secrets.token_hex(3)}"
            while await session.get(Device, dev_id) is not None:
                dev_id = f"tl-{user.id[-8:]}-{secrets.token_hex(4)}"
        # Another login may allocate the same preferred id between SELECT and
        # INSERT. Roll back only the failed insert, preserving the account transaction.
        await session.flush()
        for attempt in range(3):
            try:
                async with session.begin_nested():
                    dev = Device(
                        id=dev_id,
                        tenant_id=None,
                        owner_user_id=user.id,
                        pool_name="standard" if enrolled else pool_name or "standard",
                        device_type="phone" if enrolled else "",
                        token_hash=hash_secret(fresh_token),
                        model_name=model_name,
                        status="offline",
                    )
                    session.add(dev)
                    await session.flush()
                break
            except IntegrityError:
                if enrolled:
                    raise HTTPException(status_code=409, detail="设备归属已更新，请重新登录") from None
                if attempt == 2 or await session.get(Device, dev_id) is None:
                    raise
                dev_id = f"tl-{user.id[-8:]}-{secrets.token_hex(4)}"
    else:
        dev.owner_user_id = user.id
        dev.token_hash = hash_secret(fresh_token)
        if model_name:
            dev.model_name = model_name
    await session.flush()
    return {
        "device_id": dev.id,
        "device_token": fresh_token,
        "pool_name": dev.pool_name,
        "trust_tier": dev.trust_tier,
    }


def _issue_user_jwt(user: User) -> str:
    return create_session_token(
        {
            "sub": user.id,
            "role": user.role,
            "tenant_id": user.tenant_id or "",
            "unihub_user_id": user.unihub_user_id or "",
        },
        secret=settings.effective_jwt_secret,
        expire_hours=settings.jwt_expire_hours,
    )


def _serialize_user(user: User) -> dict[str, Any]:
    return {
        "id": user.id,
        "unihub_user_id": user.unihub_user_id,
        "unihub_account_id": user.unihub_account_id,
        "unihub_access_tier": user.unihub_access_tier,
        "username": user.username,
        "display_name": user.display_name or user.username,
        "email": user.email,
        "phone": user.phone,
        "role": user.role,
        "tenant_id": user.tenant_id,
        "reputation_score": user.reputation_score,
        "created_at": user.created_at.isoformat() if user.created_at else None,
    }


@router.get("/unihub/config")
async def get_unihub_public_config(request: Request):
    client = _get_unihub_client(request)
    return {
        "unihub_enabled": client.is_configured,
        "web_sso_enabled": client.is_web_sso_configured,
        "unihub_origin": client.origin,
        "unihub_app_id": client.app_id,
        "dev_login_enabled": not settings.is_prod,
    }


def _sanitize_return_to(raw: str) -> str:
    candidate = (raw or "").strip()
    if not candidate.startswith("/") or candidate.startswith("//") or candidate.startswith("/\\"):
        return "/console"
    if any(ord(ch) < 32 for ch in candidate):
        return "/console"
    parsed = urlsplit(candidate)
    if parsed.scheme or parsed.netloc or not parsed.path.startswith("/"):
        return "/console"
    blocked_keys = {"token", "access_token", "device_code", "channel_token", "mcp_token", "api_key", "secret"}
    secret_prefixes = ("tl_sb_", "tl_sbd_", "tl_mcp_", "devtok_")
    filtered_q = [
        (k, v)
        for k, v in parse_qsl(parsed.query, keep_blank_values=True)
        if k.lower() not in blocked_keys and not v.startswith(secret_prefixes)
    ]
    return urlunsplit(("", "", parsed.path, urlencode(filtered_q), ""))


@router.get("/unihub/login-url")
async def get_unihub_web_login_url(
    request: Request,
    intent: str = Query(default="login"),
    return_to: str = Query(default="/console"),
    ref: str = Query(default=""),
):
    client = _get_unihub_client(request)
    if not client.is_web_sso_configured:
        raise HTTPException(
            status_code=503,
            detail="灵指网页授权登录暂未就绪，请使用账号密码或验证码登录",
        )
    _prune_states()
    state = secrets.token_urlsafe(24)
    safe_return = _sanitize_return_to(return_to)
    _OAUTH_STATES[state] = (time.time() + 600, safe_return)
    login_url = client.build_web_login_url(state=state, intent=intent, ref=ref)
    return {"login_url": login_url, "state": state}


@router.get("/unihub/callback")
async def unihub_web_callback(
    request: Request,
    code: str = Query(default=""),
    state: str = Query(default=""),
    session: AsyncSession = Depends(get_db_session),
):
    _prune_states()
    entry = _OAUTH_STATES.pop(state, None)
    if not code or entry is None:
        raise HTTPException(status_code=400, detail="登录状态无效或已过期，请重试")
    _, return_to = entry
    client = _get_unihub_client(request)
    try:
        exchanged = await client.exchange_web_code(code=code)
    except UniHubError as exc:
        raise HTTPException(status_code=exc.status_code, detail=sanitize_upstream_message(exc.detail)) from exc

    uh_uid = str(exchanged.get("userId") or "").strip()
    if not uh_uid:
        raise HTTPException(status_code=400, detail="登录凭证校验失败，请重试")
    reg_email = str(exchanged.get("registrationEmail") or "").strip()

    user = await _upsert_unihub_user(
        session,
        unihub_user_id=uh_uid,
        email=reg_email,
        default_role="user",
    )
    await session.commit()
    token = _issue_user_jwt(user)
    sep = "&" if "?" in return_to else "?"
    return RedirectResponse(url=f"{return_to}{sep}{urlencode({'token': token})}", status_code=302)


class UniHubDeviceExchangeRequest(BaseModel):
    installation_key: str = Field(default="", pattern=r"^([a-f0-9]{64})?$", repr=False)
    unihub_access_token: str = Field(..., min_length=8)
    device_id: str = ""
    model_name: str = ""
    pool_name: str = "standard"
    auto_provision_device: bool = True


@router.post("/unihub/device-exchange")
async def exchange_unihub_device_token(
    req: UniHubDeviceExchangeRequest,
    request: Request,
    session: AsyncSession = Depends(get_db_session),
):
    """
    Android App native UniHub login exchange:
      1. App completes /api/device/native/* directly with UniHub and receives 8h Device Bearer.
      2. App posts that Device Bearer here; TouchLink Server verifies it via UniHub GET /api/device/session.
      3. TouchLink upserts the local User + Wallet, issues a TouchLink JWT, and auto-binds a Device Token.
    """
    client = _get_unihub_client(request)
    try:
        uh_sess = await client.get_device_session(req.unihub_access_token)
    except UniHubError as exc:
        raise HTTPException(status_code=exc.status_code, detail=sanitize_upstream_message(exc.detail)) from exc

    user = await _upsert_unihub_user(
        session,
        unihub_user_id=uh_sess.user_id,
        account_id=uh_sess.account_id,
        access_tier=uh_sess.access_tier,
        name=uh_sess.name,
        email=uh_sess.email,
        phone=uh_sess.phone,
        default_role="user",
    )
    device_creds = None
    if req.auto_provision_device:
        device_creds = await _ensure_user_device(
            session,
            user=user,
            preferred_device_id=req.device_id,
            installation_key=req.installation_key,
            model_name=req.model_name,
            pool_name=req.pool_name,
        )
    wallet = await ensure_wallet(session, user.id)
    await session.commit()

    return {
        "access_token": _issue_user_jwt(user),
        "token_type": "bearer",
        "user": _serialize_user(user),
        "device": device_creds,
        "wallet": {
            "available_cents": wallet.available_cents,
            "frozen_escrow_cents": wallet.frozen_escrow_cents,
            "pending_claim_cents": wallet.pending_claim_cents,
            "token_credits": getattr(wallet, "token_credits", 0),
        },
    }


class UniHubNativePasswordRequest(BaseModel):
    identifier_type: str = "email"  # email | phone | username
    identifier: str = Field(..., min_length=2)
    password: str = Field(..., min_length=1)


@router.post("/unihub/native-login")
async def unihub_native_password_login(
    req: UniHubNativePasswordRequest,
    request: Request,
    session: AsyncSession = Depends(get_db_session),
):
    """Web Console & App proxy for UniHub native password login (zero clientSecret needed)."""
    client = _get_unihub_client(request)
    try:
        res = await client.native_password_login(
            identifier_type=req.identifier_type,
            identifier=req.identifier,
            password=req.password,
        )
        uh_token = str(res.get("accessToken") or "").strip()
        if not uh_token:
            raise HTTPException(status_code=400, detail=format_auth_status_error(str(res.get("status") or "")))
        uh_sess = await client.get_device_session(uh_token)
    except UniHubError as exc:
        raise HTTPException(status_code=exc.status_code, detail=sanitize_upstream_message(exc.detail)) from exc

    user = await _upsert_unihub_user(
        session,
        unihub_user_id=uh_sess.user_id,
        account_id=uh_sess.account_id,
        access_tier=uh_sess.access_tier,
        name=uh_sess.name,
        email=uh_sess.email,
        phone=uh_sess.phone,
        default_role="user",
    )
    wallet = await ensure_wallet(session, user.id)
    await session.commit()
    return {
        "access_token": _issue_user_jwt(user),
        "unihub_access_token": uh_token,
        "token_type": "bearer",
        "user": _serialize_user(user),
        "wallet": {
            "available_cents": wallet.available_cents,
            "frozen_escrow_cents": wallet.frozen_escrow_cents,
            "pending_claim_cents": wallet.pending_claim_cents,
            "token_credits": getattr(wallet, "token_credits", 0),
        },
    }


@router.get("/unihub/native-methods")
async def unihub_native_methods(request: Request):
    client = _get_unihub_client(request)
    try:
        return await client.native_get_methods()
    except UniHubError as exc:
        raise HTTPException(status_code=exc.status_code, detail=sanitize_upstream_message(exc.detail)) from exc


class UniHubCodeSendRequest(BaseModel):
    intent: str = "login"  # login | register
    identifier_type: str = "phone"  # phone | email
    identifier: str = Field(..., min_length=3)


@router.post("/unihub/native-code/send")
async def unihub_native_code_send(req: UniHubCodeSendRequest, request: Request):
    client = _get_unihub_client(request)
    try:
        return await client.native_send_code(
            intent=req.intent,
            identifier_type=req.identifier_type,
            identifier=req.identifier,
        )
    except UniHubError as exc:
        raise HTTPException(status_code=exc.status_code, detail=sanitize_upstream_message(exc.detail)) from exc


class UniHubCodeResendRequest(BaseModel):
    verification_id: str = Field(..., min_length=6)


@router.post("/unihub/native-code/resend")
async def unihub_native_code_resend(req: UniHubCodeResendRequest, request: Request):
    client = _get_unihub_client(request)
    try:
        return await client.native_resend_code(verification_id=req.verification_id)
    except UniHubError as exc:
        raise HTTPException(status_code=exc.status_code, detail=sanitize_upstream_message(exc.detail)) from exc


class UniHubCodeVerifyRequest(BaseModel):
    verification_id: str = Field(..., min_length=6)
    code: str = Field(..., min_length=4)
    password: str = ""


@router.post("/unihub/native-code/verify")
async def unihub_native_code_verify(
    req: UniHubCodeVerifyRequest,
    request: Request,
    session: AsyncSession = Depends(get_db_session),
):
    client = _get_unihub_client(request)
    try:
        res = await client.native_verify_code(
            verification_id=req.verification_id,
            code=req.code,
            password=req.password,
        )
        uh_token = str(res.get("accessToken") or "").strip()
        if not uh_token:
            raise HTTPException(status_code=400, detail=format_auth_status_error(str(res.get("status") or "")))
        uh_sess = await client.get_device_session(uh_token)
    except UniHubError as exc:
        raise HTTPException(status_code=exc.status_code, detail=sanitize_upstream_message(exc.detail)) from exc

    user = await _upsert_unihub_user(
        session,
        unihub_user_id=uh_sess.user_id,
        account_id=uh_sess.account_id,
        access_tier=uh_sess.access_tier,
        name=uh_sess.name,
        email=uh_sess.email,
        phone=uh_sess.phone,
        default_role="user",
    )
    wallet = await ensure_wallet(session, user.id)
    await session.commit()
    return {
        "access_token": _issue_user_jwt(user),
        "unihub_access_token": uh_token,
        "token_type": "bearer",
        "user": _serialize_user(user),
        "wallet": {
            "available_cents": wallet.available_cents,
            "frozen_escrow_cents": wallet.frozen_escrow_cents,
            "pending_claim_cents": wallet.pending_claim_cents,
            "token_credits": getattr(wallet, "token_credits", 0),
        },
    }


class DevLoginRequest(BaseModel):
    username: str = "demo_admin"
    display_name: str = ""
    role: str = "admin"  # admin | tenant_ops | user
    device_id: str = ""
    model_name: str = ""
    auto_provision_device: bool = False


@router.post("/dev-login")
async def dev_quick_login(
    req: DevLoginRequest,
    session: AsyncSession = Depends(get_db_session),
):
    """Dev-only quick login for local offline development when UniHub is not configured."""
    if settings.is_prod:
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="dev-login is disabled in prod")

    uname = req.username.strip() or "demo_admin"
    res = await session.execute(select(User).where(User.username == uname))
    user = res.scalar_one_or_none()
    if user is None:
        tenant_id = await _default_tenant_id(session)
        safe_role = req.role if req.role in ("admin", "tenant_ops", "user") else "user"
        user = User(
            username=uname,
            display_name=req.display_name.strip() or uname,
            role=safe_role,
            tenant_id=tenant_id,
        )
        session.add(user)
        await session.flush()

    wallet = await ensure_wallet(session, user.id)
    device_creds = None
    if req.auto_provision_device:
        device_creds = await _ensure_user_device(
            session,
            user=user,
            preferred_device_id=req.device_id,
            model_name=req.model_name,
        )
    await session.commit()
    return {
        "access_token": _issue_user_jwt(user),
        "token_type": "bearer",
        "user": _serialize_user(user),
        "device": device_creds,
        "wallet": {
            "available_cents": wallet.available_cents,
            "frozen_escrow_cents": wallet.frozen_escrow_cents,
            "pending_claim_cents": wallet.pending_claim_cents,
            "token_credits": getattr(wallet, "token_credits", 0),
        },
    }


@router.get("/me")
async def get_me(
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    wallet = await ensure_wallet(session, user.id)
    devs_res = await session.execute(select(Device).where(Device.owner_user_id == user.id))
    devices = [
        {
            "id": d.id,
            "device_type": resolve_device_type(d),
            "model_name": d.model_name,
            "status": d.status,
            "pool_name": d.pool_name,
            "trust_tier": d.trust_tier,
            "esp32_touch_ready": d.esp32_touch_ready,
            "capabilities": d.capabilities,
        }
        for d in devs_res.scalars().all()
    ]
    await session.commit()
    return {
        "user": _serialize_user(user),
        "wallet": {
            "currency": wallet.currency,
            "available_cents": wallet.available_cents,
            "frozen_escrow_cents": wallet.frozen_escrow_cents,
            "pending_claim_cents": wallet.pending_claim_cents,
            "total_earned_cents": wallet.total_earned_cents,
            "total_spent_cents": wallet.total_spent_cents,
            "token_credits": getattr(wallet, "token_credits", 0),
        },
        "devices": devices,
    }
