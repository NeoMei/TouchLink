"""Ordered read-only adapter over the existing WeChat event log.

The subscription row is the writer lock used by append_channel_event. Hold
it until the page, resolution or ACK has been validated. No network calls,
device commands, v1 cursor changes or copies of message text here.
"""
from __future__ import annotations

import hashlib
import hmac
import json
from dataclasses import dataclass
from datetime import datetime

from fastapi import HTTPException
from sqlalchemy import BigInteger, Boolean, CheckConstraint, DateTime, ForeignKey, String, UniqueConstraint, select
from sqlalchemy.ext.asyncio import AsyncSession
from sqlalchemy.orm import Mapped, mapped_column

from app.config import settings
from app.core.security import constant_time_equals
from app.db.models import (
    Base, Device, ServiceSubscription, Tenant, User, WeChatCsChannelGrant, WeChatCsCustomer,
    WeChatCsInboundEvent, resolve_device_type, utcnow,
)
from app.services.wechat_cs_channel import CHANNEL_INBOUND_SEQ, LIVE_PROOF_TO_SOURCE_MODE
from app.services.wechat_cs_device_assignment import SHARED_POOL_NAMES
from app.services.wechat_cs_superbots import _as_utc, _grant_matches_subscription


class EventStream(Base):
    __tablename__ = "superbots_event_streams"
    __table_args__ = (
        UniqueConstraint("grant_id", "epoch"),
        CheckConstraint("start_seq >= 0 AND start_seq <= ack_seq AND ack_seq <= offered_seq"),
    )

    id: Mapped[str] = mapped_column(String(64), primary_key=True)
    grant_id: Mapped[str] = mapped_column(String(36))
    epoch: Mapped[int] = mapped_column(BigInteger)
    start_seq: Mapped[int] = mapped_column(BigInteger)
    offered_seq: Mapped[int] = mapped_column(BigInteger)
    ack_seq: Mapped[int] = mapped_column(BigInteger)
    opened_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)


def _ref(*parts: object) -> str:
    # B06 login contract. Do not derive a new account ID from a display name.
    data = json.dumps(["tl-login-v1", *parts], separators=(",", ":")).encode()
    return hmac.new(settings.effective_jwt_secret.encode(), data, hashlib.sha256).hexdigest()


@dataclass(frozen=True)
class Source:
    sub: ServiceSubscription
    grant: WeChatCsChannelGrant
    tenant: str
    epoch: int
    session_id: str

    def identity(self) -> dict:
        grant = self.grant
        device = grant.bound_device_id
        return {
            "deviceRef": _ref("device", self.tenant, grant.user_id, device),
            "instanceRef": _ref("instance", device, "wechat", "primary"),
            "accountId": _ref("subject", self.tenant or grant.user_id, "wechat", grant.wechat_id),
            "epoch": self.epoch, "authRev": grant.binding_version,
        }

    def stream_id(self) -> str:
        return _ref("events", self.grant.id, self.sub.id, self.session_id, self.identity())


async def lock_source(session: AsyncSession, hub, token_hash: str) -> Source:
    sid = await session.scalar(select(WeChatCsChannelGrant.subscription_id).where(
        WeChatCsChannelGrant.token_hash == token_hash,
    ))
    if not sid:
        raise HTTPException(401, "INVALID_GRANT")
    sub = await session.get(ServiceSubscription, sid, with_for_update=True)
    grant = await session.scalar(select(WeChatCsChannelGrant).where(
        WeChatCsChannelGrant.token_hash == token_hash, WeChatCsChannelGrant.subscription_id == sid,
        WeChatCsChannelGrant.active_subscription_id == sid, WeChatCsChannelGrant.provider == "superbots",
        WeChatCsChannelGrant.revoked_at.is_(None),
    ).with_for_update())
    if not grant:
        raise HTTPException(401, "INVALID_GRANT")
    if not sub or not _grant_matches_subscription(grant, sub)[0] or (grant.wechat_clone_slot or "primary") != "primary":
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
        team = await session.get(Tenant, tenant, with_for_update=True)
        if not team or team.status != "active":
            raise HTTPException(403, "DEVICE_FORBIDDEN")

    # Read B06's confirmed inventory, never create it or advance its revision.
    # A deployment without verification support cannot start a stream.
    inventories = Base.metadata.tables.get("superbots_login_inventory")
    if inventories is None or not getattr(settings, "superbots_login_verification", True):
        raise HTTPException(409, "VERIFICATION_REQUIRED")
    inventory = (await session.execute(select(inventories).where(
        inventories.c.grant_id == grant.id,
    ).with_for_update())).one_or_none()
    phone = hub.get_session(device.id)
    if (not inventory or not phone or phone.closed or not phone.authenticated or not phone.registered
            or not constant_time_equals(phone.auth_token_hash, device.token_hash)
            or (utcnow() - phone.last_seen).total_seconds() > settings.heartbeat_timeout_sec):
        raise HTTPException(409, "VERIFICATION_REQUIRED")
    expected = _ref("inventory", tenant, user.id, grant.binding_version, grant.wechat_id,
                    grant.wechat_clone_slot, device.id, device.token_hash, phone.ws_session_id, [])
    if not constant_time_equals(inventory.fingerprint, expected):
        raise HTTPException(409, "STALE_INVENTORY")
    return Source(sub, grant, tenant, inventory.revision, phone.ws_session_id)


async def open_stream(session: AsyncSession, source: Source, verification_id: str, proof: str) -> dict:
    checks = Base.metadata.tables.get("superbots_login_verifications")
    if checks is None or verification_id.startswith("own_"):
        raise HTTPException(409, "VERIFICATION_REQUIRED")
    check = (await session.execute(select(checks).where(
        checks.c.id == verification_id, checks.c.grant_id == source.grant.id,
        checks.c.active_device_id == source.grant.bound_device_id, checks.c.state == "confirmed",
        checks.c.session_id == source.session_id, checks.c.inventory_rev == source.epoch,
    ).with_for_update())).one_or_none()
    if (not check or _as_utc(check.expires_at) <= utcnow()
            or not constant_time_equals(proof, _ref("proof", check.id, check.request_hash,
                                                     check.session_id, check.inventory_rev))):
        raise HTTPException(409, "VERIFICATION_REQUIRED")
    stream = await session.scalar(select(EventStream).where(
        EventStream.grant_id == source.grant.id, EventStream.epoch == source.epoch,
    ).with_for_update())
    if stream is None:
        start = source.sub.event_seq
        stream = EventStream(id=source.stream_id(), grant_id=source.grant.id, epoch=source.epoch,
                             start_seq=start, offered_seq=start, ack_seq=start)
        session.add(stream)
        await session.flush()
    elif stream.id != source.stream_id():
        raise HTTPException(409, "STALE_STREAM")
    return {**source.identity(), "streamId": stream.id, "startSeq": stream.start_seq, "ackSeq": stream.ack_seq}


async def lock_stream(session: AsyncSession, source: Source, stream_id: str) -> EventStream:
    if not constant_time_equals(stream_id, source.stream_id()):
        raise HTTPException(409, "STALE_STREAM")
    stream = await session.get(EventStream, stream_id, with_for_update=True)
    if not stream or stream.grant_id != source.grant.id or stream.epoch != source.epoch:
        raise HTTPException(409, "STALE_STREAM")
    return stream


def _belongs(ev: WeChatCsInboundEvent, source: Source) -> bool:
    sub = source.sub
    m = ev.meta_json
    return (isinstance(m, dict) and (not m.get("verified_wechat_id") or m["verified_wechat_id"] == source.grant.wechat_id)
            and ev.subscription_id == sub.id and ev.user_id == sub.user_id and ev.tenant_id == (sub.tenant_id or "")
            and ev.device_id == sub.bound_device_id and ev.channel_type == "device_wechat"
            and ev.wechat_clone_slot == "primary" and ev.binding_version == sub.binding_version)


class EventOffer(Base):
    """Immutable receipt of the version offered to this authorized consumer."""

    __tablename__ = "superbots_event_offers"

    stream_id: Mapped[str] = mapped_column(ForeignKey("superbots_event_streams.id"), primary_key=True)
    seq: Mapped[int] = mapped_column(BigInteger, primary_key=True)
    digest: Mapped[str] = mapped_column(String(64))
    read_only: Mapped[bool] = mapped_column(Boolean)


def _capture(ev: WeChatCsInboundEvent, source: Source, stream: EventStream) -> str:
    """Only verified primary private-chat evidence can carry customer text."""
    m = ev.meta_json or {}
    if (ev.event_type == "owner_observation" and ev.direction == "outbound" and not ev.is_group
            and ev.customer_id and not ev.needs_read_confirm and ev.source_msg_id
            and m.get("native_ref") == ev.source_msg_id and m.get("owner_stream") == stream.id
            and m.get("verified_wechat_id") == source.grant.wechat_id and m.get("stable_contact_id")
            and m.get("binding_version") == source.grant.binding_version):
        if m.get("source_proof") == "verified_manual_outbound" and ev.content_text.strip():
            return "own"
        if m.get("source_proof") == "dispatch_receipt" and m.get("operation_id"):
            return "echo"
    if not (ev.event_type == "inbound_message" and ev.direction == "inbound" and not ev.is_group
            and ev.customer_id and (ev.source_msg_id or ev.id) and ev.content_text.strip() and not ev.needs_read_confirm
            and m.get("real_device") is True and m.get("identity_confidence") == "verified_device"
            and m.get("stable_contact_id_verified") is True and isinstance(m.get("stable_contact_id"), str)
            and m["stable_contact_id"].strip() and m["stable_contact_id"] != source.grant.wechat_id
            and m.get("verified_wechat_id") == source.grant.wechat_id
            and m.get("binding_version") == source.grant.binding_version
            and m.get("android_user_id") == 0 and m.get("clone_slot") == "primary"
            and m.get("wechat_clone_slot") == "primary"):
        return "capabilities"
    proof = m.get("source_proof")
    mode = m.get("source_mode")
    if (m.get("capture_kind") == "user_single_chat_backfill" and m.get("history_backfill") is True
            and m.get("is_history") is True and m.get("auto_reply_allowed") is False
            and (proof, mode) in (("a11y_chat_visible", "real_device_a11y"),
                                  ("media_projection_local_ocr", "real_device_ocr"))):
        return "backfill"
    if (m.get("capture_kind") == "verified_live_chat" and m.get("live_chat") is True
            and m.get("role") == "customer" and m.get("contact_verification_id")
            and isinstance(proof, str) and proof in LIVE_PROOF_TO_SOURCE_MODE
            and LIVE_PROOF_TO_SOURCE_MODE[proof] == mode):
        # A local row ID can join old history, never authorize live reception.
        if (ev.source_msg_id and m.get("history_backfill") is False and m.get("is_history") is False
                and _as_utc(ev.occurred_at) >= _as_utc(stream.opened_at)):
            return "inbound"
        return "backfill"
    return "capabilities"


# Only original capture and authorization evidence belongs to the offer.
# Operator forwarding status/retries can change after the event is delivered.
_EVIDENCE_FIELDS = (
    "capture_kind", "real_device", "verified_wechat_id", "android_user_id", "clone_slot",
    "wechat_clone_slot", "binding_version", "source_mode", "source_proof", "capture_consent_mode",
    "observed_header_title", "stable_contact_id", "stable_contact_id_verified", "identity_confidence",
    "contact_verification_id", "customer_ref", "role", "live_chat", "history_backfill", "is_history",
    CHANNEL_INBOUND_SEQ,
    "section_time", "takeover_version", "human_takeover", "collect_only", "auto_reply_allowed", "reply_allowed",
)


def _envelope(ev: WeChatCsInboundEvent, source: Source, stream: EventStream, *, placeholder=False) -> dict:
    identity = source.identity()
    identity.pop("deviceRef")
    kind = "capabilities" if placeholder else _capture(ev, source, stream)
    m = ev.meta_json or {}
    # Bind both references to the exact row, position, recipient and evidence.
    # The page exposes no device numbers, customer names, summaries or body.
    fields = _EVIDENCE_FIELDS
    if kind in ("own", "echo"):
        fields += ("owner_stream", "native_ref", "operation_id", "part", "request_id")
    version = _ref("evidence", stream.id, ev.id, ev.seq, ev.event_type, ev.direction, ev.customer_id,
                   ev.source_msg_id, ev.msg_type, ev.content_text, _as_utc(ev.occurred_at).isoformat(),
                   kind, ev.is_group, ev.reconcile_warning, ev.needs_read_confirm,
                   {key: m[key] for key in fields if key in m})
    item = {
        **identity, "streamId": stream.id, "seq": ev.seq, "kind": kind,
        "eventId": _ref("event", source.sub.id, ev.id),
        "payloadRef": _ref("payload", version), "proofRef": _ref("proof", version),
    }
    if kind != "capabilities":
        ref = _ref("contact", identity["accountId"], m["stable_contact_id"])
        item.update(target={"kind": "private", "ref": ref}, speakerRef=ref)
        if kind in ("own", "echo"):
            item.pop("speakerRef")
        if kind == "echo":
            item["operationId"] = m["operation_id"]
    return item


async def _page(session, source, stream, after: int, end: int, *, offer: bool = False, repair: bool = False):
    if end <= after:
        return []
    rows = (await session.scalars(select(WeChatCsInboundEvent).where(
        WeChatCsInboundEvent.subscription_id == source.sub.id,
        WeChatCsInboundEvent.seq.between(after + 1, end),
    ).order_by(WeChatCsInboundEvent.seq).with_for_update())).all()
    offered = dict((await session.execute(select(EventOffer.seq, EventOffer.digest).where(
        EventOffer.stream_id == stream.id, EventOffer.seq.between(after + 1, end),
    ))).all())
    result = []
    for ev in rows:
        if ev.seq != after + len(result) + 1 or not _belongs(ev, source):
            break
        item = _envelope(ev, source, stream)
        digest = _ref("offer", item)
        if ev.seq <= stream.offered_seq:
            # Before originDigest, ID-less rows were offered as placeholders.
            # Preserve that exact envelope without promoting it or skipping the hash check.
            if not ev.source_msg_id and item["kind"] == "backfill" and offered.get(ev.seq) != digest:
                item = _envelope(ev, source, stream, placeholder=True)
                digest = _ref("offer", item)
            if offered.get(ev.seq) != digest:
                break
        elif offer:
            session.add(EventOffer(stream_id=stream.id, seq=ev.seq, digest=digest,
                                   read_only=repair or source.sub.needs_unread_reconcile))
        else:
            break
        result.append((ev, item))
    return result


async def pull(session, source, stream, after: int | None, limit: int) -> dict:
    cursor = stream.ack_seq if after is None else after
    if not stream.start_seq <= cursor <= stream.offered_seq:
        raise HTTPException(409, "NON_CONTIGUOUS_CURSOR")
    # Bound both pending deliveries and the cost of revalidating an ACK.
    latest = source.sub.event_seq
    if latest < stream.offered_seq:
        raise HTTPException(409, "SOURCE_CHANGED")
    if cursor == stream.ack_seq + 256 and latest > cursor:
        raise HTTPException(409, "ACK_REQUIRED")
    end = min(latest, cursor + limit, stream.ack_seq + 256)
    rows = await _page(session, source, stream, cursor, end, offer=True, repair=after is not None)
    through = cursor + len(rows)
    stream.offered_seq = max(stream.offered_seq, through)
    return {
        "protocol": {"name": "workbench", "revision": 2, "platform": "wechat", "workbench_actions": []},
        **source.identity(), "streamId": stream.id, "ackSeq": stream.ack_seq,
        "afterSeq": cursor, "nextSeq": through, "latestSeq": latest,
        "gap": through < end, "hasMore": through < latest,
        "backfill": after is not None, "events": [item for _, item in rows],
    }


async def acknowledge(session, source, stream, seq: int) -> dict:
    if not stream.start_seq <= seq <= stream.offered_seq:
        raise HTTPException(409, "ACK_NOT_OFFERED")
    if seq > stream.ack_seq:
        rows = await _page(session, source, stream, stream.ack_seq, seq)
        if len(rows) != seq - stream.ack_seq or seq > source.sub.event_seq:
            raise HTTPException(409, "ACK_GAP")
        stream.ack_seq = seq
    return {"streamId": stream.id, "ackSeq": stream.ack_seq}


def _matches_inbound_write(ev: WeChatCsInboundEvent, customer: WeChatCsCustomer) -> bool:
    # A row in the ordered log alone does not prove update_customer_recency.
    # The marker is covered by the immutable offer and was stored atomically
    # with the original customer write. Never substitute a later watermark.
    if not 0 < ev.seq <= customer.last_inbound_seq:
        return False
    if CHANNEL_INBOUND_SEQ in ev.meta_json:
        recorded = ev.meta_json[CHANNEL_INBOUND_SEQ]
        if type(recorded) is not int or recorded != ev.seq:
            return False
        if ev.seq < customer.last_inbound_seq:
            return True
    # Pre-upgrade rows can only be matched while still the current message.
    return (ev.seq == customer.last_inbound_seq and customer.last_inbound_at is not None
            and _as_utc(customer.last_inbound_at) == _as_utc(ev.occurred_at)
            and customer.last_incoming_text == ev.content_text.strip())


async def resolve(session, source, stream, seq: int, event_id: str, payload_ref: str, proof_ref: str) -> dict:
    missing = HTTPException(404, "SOURCE_UNAVAILABLE")
    if not stream.start_seq < seq <= stream.offered_seq or seq > source.sub.event_seq:
        raise missing
    rows = await _page(session, source, stream, seq - 1, seq)
    if not rows:
        raise missing
    ev, item = rows[0]
    if (event_id, payload_ref, proof_ref) != (item["eventId"], item["payloadRef"], item["proofRef"]):
        raise missing
    data = {"event": item, "readOnly": True, "payload": None, "proof": {"type": "unconfirmed"}}
    if item["kind"] == "capabilities":
        return data
    m = ev.meta_json
    customer = await session.get(WeChatCsCustomer, ev.customer_id, with_for_update=True)
    if (not customer or customer.subscription_id != source.sub.id or customer.user_id != source.grant.user_id
            or customer.is_group or not customer.stable_contact_verified
            or customer.stable_contact_binding_version != source.grant.binding_version
            or customer.stable_contact_id != m["stable_contact_id"]):
        raise missing
    offer = await session.get(EventOffer, (stream.id, seq))
    live = (not offer.read_only and seq > stream.ack_seq and item["kind"] == "inbound"
            and not customer.human_takeover
            and customer.takeover_version == m.get("takeover_version")
            and m.get("human_takeover") is False and m.get("collect_only") is False
            and m.get("auto_reply_allowed") is True and m.get("reply_allowed") is True
            and not source.sub.needs_unread_reconcile and not ev.reconcile_warning)
    # Join only to this stream's verified private-contact roster in SuperBots.
    # The stable identifier itself must not cross the managed boundary.
    contact_digest = hashlib.sha256(
        f"{stream.id}:stable:{customer.stable_contact_id}".encode("utf-8")
    ).hexdigest()
    origin_digest = hashlib.sha256(
        f"{stream.id}:origin:{ev.source_msg_id or ev.id}".encode("utf-8")
    ).hexdigest()
    data.update(
        readOnly=not live,
        payload={"text": ev.content_text, "messageType": ev.msg_type},
        proof={"type": m["source_proof"], "occurredAt": _as_utc(ev.occurred_at).isoformat(),
               "deviceRef": source.identity()["deviceRef"], "target": item["target"],
               "contactDigest": contact_digest, "originDigest": origin_digest},
    )
    if item["kind"] == "inbound" and _matches_inbound_write(ev, customer):
        data["proof"]["channelInboundSeq"] = ev.seq
    if item["kind"] in ("own", "echo"):
        if not settings.superbots_owner_events:
            raise missing
        data["proof"].update(direction="outbound", nativeRef=m["native_ref"],
                             takeoverVersion=m["takeover_version"],
                             fresh=not offer.read_only and seq > stream.ack_seq
                             and -5 <= (utcnow() - _as_utc(ev.occurred_at)).total_seconds() <= 90)
        if item["kind"] == "echo":
            data["payload"] = None
            data["proof"].update(requestId=m["request_id"], part=m["part"])
    return data
