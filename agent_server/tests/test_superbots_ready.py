"""Loopback HTTP, isolated PostgreSQL and authenticated WS. No device operations."""
import asyncio
from contextlib import asynccontextmanager
import hashlib
import json
import os

import pytest
import websockets
from sqlalchemy import select, update

from app.api.v1.superbots_events import options
from app.db.models import ServiceSubscription, WeChatCsChannelGrant, WeChatCsOutboundMessage
from app.services.superbots_ready import CAPABILITY, METHOD
from test_login_verification import ACCOUNT, CAP, COMMAND, proof, receive, report, respond_recheck, rpc, start
from test_superbots_events import BASE, contracts, post, server
from test_wechat_device_assignment import (
    _create_cs_instance, _create_device, _grant_superbots, _login_user, isolated_pg_url,
)

CAPS = ["a11y", CAP, CAPABILITY, "wechat_scoped_ingress_v1", "wechat_managed_profile_v1"]


async def heartbeat(ws, **changes):
    values = dict(capabilities=CAPS, a11y_enabled=True, wechat_unlocked=True, wechat_window_ocr=True,
                  wechat_listener_connected=True, wechat_listener_enabled=True, wechat_patrol_age_ms=0,
                  wechat_scan_age_ms=0, screen_on=True)
    await ws.send(json.dumps({"jsonrpc": "2.0", "id": "hb", "method": "device.heartbeat",
                              "params": {**values, **changes}}))
    reply = await receive(ws)
    if reply.get("method") == COMMAND and reply["params"]["kind"] == "cancel":
        # A lost permission also ends B06's still visible verification prompt.
        reply = await receive(ws)
    assert reply["id"] == "hb" and reply["result"]["ok"]


@asynccontextmanager
async def opened(server, *, ready=True):
    app, client, url, _ = server
    db = app.state.db
    user, uid = await _login_user(client, "watcher")
    token = await _create_device(db, "target", owner_user_id=uid)
    sub = await _create_cs_instance(client, user, wechat_id=ACCOUNT, bound_device_id="target")
    sid = sub["id"]
    auth = {"Authorization": "Bearer " + await _grant_superbots(client, user, sid)}
    async with websockets.connect(url + "?device_id=target", additional_headers={"Authorization": "Bearer " + token}) as ws:
        await rpc(ws, "device.register", device_id="target", device_type="phone", android_api=34,
                  supported_methods=[COMMAND, METHOD] if ready else [COMMAND],
                  capabilities=CAPS, protocol_version="1.1")
        # Fixture starts just after a successful unread reconciliation.
        async with db.session_factory() as session, session.begin():
            await session.execute(update(ServiceSubscription).where(ServiceSubscription.id == sid)
                                  .values(needs_unread_reconcile=False))
        await heartbeat(ws)
        path, cmd = await start(client, auth, ws, "ready_login")
        for seq, name in enumerate(["acknowledged", "returning", "confirmed"], 1):
            extra = {"observedDigest": proof(cmd)} if seq == 3 else {}
            assert (await report(ws, cmd, seq, name, **extra))["accepted"]
        result = asyncio.create_task(client.get(path, headers=auth))
        await respond_recheck(ws, await receive(ws))
        confirmed = (await result).json()
        stream = await post(client, auth, "open", {k: confirmed[k] for k in ("verificationId", "proofRef")})
        body = {"activationId": "batch", "streamId": stream["streamId"], "grantRev": 2, "expectedSeq": stream["ackSeq"]}
        yield db, sid, ws, client, auth, body, stream


async def begin(client, auth, body, ws):
    task = asyncio.create_task(client.post(BASE + "/ready", headers=auth, json=body))
    frame = await receive(ws)
    assert frame["method"] == METHOD and ACCOUNT not in json.dumps(frame)
    params = frame["params"]
    assert params["startSeq"] == body["expectedSeq"] and params["activationId"] == body["activationId"]
    return task, frame


def evidence(frame):
    p = frame["params"]
    reply = {k: v for k, v in p.items() if k not in {"deviceId", "subscriptionId", "app", "slot"}}
    digest = hashlib.sha256(("listener:" + p["challenge"] + ":" + ACCOUNT).encode()).hexdigest()
    return {**reply, "listening": True, "observedDigest": digest}


async def answer(ws, frame, data):
    await ws.send(json.dumps({"jsonrpc": "2.0", "id": frame["id"], "result": data}))


async def test_ready_rechecks_every_retry_and_rejects_wrong_or_stale_evidence(server, monkeypatch):
    async with opened(server) as (db, sid, ws, client, auth, body, stream):
        await post(client, auth, "ready", body, 404)
        monkeypatch.setattr(options, "superbots_listener_ready", True)
        await post(client, {}, "ready", body, 401)
        for bad in ({"grantRev": True}, {"grantRev": 0}, {"expectedSeq": "1"}, {"deviceRef": "other"}):
            await post(client, auth, "ready", {**body, **bad}, 422)
        await post(client, auth, "ready", {**body, "streamId": "unknown"}, 409)
        task, frame = await begin(client, auth, body, ws)
        valid = evidence(frame)
        await answer(ws, frame, valid)
        response = await task
        assert response.status_code == 200 and response.headers["cache-control"] == "no-store"
        result = response.json()
        assert len(result["proofRef"]) == 64
        assert result == {k: stream[k] for k in ("streamId", "deviceRef", "instanceRef", "epoch", "authRev", "startSeq")} | {
            "activationId": "batch", "grantRev": 2, "proofRef": result["proofRef"]}
        for patch in (valid, {"listening": False}, {"listening": 1}, {"observedDigest": "0" * 64},
                      {"activationId": "other"}, {"authRev": True}, {"startSeq": 999}, {"grantRev": 3},
                      {"instanceRef": "other"}, {"deviceRef": "other"}, {"epoch": 999}, {"raw": "unwanted"}):
            task, retry = await begin(client, auth, body, ws)
            assert retry["params"]["challenge"] != frame["params"]["challenge"]
            await answer(ws, retry, {**evidence(retry), **patch})
            assert (await task).status_code == 409
        task, retry = await begin(client, auth, body, ws)
        await answer(ws, retry, evidence(retry))
        assert (await task).json() == result
        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sid)
            assert sub.event_seq == body["expectedSeq"] and sub.consumer_cursor_seq == 0
            assert not await session.scalar(select(WeChatCsOutboundMessage.id))


@pytest.mark.parametrize("update_hb", [
    {"wechat_listener_enabled": False}, {"wechat_listener_connected": False},
    {"wechat_unlocked": False}, {"wechat_window_ocr": False}, {"a11y_enabled": False},
    {"wechat_patrol_age_ms": 62000}, {"wechat_scan_age_ms": -1}, {"paused": True},
    {"capabilities": [CAP]}, {"capabilities": CAPS + ["simulated_test_device"]},
])
async def test_ready_requires_live_scoped_patrol_permissions(server, monkeypatch, update_hb):
    monkeypatch.setattr(options, "superbots_listener_ready", True)
    async with opened(server) as (_, _, ws, c, auth, body, _):
        await heartbeat(ws, **update_hb)
        await post(c, auth, "ready", body, 409)
        assert (await rpc(ws, "device.ping"))["ok"]


async def test_ready_requires_clean_watermark(server, monkeypatch):
    monkeypatch.setattr(options, "superbots_listener_ready", True)
    async with opened(server) as (db, sid, ws, c, auth, body, _):
        await heartbeat(ws)
        await post(c, auth, "ready", {**body, "expectedSeq": body["expectedSeq"] + 1}, 409)
        async with db.session_factory() as session, session.begin():
            sub = await session.get(ServiceSubscription, sid)
            sub.require_unread_reconcile()
        await post(c, auth, "ready", body, 409)
        assert (await rpc(ws, "device.ping"))["ok"]


async def test_old_phone_never_receives_ready(server, monkeypatch):
    monkeypatch.setattr(options, "superbots_listener_ready", True)
    async with opened(server, ready=False) as (_, _, ws, c, auth, body, _):
        await post(c, auth, "ready", body, 409)
        assert (await rpc(ws, "device.ping"))["ok"]


@pytest.mark.parametrize("change", ["incoming", "unread", "grant", "offline", "listener"])
async def test_change_during_rpc_wins_before_confirmation(server, monkeypatch, change):
    monkeypatch.setattr(options, "superbots_listener_ready", True)
    async with opened(server) as (db, sid, ws, c, auth, body, _):
        task, frame = await begin(c, auth, body, ws)
        async with asyncio.timeout(2), db.session_factory() as session, session.begin():
            sub = await session.get(ServiceSubscription, sid, with_for_update=True)
            if change == "incoming":
                sub.event_seq += 1
            elif change == "unread":
                sub.require_unread_reconcile()
                sub.needs_unread_reconcile = False
            elif change == "grant":
                await session.execute(update(WeChatCsChannelGrant).where(WeChatCsChannelGrant.subscription_id == sid)
                                      .values(active_subscription_id=None))
        if change == "offline":
            await ws.close()
        else:
            if change == "listener":
                await heartbeat(ws, wechat_listener_connected=False)
            await answer(ws, frame, evidence(frame))
        response = await task
        assert response.status_code in (401, 409) and "proofRef" not in response.text


async def test_advance_requires_actual_contiguous_ack_and_new_confirm(server, monkeypatch):
    from app.services.wechat_cs_channel import append_channel_event

    monkeypatch.setattr(options, "superbots_listener_ready", True)
    async with opened(server) as (db, sid, ws, c, auth, body, _):
        async with db.session_factory() as session, session.begin():
            sub = await session.get(ServiceSubscription, sid)
            event, _ = await append_channel_event(session, sub=sub, event_type="device_online")
            seq = event.seq
        await post(c, auth, "ready", body, 409)
        next_body = {**body, "expectedSeq": seq}
        await post(c, auth, "ready", next_body, 409)
        cursor = {"streamId": body["streamId"]}
        page = await post(c, auth, "pull", cursor)
        assert page["latestSeq"] == seq and page["nextSeq"] == seq
        await post(c, auth, "ready", next_body, 409)
        await post(c, auth, "ack", {**cursor, "ackSeq": seq})
        await post(c, auth, "ready", body, 409)
        task, frame = await begin(c, auth, next_body, ws)
        await answer(ws, frame, evidence(frame))
        assert (await task).json()["startSeq"] == seq


async def test_missing_device_response_is_not_a_positive_ack(server, monkeypatch):
    monkeypatch.setattr(options, "superbots_listener_ready", True)
    async with opened(server) as (_, _, ws, c, auth, body, _):
        task, _ = await begin(c, auth, body, ws)
        response = await task
        assert response.status_code == 409 and "proofRef" not in response.text
        assert (await rpc(ws, "device.ping"))["ok"]


async def test_android_read_only_peer(server, monkeypatch):
    classpath = os.getenv("TOUCHLINK_READY_JVM_CLASSPATH")
    if not classpath:
        pytest.skip("Set TOUCHLINK_READY_JVM_CLASSPATH for the compiled Android peer")
    monkeypatch.setattr(options, "superbots_listener_ready", True)
    async with opened(server) as (_, _, ws, client, auth, body, _):
        task, frame = await begin(client, auth, body, ws)
        peer = await asyncio.create_subprocess_exec(
            os.path.join(os.environ["JAVA_HOME"], "bin", "java"), "-cp", classpath,
            "com.touchlink.android.wechat.ListenerReadyTest",
            stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
        )
        reply, _ = await peer.communicate(json.dumps(frame["params"]).encode() + b"\n")
        assert peer.returncode == 0 and ACCOUNT.encode() not in reply
        actual = json.loads(reply)
        assert actual == evidence(frame)
        await answer(ws, frame, actual)
        result = await task
        assert result.status_code == 200 and result.json()["startSeq"] == body["expectedSeq"]
