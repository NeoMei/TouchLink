"""Authenticated, passive WeChat group events. Independent cursor per group membership."""
from fastapi import APIRouter, Depends, HTTPException, Request
from pydantic import Field
from pydantic_settings import BaseSettings, SettingsConfigDict

from app.api.v1.superbots_events import _authenticate
from app.core.security import constant_time_equals, hash_secret
from app.services.login_verification import transaction
from app.services.passive_evidence import Digest, Observation, Sequence, Strict, observe, owned_phone
from app.services.superbots_events import _ref, lock_source, lock_stream
from app.services.wechat_cs_superbots import enforce_rate_limit

METHOD = "wechat.groupObservation"
CAP = "passive_wechat_group_v1"
router = APIRouter(prefix="/groups")


class Options(BaseSettings):
    model_config = SettingsConfigDict(env_file=".env", extra="ignore")
    superbots_group_reception: bool = False


options = Options()


class Open(Strict):
    streamId: Digest


class Pull(Open):
    groupRef: Digest
    loginRef: Digest
    membershipRef: Digest
    startSeq: Sequence
    proofRef: Digest
    afterSeq: Sequence


class Event(Strict):
    seq: Sequence
    speakerRef: Digest
    originDigest: Digest
    member: bool
    mentioned: bool
    own: bool
    live: bool
    text: str | None = Field(default=None, min_length=1, max_length=4096, pattern=r"\S")


class Evidence(Observation):
    active: bool
    canSpeak: bool
    groupRef: Digest
    membershipRef: Digest
    latestSeq: Sequence
    event: Event | None = None


async def _snapshot(session, hub, token, body):
    source = await lock_source(session, hub, token)
    stream = await lock_stream(session, source, body.streamId)
    sub = source.sub
    _, _, phone = await owned_phone(session, hub, sub.user_id, sub.bound_device_id, METHOD, CAP)
    if (phone.ws_session_id != source.session_id or not phone.login_registration_valid
            or not all(phone.reception.get(k) for k in ("listener_connected", "listener_enabled",
                                                        "unlocked", "managed", "login_capable"))):
        raise HTTPException(409, "GROUP_UNAVAILABLE")
    return phone, {**source.identity(), "streamId": stream.id}, sub.wechat_id


def _project(ctx, body, proof):
    start = body.startSeq if isinstance(body, Pull) else proof.latestSeq
    group = proof.groupRef
    lease = _ref("membership", ctx, group, proof.loginRef, proof.membershipRef, start)
    channel = _ref("group-stream", lease)
    common = {**ctx, "groupRef": group, "groupStreamId": channel, "startSeq": start,
              "loginRef": proof.loginRef, "membershipRef": proof.membershipRef,
              "proofRef": lease, "policy": "mention_only", "execute": False}
    if not isinstance(body, Pull):
        return common
    if (group != body.groupRef or not constant_time_equals(body.proofRef, lease)
            or body.afterSeq < start or body.afterSeq > proof.latestSeq):
        raise HTTPException(409, "STALE_MEMBERSHIP")
    e = proof.event
    if (e is None) != (body.afterSeq == proof.latestSeq) or (e and e.seq != body.afterSeq + 1):
        raise HTTPException(409, "GROUP_GAP")
    page = {**common, "latestSeq": proof.latestSeq, "events": []}
    if not e:
        return page
    if e.member and not e.text:
        raise HTTPException(409, "MISSING_GROUP_TEXT")
    live = e.member and e.live
    event_id = _ref("group-event", channel, e.originDigest)
    item = {"seq": e.seq, "eventId": event_id, "target": {"kind": "group", "ref": group},
            "kind": ("own" if e.own else "inbound") if live else "backfill",
            "mentionEligible": False, "proofRef": _ref("group-evidence", lease, e.model_dump(), proof.canSpeak)}
    if e.member:
        item.update(speakerRef=e.speakerRef, text=e.text)
    if live and not e.own and e.mentioned:
        item.update(mentionRef=_ref("mention", channel, event_id, e.speakerRef), mentionEligible=proof.canSpeak)
        # The only object allowed into group help. No message, sender or private-chat material.
        item["help"] = {"groupRef": group, "eventId": event_id, "reason": "mentioned"}
    page["events"].append(item)
    return page


async def _read(request, body, token):
    if not options.superbots_group_reception:
        raise HTTPException(404, "NOT_ENABLED")
    db, hub = request.app.state.db, request.app.state.ws_hub
    enforce_rate_limit(request, scope="group_reader", subject=token, limit=120)
    async with transaction(db) as session:
        phone, ctx, account = await _snapshot(session, hub, token, body)
    async with phone.login_command_lock:
        async with transaction(db) as session:
            peer, fresh, observed = await _snapshot(session, hub, token, body)
            if peer is not phone or fresh != ctx or observed != account:
                raise HTTPException(409, "GROUP_CHANGED")
        params = {"app": "wechat", "slot": "primary", "streamId": body.streamId, "action": "open"}
        if isinstance(body, Pull):
            expected = _ref("membership", ctx, body.groupRef, body.loginRef, body.membershipRef, body.startSeq)
            if not constant_time_equals(body.proofRef, expected) or body.afterSeq < body.startSeq:
                raise HTTPException(409, "STALE_MEMBERSHIP")
            params.update(action="pull", groupRef=body.groupRef, afterSeq=body.afterSeq,
                          loginRef=body.loginRef, membershipRef=body.membershipRef)
        proof = await observe(hub, phone, METHOD, params, Evidence)
        if not proof.active or not constant_time_equals(
            proof.observedDigest, hash_secret(f"group:{proof.challenge}:{account}"),
        ):
            raise HTTPException(409, "MEMBERSHIP_UNCONFIRMED")
        async with transaction(db) as session:
            peer, fresh, observed = await _snapshot(session, hub, token, body)
            if peer is not phone or fresh != ctx or observed != account:
                raise HTTPException(409, "GROUP_CHANGED")
            return _project(ctx, body, proof)


@router.post("/open")
async def open_group(request: Request, body: Open, token=Depends(_authenticate)):
    return await _read(request, body, token)


@router.post("/pull")
async def pull_group(request: Request, body: Pull, token=Depends(_authenticate)):
    return await _read(request, body, token)
