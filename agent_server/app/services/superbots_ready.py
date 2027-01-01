"""One read-only, socket-bound confirmation of the current B03 cursor."""
from __future__ import annotations

import secrets
import time

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field, ValidationError

from app.config import settings
from app.core.security import constant_time_equals, hash_secret
from app.db.models import Device
from app.gateway.ws_hub import RpcCallError
from app.services.login_verification import transaction
from app.services.superbots_events import _ref, lock_source, lock_stream
from app.services.wechat_cs_channel import is_simulated_device

METHOD = "wechat.listenerReady"
CAPABILITY = "wechat_listener_ready_v1"


class Confirmation(BaseModel):
    model_config = ConfigDict(strict=True, extra="forbid")
    streamId: str
    activationId: str
    deviceRef: str
    instanceRef: str
    epoch: int
    authRev: int
    grantRev: int
    startSeq: int
    challenge: str
    observedDigest: str = Field(pattern=r"^[0-9a-f]{64}$")
    listening: bool


async def _snapshot(session, hub, token_hash, request, reception):
    source = await lock_source(session, hub, token_hash)
    stream = await lock_stream(session, source, request["streamId"])
    sub = source.sub
    caught_up = request["expectedSeq"] == stream.ack_seq == stream.offered_seq == sub.event_seq
    if sub.needs_unread_reconcile or not caught_up:
        raise HTTPException(409, "LISTENER_NOT_CAUGHT_UP")
    device = await session.get(Device, sub.bound_device_id)
    phone = hub.get_session(sub.bound_device_id)
    status = await reception(session, hub, sub)
    if (not device or device.status != "idle" or not phone or phone is not hub.get_session(sub.bound_device_id)
            or phone.ws_session_id != source.session_id or phone.closed or phone.paused
            or not phone.authenticated or not phone.registered or not phone.login_registration_valid
            or not phone.supports_wechat_managed_profile or is_simulated_device(device, hub, device.id)
            or METHOD not in phone.supported_methods or CAPABILITY not in phone.capabilities
            or not status.get("login_capable") or not status.get("ready")
            or not 0 <= time.monotonic() - phone.reception_mono <= settings.heartbeat_timeout_sec):
        raise HTTPException(409, "LISTENER_UNAVAILABLE")
    # grantRev is the SB activation's revision. The bearer, B06 inventory
    # and current instance determine authorization independently of that value.
    identity = source.identity()
    identity.pop("accountId")
    context = {**identity, "streamId": stream.id, "activationId": request["activationId"],
               "grantRev": request["grantRev"], "startSeq": stream.ack_seq}
    return phone, context, sub.id, sub.reconcile_generation, sub.wechat_id


async def confirm_listener(db, hub, token_hash, request, reception):
    async with transaction(db) as session:
        phone, context, subscription, generation, account = await _snapshot(
            session, hub, token_hash, request, reception,
        )

    # No row lock during device I/O. Use the exact socket that opened the
    # stream. A retry always requires a new observation, even for the same ID.
    challenge = secrets.token_hex(32)
    params = {**context, "deviceId": phone.device_id, "subscriptionId": subscription,
              "challenge": challenge, "app": "wechat", "slot": "primary"}
    try:
        result = await hub.call_rpc(phone.device_id, METHOD, params, timeout=3, session=phone)
        proof = Confirmation.model_validate(result)
    except (RpcCallError, ValidationError):
        raise HTTPException(409, "LISTENER_UNCONFIRMED") from None
    if (not proof.listening or proof.challenge != challenge
            or proof.model_dump(exclude={"listening", "challenge", "observedDigest"}) != context
            or not constant_time_equals(proof.observedDigest, hash_secret("listener:" + challenge + ":" + account))):
        raise HTTPException(409, "LISTENER_UNCONFIRMED")

    async with transaction(db) as session:
        fresh, confirmed, sid, current, observed = await _snapshot(session, hub, token_hash, request, reception)
        if (fresh is not phone or confirmed != context or sid != subscription
                or generation != current or observed != account):
            raise HTTPException(409, "LISTENER_CHANGED")
        return {**confirmed, "proofRef": _ref("listener-ready-v1", confirmed, generation)}
