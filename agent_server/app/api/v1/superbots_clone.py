"""Clone-only passive verification, target inspection and original receipt lookup."""
from typing import Literal

from fastapi import APIRouter, Depends, HTTPException, Request
from pydantic import Field
from pydantic_settings import BaseSettings, SettingsConfigDict
from sqlalchemy import BigInteger, Integer, String, select
from sqlalchemy.orm import Mapped, mapped_column

from app.api.v1.superbots_events import _authenticate
from app.core.security import constant_time_equals, hash_secret
from app.db.models import Base, ServiceSubscription, WeChatCsChannelGrant
from app.services.login_verification import Identifier, transaction
from app.services.passive_evidence import Digest, Observation, Sequence, Strict, observe, owned_phone
from app.services.superbots_events import _ref
from app.services.wechat_cs_superbots import _grant_matches_subscription, enforce_rate_limit

METHOD = "wechat.cloneObservation"
CAP = "passive_wechat_clone_v1"
router = APIRouter(prefix="/clone")


class Options(BaseSettings):
    model_config = SettingsConfigDict(env_file=".env", extra="ignore")
    superbots_clone_reception: bool = False


options = Options()


class Binding(Base):
    __tablename__ = "superbots_clone_bindings"
    grant_id: Mapped[str] = mapped_column(String(36), primary_key=True)
    epoch: Mapped[int] = mapped_column(BigInteger, default=0)
    start_seq: Mapped[int] = mapped_column(BigInteger, default=0)
    android_user: Mapped[int] = mapped_column(Integer, default=0)
    login_ref: Mapped[str] = mapped_column(String(64), default="")
    stream_id: Mapped[str] = mapped_column(String(64), default="")


class Verify(Strict):
    systemUser: int = Field(ge=1, le=21473)


class Bound(Strict):
    streamId: Digest


class Pull(Bound):
    afterSeq: Sequence


class Event(Strict):
    seq: Sequence
    targetRef: Digest
    originDigest: Digest
    live: bool
    text: str = Field(min_length=1, max_length=4096, pattern=r"\S")


class Preflight(Bound):
    targetRef: Digest
    kind: Literal["text", "attachment"]


class Receipt(Preflight):
    operationId: Identifier


class Evidence(Observation):
    systemUser: int
    windowId: int = Field(gt=0)
    latestSeq: Sequence
    event: Event | None = None
    listening: bool
    text: bool
    attachment: bool
    targetRef: Digest | None = None
    kind: Literal["text", "attachment"] | None = None
    operationId: Identifier | None = None
    receiptDigest: Digest | None = None


async def _lock(session, hub, token, body):
    sid = await session.scalar(select(WeChatCsChannelGrant.subscription_id).where(
        WeChatCsChannelGrant.token_hash == token))
    if not sid:
        raise HTTPException(401, "INVALID_GRANT")
    sub = await session.get(ServiceSubscription, sid, with_for_update=True)
    grant = await session.scalar(select(WeChatCsChannelGrant).where(
        WeChatCsChannelGrant.token_hash == token, WeChatCsChannelGrant.subscription_id == sid,
        WeChatCsChannelGrant.active_subscription_id == sid, WeChatCsChannelGrant.provider == "superbots",
        WeChatCsChannelGrant.revoked_at.is_(None),
    ).with_for_update())
    if not grant:
        raise HTTPException(401, "INVALID_GRANT")
    if not sub or grant.wechat_clone_slot != "clone" or not _grant_matches_subscription(grant, sub)[0]:
        raise HTTPException(403, "CLONE_REQUIRED")
    row = await session.get(Binding, grant.id, with_for_update=True)
    if not row:
        row = Binding(grant_id=grant.id)
        session.add(row)
        await session.flush()
    if isinstance(body, Bound) and body.streamId != row.stream_id:
        raise HTTPException(409, "STALE_CLONE")
    if isinstance(body, Pull) and body.afterSeq < row.start_seq:
        raise HTTPException(409, "BEFORE_ACTIVATION")
    if hub is None:  # offline disable, still authenticated against the exact clone grant
        return row
    user, device, phone = await owned_phone(session, hub, grant.user_id, grant.bound_device_id, METHOD, CAP)
    if sub.tenant_id and sub.tenant_id != user.tenant_id:
        raise HTTPException(403, "DEVICE_FORBIDDEN")
    if not all(phone.reception.get(k) for k in ("unlocked", "listener_enabled", "listener_connected")):
        raise HTTPException(409, "LISTENER_UNAVAILABLE")
    profile = body.systemUser if isinstance(body, Verify) else row.android_user
    scope = _ref("clone", user.tenant_id, user.id, device.id, device.token_hash, grant.id, sid,
                 grant.binding_version, grant.wechat_id, phone.ws_session_id, profile)
    if isinstance(body, Bound) and row.stream_id != _ref(scope, row.epoch, row.login_ref):
        raise HTTPException(409, "STALE_CLONE")
    ctx = {"systemUser": profile, "epoch": row.epoch, "authRev": grant.binding_version,
           "deviceRef": _ref("device", user.tenant_id or "", user.id, device.id), "subscriptionId": sid}
    return phone, row, scope, ctx, grant, user.tenant_id or user.id


async def _read(request, token, body, action):
    if not options.superbots_clone_reception:
        raise HTTPException(404, "NOT_ENABLED")
    db, hub = request.app.state.db, request.app.state.ws_hub
    enforce_rate_limit(request, scope="clone_reader", subject=token, limit=90)
    async with transaction(db) as session:
        phone, *_ = await _lock(session, hub, token, body)
    async with phone.login_command_lock:
        async with transaction(db) as session:
            peer, row, scope, ctx, grant, tenant = await _lock(session, hub, token, body)
            if peer is not phone:
                raise HTTPException(409, "STALE_CLONE")
            params = {**ctx, **body.model_dump(), "app": "wechat", "slot": "clone", "action": action}
            if isinstance(body, Bound):
                params["loginRef"] = row.login_ref
            account = grant.wechat_id
        proof = await observe(hub, phone, METHOD, params, Evidence)
        if (not proof.listening or proof.systemUser != ctx["systemUser"]
                or not constant_time_equals(proof.observedDigest, hash_secret(f"clone:{proof.challenge}:{account}"))
                or (isinstance(body, Bound) and (proof.loginRef != params["loginRef"] or (action != "pull" and not proof.targetRef)))
                or (isinstance(body, Preflight) and (proof.targetRef != body.targetRef or proof.kind != body.kind))
                or (action == "preflight" and not getattr(proof, body.kind))
                or (action == "receipt" and (proof.operationId != body.operationId or not proof.receiptDigest))):
            raise HTTPException(409, "CLONE_UNCONFIRMED")
        async with transaction(db) as session:
            peer, row, current, fresh, grant, tenant = await _lock(session, hub, token, body)
            if peer is not phone or scope != current or fresh != ctx:
                raise HTTPException(409, "STALE_CLONE")
            if isinstance(body, Verify):
                row.start_seq = proof.latestSeq
                row.epoch += 1
                row.login_ref = proof.loginRef
                row.android_user = proof.systemUser
                row.stream_id = _ref(scope, row.epoch, row.login_ref)
            result = {"deviceRef": ctx["deviceRef"], "authRev": grant.binding_version, "epoch": row.epoch,
                      "instanceRef": _ref("instance", phone.device_id, "wechat", "clone", row.android_user),
                      "accountId": _ref("subject", tenant, "wechat", account), "streamId": row.stream_id,
                      "capabilities": {"text": proof.text, "attachment": proof.attachment, "execute": False}}
            result["startSeq"] = row.start_seq
            if isinstance(body, Pull):
                item = proof.event
                if (body.afterSeq > proof.latestSeq or (item is None) != (body.afterSeq == proof.latestSeq)
                        or (item and item.seq != body.afterSeq + 1)):
                    raise HTTPException(409, "SEQUENCE_GAP")
                result["latestSeq"] = proof.latestSeq
                result["events"] = [] if not item else [{
                    "seq": item.seq, "eventId": _ref(row.stream_id, item.originDigest),
                    "kind": "inbound" if item.live else "backfill",
                    "target": {"kind": "private", "ref": item.targetRef},
                    "originDigest": item.originDigest, "text": item.text,
                }]
            elif isinstance(body, Bound):
                result["target"] = {"kind": "private", "ref": proof.targetRef}
            if isinstance(body, Receipt):
                result.update(operationId=body.operationId, receiptRef=_ref(row.stream_id, proof.receiptDigest))
            return {**result, "proofRef": _ref("clone-observation", action, params, proof.model_dump())}


@router.post("/verify")
async def verify(request: Request, body: Verify, token=Depends(_authenticate)):
    return await _read(request, token, body, "verify")


@router.post("/pull")
async def pull(request: Request, body: Pull, token=Depends(_authenticate)):
    return await _read(request, token, body, "pull")


@router.post("/inspect")
async def inspect_target(request: Request, body: Bound, token=Depends(_authenticate)):
    return await _read(request, token, body, "inspect")


@router.post("/preflight")
async def preflight(request: Request, body: Preflight, token=Depends(_authenticate)):
    return await _read(request, token, body, "preflight")


@router.post("/receipt")
async def receipt(request: Request, body: Receipt, token=Depends(_authenticate)):
    return await _read(request, token, body, "receipt")


@router.post("/disable")
async def disable(request: Request, body: Bound, token=Depends(_authenticate)):
    async with transaction(request.app.state.db) as session:
        row = await _lock(session, None, token, body)
        row.epoch += 1
        row.login_ref = row.stream_id = ""
        return {"disabled": True}
