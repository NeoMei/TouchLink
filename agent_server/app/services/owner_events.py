"""SuperBots B11. Manual reports require a live authenticated primary chat.
System echoes are created only from a correlated dispatch receipt.
"""
from datetime import datetime, timezone
import time
from typing import Annotated, Literal

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field, ValidationError
from sqlalchemy import select

from app.config import settings
from app.core.security import hash_secret
from app.db.models import (
    DispatchReceipt, WeChatCsChannelGrant, WeChatCsCustomer, WeChatCsInboundEvent, utcnow,
)
from app.services.superbots_events import _capture, _ref, lock_source, lock_stream
from app.services.wechat_cs_superbots import _as_utc
from app.services.wechat_cs_channel import (
    append_channel_event, cancel_pending_outbound_for_customer, is_simulated_device,
)

CAP = "wechat_owner_observation_v1"
EVENT = "WECHAT_OWNER_OBSERVATION"
Ref = Annotated[str, Field(pattern=r"^[A-Za-z0-9_-]{1,128}$")]


class Manual(BaseModel):
    model_config = ConfigDict(strict=True, extra="forbid", hide_input_in_errors=True)
    subscriptionId: Ref
    bindingVersion: int = Field(ge=1, le=2147483647)
    contact: Ref
    stable: Ref
    loginDigest: str = Field(pattern="^[a-f0-9]{64}$")
    nativeRef: str = Field(pattern="^[a-f0-9]{32}$")
    occurredMs: int = Field(gt=0, le=253402300799000)
    text: str = Field(min_length=1, max_length=4096, repr=False)
    basis: Literal["touch_send_new_right_bubble", "edit_send_new_right_bubble"]


def enabled():
    from app.api.v1.superbots_events import options
    return settings.superbots_owner_events and options.superbots_ordered_events


async def _record(session, source, stream, customer, native, occurred, body="", receipt=None):
    sub = source.sub
    evidence = {
        "owner_stream": stream.id, "verified_wechat_id": source.grant.wechat_id,
        "stable_contact_id": customer.stable_contact_id, "binding_version": sub.binding_version,
        "native_ref": native, "auto_reply_allowed": False, "reply_allowed": False,
        "takeover_version": customer.takeover_version, "source_proof": "verified_manual_outbound",
    }
    if receipt:
        evidence.update(source_proof="dispatch_receipt", operation_id=receipt.operation_id,
                        part=receipt.part, request_id=receipt.proof["requestId"])
    return await append_channel_event(
        session, sub=sub, event_type="owner_observation", direction="outbound", customer_id=customer.id,
        dedupe_key=_ref("owner", sub.id, native), source_msg_id=native, occurred_at=occurred,
        content_text=body, meta_json=evidence, update_customer_recency=False,
    )


async def echo(session, scope, hub, row, outbound):
    if not enabled():
        return
    # A late journal lookup can settle an old part. Never import it into a new stream.
    try:
        source = await lock_source(session, hub, scope.grant.token_hash)
        stream = await lock_stream(session, source, source.stream_id())
    except HTTPException:
        return
    customer = await session.get(WeChatCsCustomer, outbound.customer_id, with_for_update=True)
    if (not customer or not customer.stable_contact_verified or customer.is_group
            or customer.subscription_id != source.sub.id or customer.stable_contact_binding_version != source.grant.binding_version
            or row.proof["epoch"] != source.epoch or row.proof["instanceRef"] != source.identity()["instanceRef"]
            or row.proof["targetRef"] != _ref("contact", source.identity()["accountId"], customer.stable_contact_id)):
        return
    await _record(session, source, stream, customer, row.native_ref, utcnow(), receipt=row)


async def manual(db, hub, peer, device_id, payload):
    denied = {"ok": False, "error_code": "OWNER_EVIDENCE_UNAVAILABLE"}
    if (not enabled() or peer is not hub.get_session(device_id) or CAP not in peer.capabilities
            or not peer.reception.get("a11y") or peer.reception.get("unlocked") is not True
            or not peer.reception.get("screen_on") or peer.paused or peer.login_cancel_params
            or time.monotonic() - peer.reception_mono > settings.heartbeat_timeout_sec
            or (settings.is_prod and is_simulated_device(None, hub, device_id))):
        return denied
    try:
        m = Manual.model_validate(payload)
        if not m.text.strip() or "\0" in m.text or len(m.text.encode("utf-8")) > 16384:
            return denied
        occurred = datetime.fromtimestamp(m.occurredMs / 1000, tz=timezone.utc)
        async with db.session_factory.begin() as session:
            token = await session.scalar(select(WeChatCsChannelGrant.token_hash).where(
                WeChatCsChannelGrant.active_subscription_id == m.subscriptionId,
                WeChatCsChannelGrant.bound_device_id == device_id, WeChatCsChannelGrant.provider == "superbots",
                WeChatCsChannelGrant.revoked_at.is_(None),
            ))
            if not token:
                return denied
            source = await lock_source(session, hub, token)
            stream = await lock_stream(session, source, source.stream_id())
            sub = source.sub
            cv = hub.get_wechat_contact_verification(device_id, m.contact)
            if (peer is not hub.get_session(device_id) or not cv or sub.id != m.subscriptionId
                    or sub.bound_device_id != device_id or sub.binding_version != m.bindingVersion
                    or m.loginDigest != hash_secret(sub.wechat_id) or m.stable == sub.wechat_id
                    or cv.get("subscription_id") != sub.id or cv.get("binding_version") != sub.binding_version
                    or cv.get("live_role") != "customer" or cv.get("stable_contact_id") != m.stable
                    or cv.get("verified_wechat_id") != sub.wechat_id or cv.get("wechat_clone_slot") != "primary"
                    or not hub.get_wechat_login_verification(device_id, sub.id, binding_version=sub.binding_version,
                                                            wechat_id=sub.wechat_id, clone_slot="primary")
                    or not -5 <= (utcnow() - occurred).total_seconds() <= 30 or occurred < _as_utc(stream.opened_at)):
                return denied
            rows = (await session.scalars(select(WeChatCsCustomer).where(
                WeChatCsCustomer.subscription_id == sub.id, WeChatCsCustomer.user_id == source.grant.user_id,
                WeChatCsCustomer.stable_contact_id == m.stable,
            ).limit(2).with_for_update())).all()
            if len(rows) != 1:
                return denied
            customer = rows[0]
            if (not customer.stable_contact_verified or customer.is_group
                    or customer.stable_contact_binding_version != m.bindingVersion
                    or not customer.last_inbound_seq or customer.last_inbound_seq <= stream.start_seq):
                return denied
            existing = await session.scalar(select(WeChatCsInboundEvent).where(
                WeChatCsInboundEvent.subscription_id == sub.id,
                WeChatCsInboundEvent.dedupe_key == _ref("owner", sub.id, m.nativeRef),
            ))
            if existing:
                if (existing.customer_id == customer.id and existing.meta_json.get("owner_stream") == stream.id
                        and existing.content_text == m.text and _as_utc(existing.occurred_at) == occurred
                        and existing.meta_json.get("source_proof") == "verified_manual_outbound"):
                    return {"ok": True, "seq": existing.seq}
                return denied
            # A follow-up can arrive during the two Android confirmation frames.
            # Only a verified original preceding this click establishes the target.
            candidates = await session.scalars(select(WeChatCsInboundEvent).where(
                WeChatCsInboundEvent.subscription_id == sub.id, WeChatCsInboundEvent.customer_id == customer.id,
                WeChatCsInboundEvent.event_type == "inbound_message", WeChatCsInboundEvent.direction == "inbound",
                WeChatCsInboundEvent.seq > stream.start_seq, WeChatCsInboundEvent.occurred_at <= occurred,
                WeChatCsInboundEvent.binding_version == m.bindingVersion, WeChatCsInboundEvent.device_id == device_id,
            ).order_by(WeChatCsInboundEvent.seq.desc()).limit(32))
            if not any(_capture(ev, source, stream) == "inbound" and ev.meta_json.get("stable_contact_id") == m.stable
                       for ev in candidates):
                return denied
            if await session.scalar(select(DispatchReceipt.id).where(DispatchReceipt.native_ref == m.nativeRef)):
                return denied
            if peer is not hub.get_session(device_id):
                return denied
            # Invalidate queued legacy work and B04's last-moment eligibility check.
            # Committed sends are lookup-only, never marked recalled.
            customer.takeover_version += 1
            await cancel_pending_outbound_for_customer(session, subscription_id=sub.id, customer_id=customer.id)
            event, _ = await _record(session, source, stream, customer, m.nativeRef, occurred, m.text)
            return {"ok": True, "seq": event.seq, "takeoverVersion": customer.takeover_version}
    except (ValidationError, HTTPException, ValueError, OverflowError):
        return denied
