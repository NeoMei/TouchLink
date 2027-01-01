"""B35. No customer data, UI actions, token exchange, cursor writes or delivery retries."""
import hashlib
import hmac
import re
import time
from typing import Annotated, Literal

from fastapi import APIRouter, Depends, Header, HTTPException, Request
from pydantic import BaseModel, ConfigDict, Field, ValidationError
from sqlalchemy import func, select, text

from app.api.v1.dispatch import grant
from app.api.v1.superbots_events import options
from app.config import settings
from app.db.models import (
    DispatchReceipt, WeChatCsCustomer, WeChatCsOutboundMessage, utcnow,
)
from app.services.cutover import Authority, Transition, auto_allowed
from app.services.dispatch import authorize
from app.services.superbots_events import _ref, lock_source, lock_stream
from app.services.wechat_cs_superbots import enforce_rate_limit

router = APIRouter(prefix="/api/v1/services/wechat-cs/superbots/cutover", tags=["wechat-cs-superbots"])
Digest = Annotated[str, Field(pattern=r"^[a-f0-9]{64}$")]
Seq = Annotated[int, Field(ge=0, le=9007199254740991)]


class Change(BaseModel):
    model_config = ConfigDict(strict=True, extra="forbid")
    stage: Literal["draining", "paused", "next_draft", "next_auto", "legacy_draft"]
    expectedEpoch: Seq
    expectedSeq: Seq | None = None
    comparisonRef: Digest | None = None
    evidenceRef: Digest | None = None


async def _read_change(request, token, stamp, signature):
    key = settings.superbots_cutover_secret.strip().encode()
    if (len(key) < 32 or not re.fullmatch("[0-9]{10}", stamp)
            or not re.fullmatch("[0-9a-f]{64}", signature) or abs(time.time() - int(stamp)) > 60):
        raise HTTPException(403, "INVALID_SIGNATURE")
    buf = bytearray()
    async for chunk in request.stream():
        if len(buf) + len(chunk) > 4096:
            raise HTTPException(413, "PAYLOAD_TOO_LARGE")
        buf.extend(chunk)
    signed = "\n".join(("POST /cutover", stamp, token, hashlib.sha256(buf).hexdigest()))
    if not hmac.compare_digest(signature, hmac.new(key, signed.encode(), hashlib.sha256).hexdigest()):
        raise HTTPException(403, "INVALID_SIGNATURE")
    try:
        return Change.model_validate_json(buf)
    except ValidationError:
        raise HTTPException(422, "INVALID_CHANGE") from None


async def _status(s, hub, scope, row):
    from app.api.v1.services import _reception_snapshot
    sub, auth = scope.sub, scope.grant
    history = DispatchReceipt
    out = WeChatCsOutboundMessage
    customer = WeChatCsCustomer
    counts = (await s.execute(select(
        func.count(out.id), func.count(out.id).filter(out.status == "unknown"),
    ).where(out.subscription_id == sub.id, out.status.in_(("queued", "accepted", "unknown"))))).one()
    conflicts, held, prior_epoch = (await s.execute(select(
        func.count(history.id).filter(history.conflict.is_(True)),
        func.count(history.id).filter(history.hold_until > utcnow()),
        func.max(history.execution_epoch),
    ).where(history.subscription_id == sub.id))).one()
    humans, control_rev = (await s.execute(select(
        func.count(customer.id).filter(customer.human_takeover.is_(True)),
        func.sum(customer.takeover_version),
    ).where(customer.subscription_id == sub.id))).one()
    stream_id, ack, offered = None, None, None
    try:
        source = await lock_source(s, hub, auth.token_hash)
        stream = await lock_stream(s, source, source.stream_id())
        stream_id, ack, offered = stream.id, stream.ack_seq, stream.offered_seq
    except HTTPException as exc:
        if exc.status_code != 409:
            raise
    reception = await _reception_snapshot(s, hub, sub)
    epoch = max(row.execution_epoch if row else 0, prior_epoch or 0)
    blockers = []
    if not stream_id or ack != offered or ack != sub.event_seq or sub.needs_unread_reconcile:
        blockers.append("WATERMARK_PENDING")
    if not reception["ready"] or not reception.get("login_capable") or not options.superbots_ordered_events:
        blockers.append("LISTENER_UNAVAILABLE")
    peer = scope.peer(hub)
    if not peer or scope.dev.status != "idle" or not peer.dispatch_registration_valid:
        blockers.append("DEVICE_UNAVAILABLE")
    if counts[0] or conflicts or held:
        blockers.append("UNRESOLVED_SEND")
    if humans:
        blockers.append("HUMAN_CONTROL")
    fenced = s.get_bind().dialect.name == "postgresql" and bool(await s.scalar(text("""
        SELECT EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid = 'wechat_cs_outbound_messages'::regclass
            AND tgname = 'superbots_reservation_fence' AND tgenabled IN ('O', 'A'))
    """)))
    if not fenced:
        blockers.append("FENCE_UNAVAILABLE")
    active = bool(row and row.stream_id == stream_id and row.grant_id == auth.id)
    data = {
        "stage": row.stage if row else "legacy", "executionEpoch": epoch, "authRev": auth.binding_version,
        "streamId": stream_id, "latestSeq": sub.event_seq, "ackSeq": ack, "offeredSeq": offered,
        "legacySeq": sub.consumer_cursor_seq, "gap": None if ack is None else sub.event_seq - ack,
        "unreadPending": sub.needs_unread_reconcile, "listenerCode": reception["code"],
        "pendingHints": reception["pending_hints"], "inFlight": counts[0], "unknown": counts[1],
        "conflicts": conflicts, "openBatches": held, "humanCount": humans, "blockers": blockers,
        "autoAllowed": auto_allowed(sub.id), "currentStream": active,
    }
    data["comparisonRef"] = _ref("cutover", sub.id, auth.id, sub.reconcile_generation, control_rev, data)
    return data


async def _run(request, token, change=None):
    hub = request.app.state.ws_hub
    async with request.app.state.db.session_factory.begin() as s:
        scope = await authorize(s, token)
        sid = scope.sub.id
        row = await s.get(Authority, sid, with_for_update=True)
        view = await _status(s, hub, scope, row)
        if not change:
            return view
        if s.get_bind().dialect.name != "postgresql":
            raise HTTPException(409, "FENCE_UNAVAILABLE")
        prior, stage = view["stage"], change.stage
        if view["executionEpoch"] != change.expectedEpoch or change.expectedEpoch >= 9007199254740991:
            raise HTTPException(409, "STALE_EXECUTION_EPOCH")
        # Stopping never waits for an online phone, an ACK, or an outstanding receipt.
        if stage not in ("paused", "draining"):
            if (change.expectedSeq != view["latestSeq"] or change.comparisonRef != view["comparisonRef"]
                    or not change.evidenceRef or view["blockers"]):
                raise HTTPException(409, "CUTOVER_NOT_READY")
            if stage == "next_auto":
                if prior != "next_draft" or not view["currentStream"] or not view["autoAllowed"]:
                    raise HTTPException(409, "AUTO_FORBIDDEN")
            elif prior != "draining" or (stage == "legacy_draft" and view["legacySeq"] != view["latestSeq"]):
                raise HTTPException(409, "DRAIN_REQUIRED")
        if row is None:
            row = Authority(subscription_id=sid)
            s.add(row)
        row.grant_id = scope.grant.id
        row.stream_id = view["streamId"] or ""
        row.execution_epoch = change.expectedEpoch + 1
        row.stage = stage
        s.add(Transition(subscription_id=sid, prior_stage=prior, stage=stage, execution_epoch=row.execution_epoch,
                         comparison_ref=view["comparisonRef"], evidence_ref=change.evidenceRef or ""))
        await s.flush()
        return await _status(s, hub, scope, row)


@router.get("")
async def read(request: Request, token=Depends(grant)):
    if not settings.superbots_cutover_enabled:
        raise HTTPException(404, "NOT_ENABLED")
    enforce_rate_limit(request, scope="cutover_status", subject=token, limit=120)
    return await _run(request, token)


@router.post("")
async def change(request: Request, token=Depends(grant), x_sb_timestamp: str = Header(""),
                 x_sb_signature: str = Header("")):
    if not settings.superbots_cutover_enabled:
        raise HTTPException(404, "NOT_ENABLED")
    enforce_rate_limit(request, scope="cutover_change", subject=token, limit=30)
    body = await _read_change(request, token, x_sb_timestamp, x_sb_signature)
    return await _run(request, token, body)
