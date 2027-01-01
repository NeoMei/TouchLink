"""Private-only Xiaohongshu intake. No WeChat subscription, profile or delivery dependencies."""
from contextlib import asynccontextmanager
import hashlib
import hmac
import json
import secrets
from typing import Annotated, Literal

from fastapi import APIRouter, Depends, Header, HTTPException, Request, Response
from pydantic import Field
from pydantic_settings import BaseSettings, SettingsConfigDict
from sqlalchemy import BigInteger, Boolean, String, UniqueConstraint, select, text
from sqlalchemy.orm import Mapped, mapped_column

from app.config import settings
from app.core.auth import get_current_user
from app.core.security import constant_time_equals, hash_secret
from app.db.models import Base, Device, User
from app.services.passive_evidence import Digest, Observation, Sequence, Strict, observe, owned_phone

METHOD = "xiaohongshu.privateObservation"
CAP = "passive_xhs_private_v1"
Id = Annotated[str, Field(pattern=r"^[A-Za-z0-9_-]{1,128}$")]


class Options(BaseSettings):
    model_config = SettingsConfigDict(env_file=".env", extra="ignore")
    superbots_xhs_reception: bool = False


options = Options()


def _gate(response: Response):
    response.headers["Cache-Control"] = "no-store"
    if not options.superbots_xhs_reception:
        raise HTTPException(404, "NOT_ENABLED")


router = APIRouter(prefix="/api/v1/services/xhs/superbots", dependencies=[Depends(_gate)])


def _ref(*args):
    raw = json.dumps(["xhs-v1", *args], separators=(",", ":")).encode()
    return hmac.new(settings.effective_jwt_secret.encode(), raw, hashlib.sha256).hexdigest()


class Grant(Base):
    __tablename__ = "superbots_xhs_grants"
    stream_id: Mapped[str] = mapped_column(String(64), primary_key=True)
    token_hash: Mapped[str] = mapped_column(String(64), unique=True)
    uid: Mapped[str] = mapped_column(String(64))
    device_id: Mapped[str] = mapped_column(String(64))
    active_device: Mapped[str | None] = mapped_column(String(64), unique=True)
    owner_ref: Mapped[str] = mapped_column(String(64))
    account_digest: Mapped[str] = mapped_column(String(64))
    login_ref: Mapped[str] = mapped_column(String(64))
    revision: Mapped[int] = mapped_column(BigInteger)
    start_seq: Mapped[int] = mapped_column(BigInteger)
    ack_seq: Mapped[int] = mapped_column(BigInteger)
    latest_seq: Mapped[int] = mapped_column(BigInteger)

    def context(self):
        return {"streamId": self.stream_id, "deviceRef": _ref("device", self.owner_ref),
                "instanceRef": _ref("instance", self.owner_ref, "xiaohongshu"),
                "accountId": _ref("subject", self.uid, self.account_digest),
                "startSeq": self.start_seq, "ackSeq": self.ack_seq, "latestSeq": self.latest_seq,
                "epoch": self.revision, "authRev": self.revision, "execute": False}


class Offer(Base):
    __tablename__ = "superbots_xhs_offers"
    __table_args__ = (UniqueConstraint("stream_id", "origin_digest"),)
    stream_id: Mapped[str] = mapped_column(String(64), primary_key=True)
    seq: Mapped[int] = mapped_column(BigInteger, primary_key=True)
    target_ref: Mapped[str] = mapped_column(String(64))
    origin_digest: Mapped[str] = mapped_column(String(64))
    event_id: Mapped[str] = mapped_column(String(64), unique=True)
    proof_ref: Mapped[str] = mapped_column(String(64))
    inbound: Mapped[bool] = mapped_column(Boolean)


class Control(Base):
    __tablename__ = "superbots_xhs_controls"
    stream_id: Mapped[str] = mapped_column(String(64), primary_key=True)
    target_ref: Mapped[str] = mapped_column(String(64), primary_key=True)
    revision: Mapped[int] = mapped_column(BigInteger, default=0)
    state: Mapped[str] = mapped_column(String(16), default="unassigned")
    after_seq: Mapped[int] = mapped_column(BigInteger)


class OwnerDevice(Strict):
    deviceId: Id


class Authorize(OwnerDevice):
    confirmPrivateOnly: bool


class Bound(Strict):
    streamId: Digest


class Pull(Bound):
    afterSeq: Sequence


class Ack(Bound):
    ackSeq: Sequence


class Target(Bound):
    targetRef: Digest


class Change(Target):
    expectedRev: Sequence
    action: Literal["assign", "takeover", "release", "unassign"]


class Receipt(Bound):
    eventId: Digest
    operationId: Id
    targetRef: Digest


class Direct(Strict):
    seq: Sequence
    originDigest: Digest
    targetRef: Digest
    text: str = Field(min_length=1, max_length=4096, pattern=r"\S")
    direct: bool
    live: bool
    own: bool


class Evidence(Observation):
    latestSeq: Sequence
    listening: bool
    accountDigest: Digest | None = None
    event: Direct | None = None
    operationId: Id | None = None
    targetRef: Digest | None = None
    originDigest: Digest | None = None
    receiptDigest: Digest | None = None


@asynccontextmanager
async def _tx(request):
    async with request.app.state.db.session_factory() as s, s.begin():
        if s.get_bind().dialect.name == "sqlite":
            await s.execute(text("BEGIN IMMEDIATE"))
        yield s


def bearer(request: Request, authorization: str = Header("")) -> str:
    scheme, _, raw = authorization.partition(" ")
    if scheme.lower() != "bearer" or not raw.startswith("tl_xhs_") or len(request.headers.getlist("Authorization")) != 1:
        raise HTTPException(401, "INVALID_GRANT")
    return hash_secret(raw)


async def _phone(s, hub, uid, did):
    user, device, phone = await owned_phone(s, hub, uid, did, METHOD, CAP)
    return phone, _ref("owner", uid, user.tenant_id, did, device.token_hash)


def _confirmed(proof, account):
    if (not proof.listening or not account or not constant_time_equals(
            proof.observedDigest, hash_secret(f"xhs:{proof.challenge}:{account}"))):
        raise HTTPException(409, "XHS_UNCONFIRMED")


@router.post("/authorize")
async def authorize(request: Request, body: Authorize, user: User = Depends(get_current_user)):
    if not body.confirmPrivateOnly:
        raise HTTPException(403, "CONSENT_REQUIRED")
    hub = request.app.state.ws_hub
    async with _tx(request) as s:
        phone, owner = await _phone(s, hub, user.id, body.deviceId)
    async with phone.login_command_lock:
        params = {"app": "xiaohongshu", "scope": "private", "action": "authorize"}
        proof = await observe(hub, phone, METHOD, params, Evidence)
        _confirmed(proof, proof.accountDigest)
        async with _tx(request) as s:
            peer, current = await _phone(s, hub, user.id, body.deviceId)
            if phone is not peer or current != owner:
                raise HTTPException(409, "OWNER_CHANGED")
            if await s.scalar(select(Grant.stream_id).where(Grant.active_device == body.deviceId)):
                raise HTTPException(409, "REVOKE_BEFORE_REBIND")
            prior = await s.scalar(select(Grant.revision).where(Grant.device_id == body.deviceId)
                                   .order_by(Grant.revision.desc()).limit(1))
            raw = "tl_xhs_" + secrets.token_urlsafe(32)
            grant = Grant(stream_id=secrets.token_hex(32), token_hash=hash_secret(raw),
                          uid=user.id, revision=(prior or 0) + 1, device_id=body.deviceId, owner_ref=owner, active_device=body.deviceId,
                          account_digest=proof.accountDigest, login_ref=proof.loginRef, start_seq=proof.latestSeq,
                          ack_seq=proof.latestSeq, latest_seq=proof.latestSeq)
            s.add(grant)
            return {**grant.context(), "token": raw, "proofRef": _ref("login", grant.stream_id, grant.login_ref)}


@router.post("/status")
async def status(request: Request, body: OwnerDevice, user: User = Depends(get_current_user)):
    # If the one-shot authorization response was lost, recover the revocation handle, never the token.
    async with _tx(request) as s:
        grant = await s.scalar(select(Grant).where(Grant.uid == user.id, Grant.active_device == body.deviceId))
        return {"streamId": grant.stream_id if grant else None}


@router.post("/revoke")
async def revoke(request: Request, body: Bound, user: User = Depends(get_current_user)):
    async with _tx(request) as s:
        grant = await s.get(Grant, body.streamId, with_for_update=True)
        if not grant or grant.uid != user.id:
            raise HTTPException(404, "GRANT_NOT_FOUND")
        grant.active_device = None
        return {"revoked": True}


async def _grant(s, token, body):
    grant = await s.get(Grant, body.streamId, with_for_update=True)
    if not grant or not grant.active_device or not constant_time_equals(grant.token_hash, token):
        raise HTTPException(401, "INVALID_GRANT")
    return grant


async def _snapshot(s, hub, token, body):
    grant = await _grant(s, token, body)
    phone, owner = await _phone(s, hub, grant.uid, grant.device_id)
    if owner != grant.owner_ref:
        raise HTTPException(409, "OWNER_CHANGED")
    params = {"app": "xiaohongshu", "scope": "private", "streamId": body.streamId, "loginRef": grant.login_ref}
    if isinstance(body, Pull):
        if body.afterSeq != grant.ack_seq:
            raise HTTPException(409, "STALE_CURSOR")
        params.update(action="pull", afterSeq=body.afterSeq)
    elif isinstance(body, Receipt):
        original = await s.scalar(select(Offer).where(
            Offer.stream_id == body.streamId, Offer.event_id == body.eventId,
            Offer.target_ref == body.targetRef, Offer.inbound.is_(True)))
        if not original:
            raise HTTPException(409, "ORIGINAL_REQUIRED")
        params.update(action="receipt", targetRef=body.targetRef, originDigest=original.origin_digest,
                      operationId=body.operationId)
    else:
        control = await s.get(Control, (body.streamId, body.targetRef))
        if not control or (isinstance(body, Change) and control.revision != body.expectedRev):
            raise HTTPException(409, "STALE_CONTROL")
        params.update(action="control", targetRef=body.targetRef)
    return grant, phone, params


async def _apply(s, g, body, proof, params):
    if proof.latestSeq < g.latest_seq:
        raise HTTPException(409, "XHS_GAP")
    if isinstance(body, Target) and not isinstance(body, Change):
        # The phone command only observes the original private peer. A status
        # read never changes the control, high watermark, offer or ACK.
        current = await s.get(Control, (g.stream_id, body.targetRef), with_for_update=True)
        if not current or proof.targetRef != body.targetRef:
            raise HTTPException(409, "INVALID_CONTROL")
        return {**g.context(), "targetRef": body.targetRef, "controlRev": current.revision,
                "state": current.state, "afterSeq": current.after_seq}
    g.latest_seq = proof.latestSeq
    if isinstance(body, Receipt):
        if (proof.operationId != body.operationId or proof.targetRef != body.targetRef or not proof.receiptDigest
                or proof.originDigest != params["originDigest"]):
            raise HTTPException(409, "ORIGINAL_REQUIRED")
        return {**g.context(), **body.model_dump(), "receiptRef": _ref(body.model_dump(), proof.receiptDigest)}
    if isinstance(body, Change):
        control = await s.get(Control, (body.streamId, body.targetRef), with_for_update=True)
        allowed = {("unassigned", "assign"): "assigned", ("assigned", "takeover"): "human",
                   ("human", "release"): "assigned", ("assigned", "unassign"): "unassigned",
                   ("human", "unassign"): "unassigned"}
        state = allowed.get((control.state, body.action))
        if not state or proof.targetRef != body.targetRef:
            raise HTTPException(409, "INVALID_CONTROL")
        control.state = state
        control.revision += 1
        control.after_seq = proof.latestSeq
        return {**g.context(), "targetRef": body.targetRef, "controlRev": control.revision, "state": state,
                "afterSeq": control.after_seq}
    e = proof.event
    if (e is None) != (g.ack_seq == proof.latestSeq) or (e and (not e.direct or e.seq != g.ack_seq + 1)):
        raise HTTPException(409, "XHS_GAP")
    if not e:
        return {**g.context(), "events": []}
    digest = _ref("item", g.stream_id, e.model_dump())
    offer = await s.get(Offer, (g.stream_id, e.seq))
    if offer and offer.proof_ref != digest:
        raise HTTPException(409, "XHS_CONFLICT")
    if not offer:
        if await s.scalar(select(Offer.seq).where(Offer.stream_id == g.stream_id,
                                                  Offer.origin_digest == e.originDigest)):
            raise HTTPException(409, "XHS_CONFLICT")
        offer = Offer(stream_id=g.stream_id, seq=e.seq, target_ref=e.targetRef, origin_digest=e.originDigest,
                      event_id=_ref(g.stream_id, e.originDigest), proof_ref=digest, inbound=not e.own and e.live)
        s.add(offer)
    control = await s.get(Control, (g.stream_id, e.targetRef))
    if not control:
        control = Control(stream_id=g.stream_id, target_ref=e.targetRef, after_seq=e.seq)
        s.add(control)
        await s.flush()
    if e.own and e.live and control.state == "assigned" and e.seq > control.after_seq:
        control.revision += 1
        control.state = "human"
        control.after_seq = proof.latestSeq
    eligible = offer.inbound and control.state == "assigned" and e.seq > control.after_seq
    return {**g.context(), "events": [{
        "seq": e.seq, "eventId": offer.event_id, "proofRef": digest, "originDigest": e.originDigest,
        "target": {"kind": "private", "ref": e.targetRef}, "text": e.text, "state": control.state,
        "controlRev": control.revision, "draftEligible": eligible,
        "kind": ("own" if e.own else "inbound") if e.live else "backfill",
    }]}


async def _read(request, token, body):
    hub = request.app.state.ws_hub
    async with _tx(request) as s:
        _, phone, _ = await _snapshot(s, hub, token, body)
    async with phone.login_command_lock:
        async with _tx(request) as s:
            grant, current, params = await _snapshot(s, hub, token, body)
            if current is not phone:
                raise HTTPException(409, "DEVICE_CHANGED")
            account, login = grant.account_digest, grant.login_ref
        proof = await observe(hub, phone, METHOD, params, Evidence)
        _confirmed(proof, account)
        if proof.loginRef != login:
            raise HTTPException(409, "LOGIN_CHANGED")
        async with _tx(request) as s:
            grant, current, expected = await _snapshot(s, hub, token, body)
            if phone is not current or expected != params:
                raise HTTPException(409, "DEVICE_CHANGED")
            return await _apply(s, grant, body, proof, params)


@router.post("/pull")
async def pull(request: Request, body: Pull, token=Depends(bearer)):
    return await _read(request, token, body)


@router.post("/receipt")
async def receipt(request: Request, body: Receipt, token=Depends(bearer)):
    return await _read(request, token, body)


@router.post("/control-status")
async def control_status(request: Request, body: Target, token=Depends(bearer)):
    return await _read(request, token, body)


@router.post("/control")
async def change(request: Request, body: Change, token=Depends(bearer)):
    return await _read(request, token, body)


@router.post("/ack")
async def acknowledge(request: Request, body: Ack, token=Depends(bearer)):
    async with _tx(request) as s:
        grant = await _grant(s, token, body)
        user = await s.get(User, grant.uid, with_for_update=True)
        device = await s.get(Device, grant.device_id, with_for_update=True)
        if (not user or user.status != "active" or not device or device.owner_user_id != user.id
                or grant.owner_ref != _ref("owner", user.id, user.tenant_id, device.id, device.token_hash)):
            raise HTTPException(403, "OWNER_CHANGED")
        if body.ackSeq != grant.ack_seq:
            if body.ackSeq != grant.ack_seq + 1 or not await s.get(Offer, (grant.stream_id, body.ackSeq)):
                raise HTTPException(409, "XHS_GAP")
            grant.ack_seq = body.ackSeq
        return {"streamId": grant.stream_id, "ackSeq": grant.ack_seq}
