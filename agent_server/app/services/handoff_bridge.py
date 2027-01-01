"""Private B12 adapter. The TL subscription is the serialization point with v14 and B04."""
from __future__ import annotations

import secrets
import time
from typing import Annotated, Literal

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field
from sqlalchemy import ForeignKey, String, select
from sqlalchemy.orm import Mapped, mapped_column

from app.config import settings
from app.core.security import hash_secret
from app.db.models import Base, WeChatCsCustomer, WeChatCsOperatorMessage, WeChatCsOutboundMessage
from app.services.cutover import auto_allowed, check_dispatch
from app.services.dispatch import REF, VERSION, ClaimedPart, Scope, authorize, digest
from app.services.superbots_events import lock_source, lock_stream
from app.services.wechat_cs_channel import apply_customer_takeover_or_release, dispatch_held, is_simulated_device
from app.services.wechat_operator_relay import get_operator_relay_config, send_operator_receipt

Cursor = Annotated[int, Field(ge=0, le=9007199254740991)]


class Guard(BaseModel):
    model_config = ConfigDict(strict=True, extra="forbid", hide_input_in_errors=True)
    epoch: VERSION
    authRev: VERSION
    bindingVersion: VERSION
    ownerRev: VERSION
    takeoverVersion: VERSION
    lastInboundSeq: Cursor
    backfillRev: Cursor


class Target(BaseModel):
    model_config = ConfigDict(strict=True, extra="forbid", hide_input_in_errors=True)
    tenantId: REF
    accountId: REF
    legacyAccountId: REF
    conversationId: REF
    subscriptionId: REF
    deviceId: REF
    customerRef: str = Field(pattern=r"^stable:[a-zA-Z0-9_-]{4,64}$", repr=False)
    handoffId: REF
    managerId: REF
    guard: Guard
    # Private adapter supplies the current TL watermark and verified operator binding.
    # The workbench's logical lastInboundSeq is not a TL sequence number.
    # A registered cutover requires the original epoch, including after rollback.
    executionEpoch: VERSION | None = None
    channelSeq: VERSION
    operatorRef: REF
    relayBindingVersion: VERSION


class Step(Target):
    stepId: REF
    direction: Literal["take", "return"]
    channel: Literal["operator", "workspace"]
    lookupOnly: Literal[False]
    # An escalation may advance SB's guard more than once before TL sees a take.
    channelTakeoverVersion: Cursor | None = None


class Notice(Target):
    noticeId: REF
    channel: Literal["operator"]


class HandoffReceipt(Base):
    __tablename__ = "superbots_handoff_receipts"
    kind: Mapped[str] = mapped_column(String(16), primary_key=True)
    key: Mapped[str] = mapped_column(String(128), primary_key=True)
    grant_id: Mapped[str] = mapped_column(String(64))
    device_hash: Mapped[str] = mapped_column(String(64))
    fingerprint: Mapped[str] = mapped_column(String(64))
    controller: Mapped[str] = mapped_column(String(16))
    proof: Mapped[str] = mapped_column(String(48), unique=True)


def _device(scope: Scope):
    return hash_secret(scope.dev.id + ":" + scope.dev.token_hash)


class ManagerControl(Base):
    """Only a verified take under the enabled release can authorize a manager reply."""
    __tablename__ = "superbots_manager_controls"
    proof_ref: Mapped[str] = mapped_column(ForeignKey("superbots_handoff_receipts.proof"), primary_key=True)
    fingerprint: Mapped[str] = mapped_column(String(64))


def _manager_identity(scope, customer, tenant, account, handoff, manager, epoch, execution):
    cfg = get_operator_relay_config(scope.sub)
    return digest([scope.grant.id, _device(scope), tenant, account, handoff, manager, epoch, execution,
                   scope.sub.id, scope.sub.binding_version, customer.id, customer.stable_contact_id,
                   customer.takeover_version, customer.assigned_owner, cfg["operator_id"],
                   cfg["operator_wechat_id"], cfg["relay_binding_version"]])


async def check_manager_reply(session, scope: Scope, cmd: ClaimedPart, customer):
    # Both reserve and the post-queue guard already hold the subscription and
    # customer locks and have checked the current B35 epoch, ACK and inbound.
    m = cmd.manager
    cfg = get_operator_relay_config(scope.sub)
    if (not m or not settings.superbots_handoff_enabled or not settings.superbots_manager_replies
            or not auto_allowed(scope.sub.id) or not customer.human_takeover
            or not cfg["enabled"] or cfg["binding_state"] != "bound"
            or not cfg["stable_contact_id_verified"] or cfg["identity_confidence"] != "verified_device"):
        raise HTTPException(409, "MANAGER_UNAVAILABLE")
    saved = await session.scalar(select(ManagerControl.fingerprint).join(
        HandoffReceipt, HandoffReceipt.proof == ManagerControl.proof_ref,
    ).where(
        ManagerControl.proof_ref == m.proofRef, HandoffReceipt.kind == "steps",
        HandoffReceipt.controller == "human", HandoffReceipt.grant_id == scope.grant.id,
        HandoffReceipt.device_hash == _device(scope),
    ).with_for_update())
    if not saved or saved != _manager_identity(scope, customer, cmd.tenantId, cmd.accountId,
                                              m.handoffId, m.managerId, cmd.delivery.epoch,
                                              cmd.delivery.executionEpoch):
        raise HTTPException(409, "MANAGER_CHANGED")


def _notice_source(row):
    return "sb_notice_" + row.proof


async def _view(session, scope, row):
    if not row or row.grant_id != scope.grant.id or row.device_hash != _device(scope):
        raise HTTPException(404, "UNKNOWN_HANDOFF")
    result = dict(contextDigest=row.fingerprint)
    if row.kind == "steps":
        return dict(result, stepId=row.key, controller=row.controller, proofRef=row.proof)
    # An accepted transport, an internal recording or a missing reply proves no delivery.
    statuses = (await session.scalars(select(WeChatCsOperatorMessage.delivery_status).where(
        WeChatCsOperatorMessage.subscription_id == scope.sub.id,
        WeChatCsOperatorMessage.user_id == scope.sub.user_id, WeChatCsOperatorMessage.direction == "outbound",
        WeChatCsOperatorMessage.source_msg_id == _notice_source(row),
    ).limit(2))).all()
    state = "verified" if statuses == ["ui_displayed"] else "failed" if statuses == ["failed"] else "unknown"
    return dict(result, noticeId=row.key, state=state, proofRef=digest([row.proof, state]))


async def lookup(db, token, kind, key):
    async with db.session_factory.begin() as session:
        scope = await authorize(session, token)
        return await _view(session, scope, await session.get(HandoffReceipt, (kind, key)))


async def _target(session, scope, hub, cmd):
    source = await lock_source(session, hub, scope.grant.token_hash)
    stream = await lock_stream(session, source, source.stream_id())
    await check_dispatch(session, hub, scope, stream, cmd.executionEpoch)
    sub, dev, g = scope.sub, scope.dev, cmd.guard
    peer = hub.get_session(dev.id)
    if (not peer or peer.paused or peer.login_cancel_params or not peer.reception.get("login_capable")
            or not peer.reception.get("a11y") or not peer.reception.get("screen_on")
            or peer.reception.get("unlocked") is not True or dev.status != "idle"
            or time.monotonic() - peer.reception_mono > settings.heartbeat_timeout_sec
            or (settings.is_prod and is_simulated_device(dev, hub, dev.id))
            or not hub.get_wechat_login_verification(dev.id, sub.id, binding_version=sub.binding_version,
                                                      wechat_id=sub.wechat_id, clone_slot="primary")):
        raise HTTPException(409, "HANDOFF_NOT_READY")
    if (cmd.subscriptionId != sub.id or cmd.deviceId != dev.id or g.authRev != scope.grant.binding_version
            or g.epoch != source.epoch or g.bindingVersion != sub.binding_version
            or cmd.accountId != "app_" + digest([cmd.tenantId, "wechat", source.identity()["accountId"]])
            or sub.needs_unread_reconcile or stream.ack_seq != sub.event_seq):
        raise HTTPException(409, "HANDOFF_STALE")
    relay = get_operator_relay_config(sub)
    stable = cmd.customerRef[7:]
    if (not relay["enabled"] or relay["binding_state"] != "bound" or not relay["stable_contact_id_verified"]
            or relay["identity_confidence"] != "verified_device" or not relay["operator_wechat_id"]
            or relay["operator_wechat_id"] in (stable, sub.wechat_id) or relay["operator_id"] != cmd.operatorRef
            or relay["relay_binding_version"] != cmd.relayBindingVersion):
        raise HTTPException(409, "MANAGER_CHANGED")
    rows = (await session.scalars(select(WeChatCsCustomer).where(
        WeChatCsCustomer.subscription_id == sub.id, WeChatCsCustomer.stable_contact_id == stable,
    ).limit(2).with_for_update())).all()
    if (len(rows) != 1 or rows[0].is_group or not rows[0].stable_contact_verified or stable == sub.wechat_id
            or rows[0].user_id != sub.user_id or rows[0].stable_contact_binding_version != g.bindingVersion
            or rows[0].last_inbound_seq != cmd.channelSeq or cmd.channelSeq > stream.ack_seq):
        raise HTTPException(409, "TARGET_STALE")
    return rows[0]


async def _control(session, scope, cmd: Step, customer):
    take = cmd.direction == "take"
    sub = scope.sub
    # The workbench increments on request, then on successful return. TL increments at
    # take and at return. A manager cannot release a different handoff or a v14 takeover.
    # Session epochs rotate on reconnect. _target checks the live inventory on
    # each command, while the persisted owner pins the durable device credential.
    owner = digest([scope.grant.id, _device(scope), cmd.accountId, cmd.legacyAccountId, cmd.conversationId,
                    cmd.handoffId, cmd.managerId, cmd.channel, cmd.operatorRef, cmd.relayBindingVersion])
    expected = cmd.guard.takeoverVersion - int(take)
    if take and cmd.channel == "workspace" and cmd.channelTakeoverVersion is not None:
        # Never derive this prior version from a fresh read on the worker. It must
        # be pinned at the original transfer before escalation.
        if customer.takeover_version != cmd.channelTakeoverVersion or cmd.channelTakeoverVersion > expected:
            raise HTTPException(409, "CONTROLLER_CHANGED")
        customer.takeover_version = expected
    if (cmd.guard.takeoverVersion >= 2147483647 or customer.human_takeover == take
            or customer.takeover_version != expected
            or (not take and customer.assigned_owner != "human:" + owner)):
        raise HTTPException(409, "CONTROLLER_CHANGED")
    if not take:
        pending = await session.scalar(select(WeChatCsOutboundMessage.id).where(
            WeChatCsOutboundMessage.subscription_id == sub.id, WeChatCsOutboundMessage.customer_id == customer.id,
            WeChatCsOutboundMessage.status.in_(("queued", "accepted", "unknown")),
        ).limit(1))
        if pending or await dispatch_held(session, sub.id, customer.id):
            raise HTTPException(409, "UNVERIFIED_SEND_PENDING")
    updated, _, _ = await apply_customer_takeover_or_release(
        session, sub=sub, customer_id=customer.id, customer_ref=cmd.customerRef,
        enabled=take, operator=owner, actor="superbots", reason="经理接管" if take else "经理交还",
    )
    await session.refresh(updated)
    if (updated.id != customer.id or updated.human_takeover != take
            or updated.takeover_version != cmd.guard.takeoverVersion + int(not take)):
        raise HTTPException(409, "CONTROLLER_CHANGED")
    return "human" if take else "ai"


async def apply(db, hub, token, cmd: Step | Notice):
    kind, key = ("steps", cmd.stepId) if isinstance(cmd, Step) else ("notices", cmd.noticeId)
    fingerprint = digest(cmd.model_dump(exclude_unset=True))
    async with db.session_factory.begin() as session:
        scope = await authorize(session, token)
        prior = await session.get(HandoffReceipt, (kind, key))
        if prior:
            result = await _view(session, scope, prior)
            if prior.fingerprint != fingerprint:
                raise HTTPException(409, "HANDOFF_CONFLICT")
            return result
        customer = await _target(session, scope, hub, cmd)
        if isinstance(cmd, Step):
            controller = await _control(session, scope, cmd, customer)
        else:
            if customer.human_takeover or customer.takeover_version + 1 != cmd.guard.takeoverVersion:
                raise HTTPException(409, "CONTROLLER_CHANGED")
            controller = "unknown"
        row = HandoffReceipt(kind=kind, key=key, grant_id=scope.grant.id, device_hash=_device(scope),
                             fingerprint=fingerprint, controller=controller, proof=secrets.token_hex(24))
        session.add(row)
        await session.flush()
        if isinstance(cmd, Step):
            if (cmd.direction == "take" and settings.superbots_manager_replies
                    and auto_allowed(scope.sub.id)):
                session.add(ManagerControl(proof_ref=row.proof, fingerprint=_manager_identity(
                    scope, customer, cmd.tenantId, cmd.accountId, cmd.handoffId,
                    cmd.managerId, cmd.guard.epoch, cmd.executionEpoch)))
            return await _view(session, scope, row)
        source = _notice_source(row)
    # Commit the single attempt before invoking the existing verified operator-only
    # relay. Never accept browser text, customer names, or arbitrary destinations.
    async def still_authorized(session):
        if not settings.superbots_handoff_enabled or not settings.superbots_handoff_notices:
            return False
        try:
            current = await lock_source(session, hub, token)
            stream = await lock_stream(session, current, current.stream_id())
            await check_dispatch(session, hub, current, stream, cmd.executionEpoch)
            live = await session.get(WeChatCsCustomer, customer.id, with_for_update=True)
            return bool(live and not live.human_takeover and live.stable_contact_verified and not live.is_group
                        and live.subscription_id == current.sub.id and live.stable_contact_id == cmd.customerRef[7:]
                        and live.stable_contact_binding_version == cmd.guard.bindingVersion
                        and live.takeover_version + 1 == cmd.guard.takeoverVersion and live.last_inbound_seq == cmd.channelSeq
                        and current.grant.id == row.grant_id and current.epoch == cmd.guard.epoch
                        and not current.sub.needs_unread_reconcile)
        except HTTPException:
            return False

    await send_operator_receipt(
        db, hub, sub=scope.sub, operator_id=cmd.operatorRef, handle_code="",
        text="有新的接手请求，请到接待台核对。", deliver_to_device=True, receipt_source_msg_id=source,
        expected_binding_version=cmd.guard.bindingVersion, expected_relay_binding_version=cmd.relayBindingVersion,
        expected_device_id=cmd.deviceId, check_authority=still_authorized,
    )
    return await lookup(db, token, kind, key)
