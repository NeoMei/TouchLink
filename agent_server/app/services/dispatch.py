"""A single claimed SB delivery part maps to exactly one existing v14 request key."""
from __future__ import annotations

import json
import re
import secrets
import time
from dataclasses import dataclass
from typing import Annotated, Literal

from fastapi import HTTPException
from pydantic import AwareDatetime, BaseModel, ConfigDict, Field, model_validator
from sqlalchemy import func, select, text
from sqlalchemy.exc import IntegrityError

from app.config import settings
from app.core.security import constant_time_equals, hash_secret
from app.db.models import (
    Device, DispatchReceipt, ServiceSubscription, Tenant, User, WeChatCsChannelGrant,
    WeChatCsCustomer, WeChatCsOutboundMessage, resolve_device_type, utcnow,
)
from app.gateway.ws_hub import RpcCallError
from app.services.wechat_attachments import Attachment, AttachmentInput, transfer
from app.services.superbots_events import _ref, lock_source, lock_stream
from app.services.wechat_cs_channel import dispatch_held, is_simulated_device
from app.services.wechat_cs_device_assignment import SHARED_POOL_NAMES
from app.services.wechat_cs_superbots import _grant_matches_subscription
from app.services.wechat_ui_locator import device_exec_lock

LOOKUP = "wechat.dispatchLookup"
CAP = "wechat_dispatch_v1"
REF = Annotated[str, Field(pattern=r"^[A-Za-z0-9_-]{1,128}$")]
VERSION = Annotated[int, Field(ge=1, le=9007199254740991)]
HEX = Annotated[str, Field(pattern=r"^[a-f0-9]{64}$")]
OPERATION = Annotated[str, Field(pattern=r"^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$")]


def digest(obj) -> str:
    return hash_secret(json.dumps(obj, ensure_ascii=False, sort_keys=True, separators=(",", ":")))


class Delivery(BaseModel):
    model_config = ConfigDict(strict=True, extra="forbid")
    operationId: OPERATION
    executionEpoch: VERSION
    instanceRef: REF
    epoch: VERSION
    authRev: VERSION
    action: Literal["wechat.direct"]
    targetRef: REF
    snapshotRef: REF
    expiresAt: AwareDatetime
    snapshotDigest: HEX


class ManagerReply(BaseModel):
    model_config = ConfigDict(strict=True, extra="forbid", hide_input_in_errors=True)
    handoffId: REF
    managerId: REF
    proofRef: Annotated[str, Field(pattern=r"^[a-f0-9]{48}$")]


class ClaimedPart(BaseModel):
    model_config = ConfigDict(strict=True, extra="forbid", hide_input_in_errors=True)
    delivery: Delivery
    tenantId: REF
    accountId: REF
    subscriptionId: REF
    deviceId: REF
    challengeRef: REF
    requestId: REF
    sendId: REF
    part: int = Field(ge=0, le=10)
    partCount: int = Field(ge=1, le=11)
    customerRef: str = Field(pattern=r"^stable:[a-zA-Z0-9_-]{4,64}$", repr=False)
    bindingVersion: VERSION
    takeoverVersion: int = Field(ge=0, le=2147483647)
    lastInboundSeq: int = Field(ge=0, le=9007199254740991)
    text: str | None = Field(default=None, min_length=1, max_length=239, repr=False)
    assetId: REF | None = None
    attachment: AttachmentInput | None = Field(default=None, repr=False)
    manager: ManagerReply | None = Field(default=None, repr=False)

    @model_validator(mode="after")
    def validate_snapshot(self):
        if self.manager and (self.partCount != 1 or not self.text or not self.lastInboundSeq):
            raise ValueError("invalid manager reply")
        if self.part >= self.partCount:
            raise ValueError("invalid batch")
        if self.attachment is None:
            if self.assetId or not self.text or self.text != self.text.strip() or len(self.text.encode("utf-16-le")) > 478:
                raise ValueError("invalid text")
            if hash_secret(self.text) != self.delivery.snapshotDigest:
                raise ValueError("digest mismatch")
        elif not self.assetId or self.text is not None:
            raise ValueError("invalid attachment")
        return self

    def decode_media(self) -> Attachment | None:
        if not self.attachment:
            return None
        media = self.attachment.decode()
        if digest(dict(assetId=self.assetId, sha256=media.sha256, label=media.label,
                       original=media.original)) != self.delivery.snapshotDigest:
            raise ValueError("digest mismatch")
        return media

    def batch(self) -> str:
        # Keep previously issued part and batch digests byte-for-byte stable.
        return digest(self.model_dump(mode="json", exclude={
            **({"manager": True} if self.manager is None else {}),
            "delivery": {"snapshotDigest", "snapshotRef"}, "text": True, "attachment": True, "assetId": True,
            "part": True, "requestId": True, "sendId": True, "challengeRef": True,
        }))

    def context(self) -> str:
        return digest([self.batch(), self.delivery.snapshotRef, self.delivery.snapshotDigest,
                       self.part, self.requestId, self.sendId, self.challengeRef])


def _identifier(operation: str, part: int) -> str:
    return hash_secret(f"{operation}/{part}")


@dataclass
class Scope:
    sub: ServiceSubscription
    grant: WeChatCsChannelGrant
    dev: Device

    def peer(self, hub):
        peer = hub.get_session(self.dev.id)
        if (peer and peer.registered and peer.authenticated and not peer.closed
                and constant_time_equals(peer.auth_token_hash, self.dev.token_hash)
                and LOOKUP in peer.supported_methods):
            return peer
        return None


async def authorize(session, token_hash: str) -> Scope:
    if session.get_bind().dialect.name == "sqlite":
        await session.execute(text("BEGIN IMMEDIATE"))
    sub_id = await session.scalar(select(WeChatCsChannelGrant.subscription_id).where(
        WeChatCsChannelGrant.token_hash == token_hash,
    ))
    if not sub_id:
        raise HTTPException(401, "INVALID_GRANT")
    sub = await session.get(ServiceSubscription, sub_id, with_for_update=True)
    grant = await session.scalar(select(WeChatCsChannelGrant).where(
        WeChatCsChannelGrant.token_hash == token_hash,
    ).with_for_update())
    if (not grant or grant.provider != "superbots" or grant.revoked_at or grant.active_subscription_id != sub_id
            or not sub or not _grant_matches_subscription(grant, sub)[0]):
        raise HTTPException(403, "INVALID_GRANT")
    user = await session.get(User, grant.user_id, with_for_update=True)
    dev = await session.get(Device, grant.bound_device_id, with_for_update=True)
    if (not user or user.status != "active" or not dev or dev.owner_user_id != user.id
            or resolve_device_type(dev) != "phone" or dev.pool_name.strip().lower() in SHARED_POOL_NAMES | {"clean_hw"}
            or (dev.tenant_id and dev.tenant_id != user.tenant_id)
            or (sub.tenant_id and sub.tenant_id != user.tenant_id) or grant.wechat_clone_slot != "primary"):
        raise HTTPException(403, "DEVICE_FORBIDDEN")
    if user.tenant_id:
        tenant = await session.get(Tenant, user.tenant_id, with_for_update=True)
        if not tenant or tenant.status != "active":
            raise HTTPException(403, "DEVICE_FORBIDDEN")
    return Scope(sub, grant, dev)


async def eligible(session, hub, scope: Scope, cmd: ClaimedPart):
    sub, dev, delivery = scope.sub, scope.dev, cmd.delivery
    peer = scope.peer(hub)
    if (not settings.superbots_dispatch_enabled or not peer or not peer.dispatch_registration_valid
            or not peer.reception.get("login_capable")
            or CAP not in peer.capabilities
            or dev.status != "idle" or peer.login_cancel_params or peer.paused or not peer.reception.get("a11y")
            or not peer.reception.get("screen_on") or peer.reception.get("unlocked") is not True
            or time.monotonic() - peer.reception_mono > settings.heartbeat_timeout_sec
            or (settings.is_prod and is_simulated_device(dev, hub, dev.id))
            or ("wechat.dispatchAttachment" if cmd.attachment else "wechat.dispatchText") not in peer.supported_methods):
        raise HTTPException(409, "DEVICE_UNAVAILABLE")
    # B03 opened the stream against a B06 confirmation. Never bootstrap one from a send.
    source = await lock_source(session, hub, scope.grant.token_hash)
    from app.services.cutover import check_dispatch
    stream = await lock_stream(session, source, source.stream_id())
    await check_dispatch(session, hub, scope, stream, delivery.executionEpoch)
    identity = source.identity()
    subject = identity["accountId"]
    app_account = "app_" + digest([cmd.tenantId, "wechat", subject])
    if (cmd.accountId != app_account or cmd.deviceId != identity["deviceRef"]
            or delivery.instanceRef != identity["instanceRef"] or delivery.epoch != source.epoch
            or delivery.targetRef != _ref("contact", subject, cmd.customerRef[7:])):
        raise HTTPException(409, "STALE_INVENTORY")
    if (cmd.subscriptionId != sub.id
            or cmd.bindingVersion != sub.binding_version or delivery.authRev != scope.grant.binding_version
            or sub.needs_unread_reconcile or delivery.expiresAt <= utcnow()):
        raise HTTPException(409, "STALE_BINDING")
    execution = await session.scalar(select(func.max(DispatchReceipt.execution_epoch)).where(
        DispatchReceipt.grant_id == scope.grant.id,
    ))
    if delivery.executionEpoch < (execution or 0):
        raise HTTPException(409, "STALE_EPOCH")
    stable = cmd.customerRef[7:]
    customers = (await session.scalars(select(WeChatCsCustomer).where(
        WeChatCsCustomer.subscription_id == sub.id, WeChatCsCustomer.stable_contact_id == stable,
    ).limit(2).with_for_update())).all()
    if len(customers) != 1:
        raise HTTPException(409, "TARGET_UNVERIFIED")
    cust = customers[0]
    if (cust.user_id != sub.user_id or cust.is_group or not cust.stable_contact_verified
            or cust.human_takeover != (cmd.manager is not None)
            or cust.stable_contact_binding_version != sub.binding_version
            or cust.takeover_version != cmd.takeoverVersion or cust.last_inbound_seq != cmd.lastInboundSeq):
        raise HTTPException(409, "TARGET_STALE")
    if cmd.manager is not None:
        from app.services.handoff_bridge import check_manager_reply
        await check_manager_reply(session, scope, cmd, cust)
    login = hub.get_wechat_login_verification(
        dev.id, sub.id, binding_version=cmd.bindingVersion, wechat_id=sub.wechat_id, clone_slot="primary",
    )
    contacts = [
        cid for cid, rec in peer.wechat_contact_verifications.items()
        if rec.get("subscription_id") == sub.id and rec.get("binding_version") == cmd.bindingVersion
        and rec.get("stable_contact_id") == stable and rec.get("live_role") == "customer"
        and rec.get("verified_wechat_id") == sub.wechat_id and rec.get("wechat_clone_slot") == "primary"
    ]
    if not login or len(contacts) != 1 or not hub.get_wechat_contact_verification(dev.id, contacts[0]):
        raise HTTPException(409, "CONTACT_PROOF_REQUIRED")
    return peer, cust, contacts[0]


def _authorized(row: DispatchReceipt | None, scope: Scope):
    if (not row or row.grant_id != scope.grant.id or row.subscription_id != scope.sub.id
            or row.device_hash != hash_secret(scope.dev.id + ":" + scope.dev.token_hash)):
        raise HTTPException(404, "UNKNOWN_DELIVERY")


def _view(row: DispatchReceipt) -> dict:
    data = {"operationId": row.operation_id, "part": row.part, "proof": row.proof, "blocked": row.conflict}
    if row.conflicting_proof:
        data["conflictingProof"] = row.conflicting_proof
    return data


async def reserve(db, hub, token_hash: str, cmd: ClaimedPart):
    """The v14 unique key and the SB part are committed together BEFORE device I/O."""
    d = cmd.delivery
    key = _identifier(d.operationId, cmd.part)
    async with db.session_factory.begin() as session:
        scope = await authorize(session, token_hash)
        sub = scope.sub
        existing = await session.get(DispatchReceipt, key)
        if existing:
            _authorized(existing, scope)
            if existing.context_hash != cmd.context():
                raise HTTPException(409, "DELIVERY_CONFLICT")
            return existing, None
        peer, cust, contact = await eligible(session, hub, scope, cmd)
        previous = (await session.scalars(select(DispatchReceipt).where(
            DispatchReceipt.operation_id == d.operationId,
        ).order_by(DispatchReceipt.part).with_for_update())).all()
        if len(previous) != cmd.part or any(
            r.grant_id != scope.grant.id or r.batch_hash != cmd.batch() or r.conflict
            or r.proof["kind"] != "observed" for r in previous
        ):
            raise HTTPException(409, "BATCH_BLOCKED")
        # Do not pass a submitted legacy send or an unresolved predecessor.
        held = await session.scalar(select(WeChatCsOutboundMessage.id).where(
            WeChatCsOutboundMessage.subscription_id == sub.id, WeChatCsOutboundMessage.customer_id == cust.id,
            WeChatCsOutboundMessage.status.in_(("queued", "accepted", "unknown")),
        ).limit(1))
        if held or await dispatch_held(session, sub.id, cust.id, other_than=d.operationId):
            raise HTTPException(409, "UNVERIFIED_SEND_PENDING")
        if previous:
            previous[-1].hold_until = None
        outbound = WeChatCsOutboundMessage(
            subscription_id=sub.id, user_id=sub.user_id, client_request_id=cmd.requestId,
            customer_id=cust.id, customer_name="", device_id=scope.dev.id,
            expected_binding_version=sub.binding_version, expected_takeover_version=cmd.takeoverVersion,
            expected_last_inbound_seq=cmd.lastInboundSeq,
            actor="human_operator" if cmd.manager else "external_agent", status="unknown",
            delivery_confidence="unknown", verification_json={"dispatch": key},
        )
        session.add(outbound)
        await session.flush()
        row = DispatchReceipt(
            id=key, operation_id=d.operationId, part=cmd.part, subscription_id=sub.id, grant_id=scope.grant.id,
            outbound_id=outbound.id, send_id=cmd.sendId, challenge_hash=hash_secret(cmd.challengeRef),
            context_hash=cmd.context(), batch_hash=cmd.batch(), execution_epoch=d.executionEpoch,
            hold_until=d.expiresAt if cmd.part + 1 < cmd.partCount else None,
            device_hash=hash_secret(scope.dev.id + ":" + scope.dev.token_hash),
            proof=dict(instanceRef=d.instanceRef, epoch=d.epoch, authRev=d.authRev, executionEpoch=d.executionEpoch,
                       targetRef=d.targetRef, snapshotDigest=d.snapshotDigest, part=cmd.part, requestId=cmd.requestId,
                       sendId=cmd.sendId, proofRef=secrets.token_hex(24), kind="unknown", basis="transport",
                       observedAt=utcnow().isoformat()),
        )
        session.add(row)
        await session.flush()
        return row, (scope, peer, contact)


def _lookup_params(row: DispatchReceipt):
    return {"key": row.id, "context": row.context_hash}


async def apply(db, hub, token_hash, key, peer, result):
    """Only authenticated, matching device observations can settle an original part."""
    async with db.session_factory.begin() as session:
        scope = await authorize(session, token_hash)
        row = await session.get(DispatchReceipt, key, with_for_update=True)
        _authorized(row, scope)
        if (not peer or peer is not scope.peer(hub) or not isinstance(result, dict)
                or any(result.get(k) != v for k, v in _lookup_params(row).items())):
            return _view(row)
        kind = result.get("kind")
        native = result.get("nativeRef")
        if kind == "observed":
            if not isinstance(native, str) or not re.fullmatch("[a-f0-9]{32}", native):
                return _view(row)
        elif kind != "not_executed" or native is not None:
            return _view(row)
        if row.conflict or (row.proof["kind"] == kind and row.native_ref == native):
            return _view(row)
        if native:
            try:
                async with session.begin_nested():
                    # The DB constraint also covers concurrent receipts on other subscriptions.
                    if row.proof["kind"] == "unknown":
                        row.native_ref = native
                        await session.flush()
            except IntegrityError:
                row = await session.get(DispatchReceipt, key, populate_existing=True)
                row.conflict = True
                return _view(row)
        proof = {**row.proof, "kind": kind, "basis": "sender_ui" if native else "non_execution",
                 "proofRef": secrets.token_hex(24), "observedAt": utcnow().isoformat()}
        proof.pop("nativeRef", None)
        if native:
            proof["nativeRef"] = native
        outbound = await session.get(WeChatCsOutboundMessage, row.outbound_id, with_for_update=True)
        if row.proof["kind"] != "unknown":
            row.conflict = True
            row.conflicting_proof = proof
        else:
            row.proof = proof
            if not native:
                row.hold_until = None
            outbound.status = "ui_displayed" if native else "failed"
            outbound.delivery_confidence = "ui_verified" if native else "failed"
            outbound.completed_at = outbound.updated_at = utcnow()
            if native and settings.superbots_owner_events:
                from app.services.owner_events import echo
                await echo(session, scope, hub, row, outbound)
        return _view(row)


async def lookup(db, hub, token_hash: str, operation: str, part: int):
    async with db.session_factory.begin() as session:
        scope = await authorize(session, token_hash)
        row = await session.get(DispatchReceipt, _identifier(operation, part))
        _authorized(row, scope)
        peer = scope.peer(hub)
        if not peer or row.conflict or row.proof["kind"] != "unknown":
            return _view(row)
    try:
        reply = await hub.call_rpc(scope.dev.id, LOOKUP, _lookup_params(row), timeout=5, session=peer)
    except RpcCallError:
        reply = None
    return await apply(db, hub, token_hash, row.id, peer, reply)


async def execute(db, hub, token_hash: str, cmd: ClaimedPart, media: Attachment | None):
    try:
        row, winner = await reserve(db, hub, token_hash, cmd)
    except IntegrityError:
        raise HTTPException(409, "REQUEST_ALREADY_CLAIMED") from None
    if not winner:
        return _view(row)
    scope, peer, contact = winner
    dev = scope.dev.id
    stable = cmd.customerRef[7:]
    envelope = {**_lookup_params(row), "contact": contact, "snapshotDigest": cmd.delivery.snapshotDigest,
                "expiresMs": int(cmd.delivery.expiresAt.timestamp() * 1000),
                "loginDigest": hash_secret(scope.sub.wechat_id)}
    if media:
        envelope.update(assetId=cmd.assetId, sha256=media.sha256, original=media.original, name=media.name)

    async def guard():
        async with db.session_factory.begin() as session:
            current = await authorize(session, token_hash)
            current_peer, _, current_contact = await eligible(session, hub, current, cmd)
            active = await session.get(DispatchReceipt, row.id)
            _authorized(active, current)
            conflict = await session.scalar(select(DispatchReceipt.id).where(
                DispatchReceipt.operation_id == row.operation_id, DispatchReceipt.conflict.is_(True),
            ))
            if (conflict or active.proof["kind"] != "unknown" or peer is not current_peer
                    or current_contact != contact):
                raise HTTPException(409, "DEVICE_CHANGED")
        return True, "", "", ""

    result = None
    try:
        async with device_exec_lock.serial_hold(dev, "dispatch:" + row.id):
            await guard()
            if media:
                verification = {"attachment": media.evidence(cmd.customerRef)}
                await transfer(hub, dev, media, stable, scope.sub.id, cmd.bindingVersion, guard, lambda: None,
                               verification, dispatch=envelope, expected_session=peer)
                result = verification.get("receipt")
            else:
                answer = await hub.call_rpc(dev, "wechat.dispatchText", {
                    "dispatch": envelope, "target_text": cmd.text, "expected_stable_contact_id": stable,
                    "expected_binding_version": cmd.bindingVersion, "expected_subscription_id": scope.sub.id,
                    "expected_takeover_version": cmd.takeoverVersion, "require_verified_stable_contact": True,
                    "deadline_ms": 45000,
                }, timeout=48, session=peer)
                result = answer.get("receipt") if isinstance(answer, dict) else None
    except (RuntimeError, HTTPException):
        # After reservation a timeout, crash, stale guard or lost result never opens a resend path.
        pass
    return await apply(db, hub, token_hash, row.id, peer, result)
