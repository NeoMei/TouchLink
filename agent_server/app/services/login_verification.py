"""Targeted, non-executing login checks on an existing SuperBots grant."""
from __future__ import annotations

import hashlib
import hmac
import json
import secrets
import time
from contextlib import asynccontextmanager
from dataclasses import dataclass, field
from datetime import timedelta
from typing import Annotated, Literal

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field, model_validator
from sqlalchemy import select, text
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import settings
from app.core.security import constant_time_equals, hash_secret
from app.db.models import (
    Device, LoginInventory, LoginVerification, ServiceSubscription, Tenant, User,
    WeChatCsChannelGrant, resolve_device_type, utcnow,
)
from app.gateway.ws_hub import DeviceSession, RpcCallError
from app.services.wechat_cs_device_assignment import SHARED_POOL_NAMES
from app.services.wechat_cs_superbots import _as_utc, _grant_matches_subscription

CAPABILITY = "wechat_login_verification_v1"
OWNER_CAPABILITY = "wechat_owner_confirmation_v1"
OWNER_PREFIX = "own_"
Hex = Annotated[str, Field(pattern=r"^[a-f0-9]{64}$")]
COMMAND = "wechat.loginVerification"
REPORT = "wechat.loginVerificationEvent"
TTL = 120
Identifier = Annotated[str, Field(pattern=r"^[A-Za-z0-9_-]{1,128}$")]
Revision = Annotated[int, Field(ge=1, le=9007199254740991)]


class Login(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    candidateId: Identifier
    inventoryRev: Revision
    agentId: Identifier
    agentRev: Revision
    purpose: Literal["bind", "rebind"]
    expectedGrantRev: int = Field(ge=0, le=9007199254740991)
    expectedAccountId: Identifier | None = None

    @model_validator(mode="after")
    def validate_purpose(self):
        if self.purpose == "rebind":
            if not self.expectedAccountId or not self.expectedGrantRev:
                raise ValueError("missing rebind context")
        elif "expectedAccountId" in self.model_fields_set or self.expectedGrantRev:
            raise ValueError("unexpected bind context")
        return self


class OwnerRequest(BaseModel):
    """Opaque refs only. No session cookie, WeChat ID or SSO user ID crosses this API."""
    model_config = ConfigDict(extra="forbid", strict=True, hide_input_in_errors=True)

    requestId: Annotated[str, Field(pattern=r"^[a-f0-9]{32}$")]
    tenantId: Identifier
    accountId: Identifier
    memberId: Identifier
    checkRef: Hex
    principalRef: Hex
    subjectRef: Hex
    deviceRef: Hex
    instanceRef: Hex
    epoch: Revision
    authRev: Revision
    grantRev: Revision
    expectedRev: int = Field(ge=0, le=2147483646)


class Evidence(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    verificationId: Identifier
    candidateId: Identifier
    inventoryRev: Revision
    deviceRef: Identifier
    instanceRef: Identifier
    epoch: Revision
    authRev: Revision
    seq: int = Field(ge=1, le=4)
    event: Literal["acknowledged", "returning", "confirmed", "rejected", "invalidated"]
    ownerContext: Hex | None = None
    ownerConsent: bool | None = None
    observedDigest: str | None = Field(default=None, pattern="^[a-f0-9]{64}$")
    reason: Literal[
        "USER_REJECTED", "LOCKED", "IDENTITY_CHANGED", "INSTANCE_UNCERTAIN",
        "UNREADABLE", "BUSY", "UNAVAILABLE", "TIMEOUT",
    ] | None = None


def _ref(*parts: object) -> str:
    data = json.dumps(["tl-login-v1", *parts], separators=(",", ":")).encode()
    return hmac.new(settings.effective_jwt_secret.encode(), data, hashlib.sha256).hexdigest()


@dataclass
class Target:
    grant: WeChatCsChannelGrant
    device: Device
    phone: DeviceSession | None
    inventory: LoginInventory
    tenant: str
    blockers: list[str]
    principal: str = field(default="", repr=False)

    def owner_key(self, verification_id: str) -> str:
        return _ref("owner-principal", self.grant.id, verification_id, self.principal)

    def can_confirm_owner(self) -> bool:
        return bool(settings.superbots_owner_confirmation and self.principal and self.phone
                    and self.phone.owner_registration_valid and self.phone.reception.get("owner_capable"))

    def candidate(self) -> dict:
        grant = self.grant
        slot = grant.wechat_clone_slot or "primary"
        return {
            "candidateId": _ref("candidate", grant.id),
            "inventoryRev": self.inventory.revision,
            "app": "wechat",
            "deviceRef": _ref("device", self.tenant, grant.user_id, self.device.id),
            "instanceRef": _ref("instance", self.device.id, "wechat", slot),
            "maskedIdentity": f"{grant.wechat_id[0]}***{grant.wechat_id[-2:]}",
            "capabilities": [] if self.blockers else ["verify"],
            "blockers": self.blockers,
        }

    def identity(self, check: LoginVerification) -> dict:
        candidate = self.candidate()
        return {
            **({"ownerContext": check.request_hash} if check.id.startswith(OWNER_PREFIX) else {}),
            "verificationId": check.id,
            "candidateId": candidate["candidateId"],
            "inventoryRev": check.inventory_rev,
            "deviceRef": candidate["deviceRef"],
            "instanceRef": candidate["instanceRef"],
            "epoch": check.inventory_rev,
            "authRev": self.grant.binding_version,
        }

    def result(self, check: LoginVerification) -> dict:
        refresh(check, self)
        data = self.identity(check)
        data.update(
            seq=check.seq, state=check.state, expiresAt=_as_utc(check.expires_at).isoformat(),
            maskedIdentity=self.candidate()["maskedIdentity"],
        )
        if check.state == "confirmed":
            data.update(
                subjectRef=_ref("subject", self.tenant or self.grant.user_id, "wechat", self.grant.wechat_id),
                proofRef=_ref("owner-proof" if check.id.startswith(OWNER_PREFIX) else "proof",
                              check.id, check.request_hash, check.session_id, check.inventory_rev),
            )
        if check.reason:
            data["reason"] = check.reason
        return data


@asynccontextmanager
async def transaction(db):
    async with db.session_factory() as session, session.begin():
        # SQLite ignores SELECT FOR UPDATE. Serialize before reading any ticket.
        if session.get_bind().dialect.name == "sqlite":
            await session.execute(text("BEGIN IMMEDIATE"))
        yield session


async def load_target(session: AsyncSession, hub, grant_id: str, token_hash: str | None = None) -> Target:
    """Lock in binding order, then revalidate the grant and live device in this transaction."""
    sub_id = await session.scalar(select(WeChatCsChannelGrant.subscription_id).where(
        WeChatCsChannelGrant.id == grant_id,
    ))
    if not sub_id:
        raise HTTPException(401, "INVALID_GRANT")
    sub = await session.get(ServiceSubscription, sub_id, with_for_update=True)
    grant = await session.get(WeChatCsChannelGrant, grant_id, with_for_update=True)
    if (not grant or grant.revoked_at or grant.active_subscription_id != sub_id
            or grant.provider != "superbots" or (token_hash and not constant_time_equals(grant.token_hash, token_hash))):
        raise HTTPException(401, "INVALID_GRANT")
    if not sub or not _grant_matches_subscription(grant, sub)[0]:
        raise HTTPException(403, "STALE_GRANT")

    user = await session.get(User, grant.user_id, with_for_update=True)
    device = await session.get(Device, grant.bound_device_id, with_for_update=True)
    if (not user or user.status != "active" or not device or device.owner_user_id != user.id
            or resolve_device_type(device) != "phone"
            or device.pool_name.strip().lower() in SHARED_POOL_NAMES | {"clean_hw"}):
        raise HTTPException(403, "DEVICE_FORBIDDEN")
    tenant = user.tenant_id or ""
    if (sub.tenant_id and sub.tenant_id != tenant) or (device.tenant_id and device.tenant_id != tenant):
        raise HTTPException(403, "DEVICE_FORBIDDEN")
    if tenant:
        team = await session.get(Tenant, tenant)
        if not team or team.status != "active":
            raise HTTPException(403, "DEVICE_FORBIDDEN")

    phone = hub.get_session(device.id)
    blockers = []
    if (grant.wechat_clone_slot or "primary") != "primary":
        blockers.append("INSTANCE_UNSUPPORTED")
    if (not phone or phone.closed or not phone.registered or not phone.authenticated
            or not constant_time_equals(device.token_hash, phone.auth_token_hash)
            or (utcnow() - phone.last_seen).total_seconds() > settings.heartbeat_timeout_sec):
        blockers.append("OFFLINE")
        phone = None
    elif (not phone.login_registration_valid or COMMAND not in phone.supported_methods
          or not phone.reception.get("login_capable")):
        blockers.append("UNSUPPORTED")
    elif time.monotonic() - phone.reception_mono > settings.heartbeat_timeout_sec:
        blockers.append("OFFLINE")
    elif phone.paused or device.status != "idle":
        blockers.append("BUSY")
    elif phone.reception.get("unlocked") is not True or not phone.reception.get("screen_on"):
        blockers.append("LOCKED")
    elif not phone.reception.get("a11y"):
        blockers.append("UNAVAILABLE")

    fingerprint = _ref(
        "inventory", tenant, user.id, grant.binding_version, grant.wechat_id, grant.wechat_clone_slot,
        device.id, device.token_hash, phone.ws_session_id if phone else None, blockers,
    )
    inventory = await session.get(LoginInventory, grant_id, with_for_update=True)
    if inventory is None:
        inventory = LoginInventory(grant_id=grant_id, fingerprint=fingerprint, revision=1)
        session.add(inventory)
    elif inventory.fingerprint != fingerprint:
        inventory.fingerprint = fingerprint
        inventory.revision += 1
    return Target(grant, device, phone, inventory, tenant, blockers, (user.unihub_user_id or "").strip())


def finish(check: LoginVerification, state: str, reason: str = "") -> None:
    check.state = state
    check.reason = reason
    check.seq += 1
    check.active_device_id = None


def refresh(check: LoginVerification, target: Target) -> None:
    if not check.active_device_id:
        return
    if _as_utc(check.expires_at) <= utcnow():
        finish(check, "expired", "TIMEOUT")
    elif check.id.startswith(OWNER_PREFIX) and (
        not target.can_confirm_owner() or check.start_key != target.owner_key(check.id)
    ):
        finish(check, "rejected", "OWNER_CHANGED")
    elif (check.grant_id != target.grant.id or check.inventory_rev != target.inventory.revision
          or target.blockers or not target.phone or check.session_id != target.phone.ws_session_id):
        finish(check, "rejected", target.blockers[0] if target.blockers else "IDENTITY_CHANGED")


async def start(session: AsyncSession, target: Target, body: Login, key: str):
    request_hash = _ref("request", body.model_dump())
    existing = await session.scalar(select(LoginVerification).where(LoginVerification.start_key == key))
    if existing:
        if existing.request_hash != request_hash:
            raise HTTPException(409, "IDEMPOTENCY_CONFLICT")
        refresh(existing, target)
        return existing, False
    if (body.candidateId != target.candidate()["candidateId"]
            or body.inventoryRev != target.inventory.revision):
        raise HTTPException(409, "STALE_INVENTORY")
    if target.blockers or not target.phone:
        raise HTTPException(409, target.blockers[0] if target.blockers else "OFFLINE")
    return await _reserve(session, target, secrets.token_hex(16), request_hash, key)


async def start_owner(session: AsyncSession, target: Target, body: OwnerRequest, key: str):
    if key != body.requestId or not target.can_confirm_owner():
        raise HTTPException(409, "OWNER_UNAVAILABLE")
    # Only the native SB session of the TL device owner can request consent.
    # Neither a channel grant alone nor a workspace administrator is an identity.
    uid_ref = hash_secret("sb-owner-v1:" + body.requestId + ":" + target.principal)
    identity = target.candidate()
    subject = _ref("subject", target.tenant or target.grant.user_id, "wechat", target.grant.wechat_id)
    account = "app_" + hash_secret(json.dumps([body.tenantId, "wechat", subject], separators=(",", ":")))
    if (not constant_time_equals(body.principalRef, uid_ref) or body.accountId != account
            or body.subjectRef != subject or body.epoch != target.inventory.revision
            or body.authRev != target.grant.binding_version or body.deviceRef != identity["deviceRef"]
            or body.instanceRef != identity["instanceRef"] or target.blockers):
        raise HTTPException(409, "OWNER_UNAVAILABLE")
    check_id = OWNER_PREFIX + body.requestId
    fingerprint = hash_secret(json.dumps(body.model_dump(), sort_keys=True, separators=(",", ":")))
    existing = await session.get(LoginVerification, check_id, with_for_update=True)
    if existing:
        if (existing.grant_id != target.grant.id or existing.request_hash != fingerprint
                or existing.start_key != target.owner_key(check_id)):
            raise HTTPException(409, "IDEMPOTENCY_CONFLICT")
        refresh(existing, target)
        return existing, False
    return await _reserve(session, target, check_id, fingerprint, target.owner_key(check_id))


async def _reserve(session, target, check_id: str, request_hash: str, key: str):
    active = await session.scalar(select(LoginVerification).where(
        LoginVerification.active_device_id == target.device.id,
    ).with_for_update())
    if active:
        if active.grant_id == target.grant.id or _as_utc(active.expires_at) <= utcnow():
            refresh(active, target)
        if active.active_device_id:
            raise HTTPException(409, "VERIFICATION_IN_PROGRESS")
        await session.flush()
    check = LoginVerification(
        id=check_id, grant_id=target.grant.id, start_key=key, request_hash=request_hash,
        active_device_id=target.device.id, session_id=target.phone.ws_session_id,
        inventory_rev=target.inventory.revision, expires_at=utcnow() + timedelta(seconds=TTL),
    )
    session.add(check)
    await session.flush()
    return check, True


async def get_check(session: AsyncSession, target: Target, verification_id: str) -> LoginVerification:
    check = await session.get(LoginVerification, verification_id, with_for_update=True)
    if not check or check.grant_id != target.grant.id:
        raise HTTPException(404, "UNKNOWN_VERIFICATION")
    refresh(check, target)
    return check


def command(target: Target, check: LoginVerification, kind: str) -> dict:
    params = {
        **target.identity(check), "kind": kind, "app": "wechat", "slot": "primary",
        "deviceId": target.device.id, "maskedIdentity": target.candidate()["maskedIdentity"],
        "expiresAt": _as_utc(check.expires_at).isoformat(),
    }
    if kind == "verify":
        if check.id.startswith(OWNER_PREFIX):
            params["kind"] = "verifyOwner"
        params["challenge"] = _ref("challenge", check.id, check.session_id)
        params["expectedDigest"] = hash_secret("match:" + params["challenge"] + ":" + target.grant.wechat_id)
    return params


async def send_command(hub, target: Target, check: LoginVerification, kind: str) -> bool:
    phone = target.phone
    if not phone or check.session_id != phone.ws_session_id:
        return False
    params = command(target, check, kind)
    # Only keep the cancellation envelope in memory, never an identity digest.
    phone.login_cancel_params = command(target, check, "cancel") if kind == "verify" else None
    try:
        return await hub.send_session_raw(
            phone, {"jsonrpc": "2.0", "method": COMMAND, "params": params}, require_registered=True,
        )
    except (RpcCallError, RuntimeError, OSError):
        return False


async def check_pending_prompt(db, hub, phone: DeviceSession) -> None:
    """Stop prompts on loss of authorization, even when SuperBots has stopped polling."""
    params = phone.login_cancel_params
    if not params:
        return
    async with transaction(db) as session:
        check_id = params["verificationId"]
        grant_id = await session.scalar(select(LoginVerification.grant_id).where(
            LoginVerification.id == check_id, LoginVerification.active_device_id == phone.device_id,
            LoginVerification.session_id == phone.ws_session_id,
        ))
        if grant_id:
            try:
                target = await load_target(session, hub, grant_id)
            except HTTPException:
                target = None
            check = await session.get(LoginVerification, check_id, with_for_update=True)
            if check and check.active_device_id:
                if not settings.superbots_login_verification or not target:
                    finish(check, "cancelled", "GRANT_INVALID")
                else:
                    refresh(check, target)
                    if check.active_device_id:
                        return
    if params is phone.login_cancel_params:
        phone.login_cancel_params = None
        await hub.send_session_raw(
            phone, {"jsonrpc": "2.0", "method": COMMAND, "params": params}, require_registered=True,
        )


def _observed(check: LoginVerification, challenge: str, account: str) -> str:
    purpose = "owner-proof:" + check.request_hash if check.id.startswith(OWNER_PREFIX) else "proof"
    return hash_secret(f"{purpose}:{challenge}:{account}")


async def accept_evidence(db, hub, phone: DeviceSession, event: Evidence) -> dict:
    denied = {"accepted": False}
    if (not settings.superbots_login_verification or not phone.registered
            or not phone.authenticated or hub.get_session(phone.device_id) is not phone):
        return denied
    async with transaction(db) as session:
        grant_id = await session.scalar(select(LoginVerification.grant_id).where(
            LoginVerification.id == event.verificationId,
            LoginVerification.session_id == phone.ws_session_id,
            LoginVerification.active_device_id == phone.device_id,
        ))
        if not grant_id:
            return denied
        try:
            target = await load_target(session, hub, grant_id)
        except HTTPException:
            return denied
        check = await get_check(session, target, event.verificationId)
        if (not check.active_device_id or target.phone is not phone
                or any(getattr(event, k) != v for k, v in target.identity(check).items())):
            return denied
        owner = check.id.startswith(OWNER_PREFIX)
        if (owner != (event.ownerContext is not None)
                or (event.ownerConsent is True) != (owner and event.event == "confirmed")):
            return denied
        if check.state == "acknowledged" and (event.seq, event.event) in (
            (1, "acknowledged"), (2, "returning"),
        ) and event.seq == check.seq:
            return {"accepted": True, "state": check.state, "seq": check.seq}
        if event.seq != check.seq + 1:
            return denied
        if event.event == "acknowledged" and check.state == "created":
            check.state = "acknowledged"
            check.seq = 1
        elif event.event == "returning" and check.state == "acknowledged" and check.seq == 1:
            check.seq = 2
        elif event.event == "confirmed" and check.state == "acknowledged" and check.seq == 2:
            challenge = _ref("challenge", check.id, check.session_id)
            if not constant_time_equals(event.observedDigest or "", _observed(check, challenge, target.grant.wechat_id)):
                target.inventory.revision += 1
                finish(check, "rejected", "IDENTITY_CHANGED")
            else:
                check.seq = 3
                check.state = "confirmed"
        elif (event.event == "rejected" and check.state != "confirmed") or (
            event.event == "invalidated" and check.state == "confirmed"
        ):
            if event.reason in ("IDENTITY_CHANGED", "INSTANCE_UNCERTAIN") or event.event == "invalidated":
                target.inventory.revision += 1
            finish(check, "expired" if event.reason == "TIMEOUT" else "rejected", event.reason or "USER_REJECTED")
        else:
            return denied
        if not check.active_device_id and (phone.login_cancel_params or {}).get("verificationId") == check.id:
            phone.login_cancel_params = None
        return {"accepted": True, "state": check.state, "seq": check.seq}


async def read_confirmed(db, hub, target, check, token_hash: str) -> dict:
    """Re-read the visible account for each proof disclosure, never just trust a snapshot.

    A cancel or account change must be able to win while the phone is reading.
    Do not reuse the previous transaction after this await.
    """
    challenge = secrets.token_hex(32)
    params = {**command(target, check, "recheck"), "challenge": challenge}
    try:
        reply = await hub.call_rpc(target.device.id, COMMAND, params, timeout=3, session=target.phone)
    except RpcCallError:
        reply = {}
    async with transaction(db) as session:
        fresh = await load_target(session, hub, target.grant.id, token_hash)
        current = await get_check(session, fresh, check.id)
        if current.state == "confirmed":
            expected = _observed(current, challenge, fresh.grant.wechat_id)
            if (fresh.phone is not target.phone or not isinstance(reply, dict)
                    or reply.get("verificationId") != current.id
                    or not constant_time_equals(str(reply.get("observedDigest", "")), expected)):
                fresh.inventory.revision += 1
                finish(current, "rejected", "IDENTITY_CHANGED" if reply else "UNAVAILABLE")
        return fresh.result(current)
