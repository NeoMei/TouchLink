"""Independent private inbox over loopback. No WeChat service or account setup."""
import asyncio
from contextlib import asynccontextmanager
import hashlib
import json
import os

import httpx
import pytest
import websockets
from sqlalchemy import select

from app.api.v1.superbots_xhs import CAP, METHOD, Control, Offer, options
from app.db.models import ServiceSubscription
from app.db.session import DatabaseManager
from test_login_verification import receive, rpc
from test_wechat_device_assignment import (
    _create_device, _login_user, _reset_pg_tables, isolated_pg_url, live_pg_server,
)

BASE = "/api/v1/services/xhs/superbots/"
CONSENT = {"deviceId": "xhs_only", "confirmPrivateOnly": True}


@asynccontextmanager
async def connect(server, token):
    async with websockets.connect(server["ws_url"] + "?device_id=xhs_only",
                                  additional_headers={"Authorization": "Bearer " + token}) as ws:
        await rpc(ws, "device.register", device_id="xhs_only", device_type="phone", android_api=34,
                  supported_methods=[METHOD], capabilities=[CAP], protocol_version="1.1")
        await rpc(ws, "device.heartbeat", screen_on=True, a11y_enabled=True, capabilities=[CAP])
        yield ws


@asynccontextmanager
async def setup(server, monkeypatch):
    db = DatabaseManager(server["pg_url"])
    try:
        await _reset_pg_tables(db)
        async with httpx.AsyncClient(base_url=server["base_url"], trust_env=False) as c:
            owner, uid = await _login_user(c, "xhs_owner")
            other, _ = await _login_user(c, "other")
            token = await _create_device(db, "xhs_only", owner_user_id=uid, capabilities=[CAP])
            assert (await c.post(BASE + "authorize", headers=owner, json=CONSENT)).status_code == 404
            monkeypatch.setattr(options, "superbots_xhs_reception", True)
            assert (await c.post(BASE + "authorize", headers=other, json=CONSENT)).status_code == 403
            yield db, c, owner, token
    finally:
        await db.close()


async def android(frame, name):
    cp = os.getenv("TOUCHLINK_PASSIVE_JVM_CLASSPATH")
    if not cp:
        pytest.skip("Compile the Android JVM peer and set TOUCHLINK_PASSIVE_JVM_CLASSPATH")
    proc = await asyncio.create_subprocess_exec(
        os.path.join(os.environ["JAVA_HOME"], "bin", "java"), "-cp", cp,
        "com.touchlink.android.net." + name + "ReaderTest",
        stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE)
    output, _ = await proc.communicate(json.dumps(frame["params"]).encode() + b"\n")
    assert proc.returncode == 0
    return json.loads(output)


async def start(c, ws, auth, path, body):
    task = asyncio.create_task(c.post(BASE + path, headers=auth, json=body))
    frame = await receive(ws)
    assert frame["method"] == METHOD and "wechat" not in json.dumps(frame)
    assert frame["params"]["action"] == path
    return task, frame


async def reply(ws, frame, payload):
    await ws.send(json.dumps({"jsonrpc": "2.0", "id": frame["id"], "result": payload}))


async def call(c, ws, auth, path, body):
    task, frame = await start(c, ws, auth, path, body)
    await reply(ws, frame, await android(frame, "Xhs"))
    response = await task
    assert response.status_code == 200 and response.headers["cache-control"] == "no-store", response.text
    assert "xhs_test_1" not in response.text and "origin1" not in response.text
    return response.json()


async def test_android_xhs_reconnect_and_handoff(live_pg_server, monkeypatch):
    async with setup(live_pg_server, monkeypatch) as (db, c, owner, token):
        async with connect(live_pg_server, token) as ws:
            grant = await call(c, ws, owner, "authorize", CONSENT)
            assert grant["startSeq"] == grant["ackSeq"] == 0 and not grant["execute"]
            bound = {"streamId": grant["streamId"]}
            assert (await c.post(BASE + "status", headers=owner, json={"deviceId": "xhs_only"})).json() == bound
            auth = {"Authorization": "Bearer " + grant["token"]}
            query = {**bound, "afterSeq": 0}
            assert (await c.post(BASE + "pull", headers=owner, json=query)).status_code == 401
            assert (await c.post(BASE + "ack", headers=auth, json={**bound, "ackSeq": 1})).status_code == 409
            a, = (await call(c, ws, auth, "pull", query))["events"]
            assert not a["draftEligible"] and a["state"] == "unassigned"
            cmd = {**bound, "targetRef": a["target"]["ref"]}
            for rev, action in enumerate(["assign", "takeover"]):
                state = await call(c, ws, auth, "control", {**cmd, "expectedRev": rev, "action": action})
                assert state["controlRev"] == rev + 1
            assert state["state"] == "human"
            # A missing operation response never justifies another transition.
            # Recheck the same device and peer without changing the grant or cursor.
            wrong = {**cmd, "targetRef": "0" * 64}
            assert (await c.post(BASE + "control-status", headers=auth, json=wrong)).status_code == 409
            for invalid in [True, False, False]:
                task = asyncio.create_task(c.post(BASE + "control-status", headers=auth, json=cmd))
                frame = await receive(ws)
                assert frame["method"] == METHOD and frame["params"]["action"] == "control"
                evidence = await android(frame, "Xhs")
                if invalid:
                    evidence["targetRef"] = "0" * 64
                await reply(ws, frame, evidence)
                checked = await task
                if invalid:
                    assert checked.status_code == 409
                else:
                    assert checked.status_code == 200 and checked.json() == state
        async with connect(live_pg_server, token) as ws:
            replay, = (await call(c, ws, auth, "pull", query))["events"]
            assert replay["eventId"] == a["eventId"] and replay["state"] == "human"
            assert replay["proofRef"] == a["proofRef"] and not replay["draftEligible"]
            receipt = {**cmd, "operationId": "reply_1", "eventId": a["eventId"]}
            wrong = {**receipt, "targetRef": "4"*64}
            assert (await c.post(BASE + "receipt", headers=auth, json=wrong)).status_code == 409
            assert (await call(c, ws, auth, "receipt", receipt))["receiptRef"]
            for n in [2, 1, 1]:
                response = await c.post(BASE + "ack", headers=auth, json={**bound, "ackSeq": n})
                assert response.status_code == (409 if n == 2 else 200)
            b, = (await call(c, ws, auth, "pull", {**bound, "afterSeq": 1}))["events"]
            assert b["target"] != a["target"] and not b["draftEligible"] and b["text"] == a["text"]
            stale = {**cmd, "action": "release", "expectedRev": 1}
            assert (await c.post(BASE + "control", headers=auth, json=stale)).status_code == 409
            task, frame = await start(c, ws, auth, "control", {**stale, "expectedRev": 2})
            data = await android(frame, "Xhs")
            await reply(ws, frame, {**data, "latestSeq": 2, "loginRef": "0"*64})
            assert (await task).status_code == 409
            task, frame = await start(c, ws, auth, "control", {**stale, "expectedRev": 2})
            await reply(ws, frame, {**await android(frame, "Xhs"), "latestSeq": 2})
            assert (await task).json()["state"] == "assigned"
            async with db.session_factory() as s:
                assert not await s.scalar(select(ServiceSubscription.id))
                assert (await s.get(Control, (bound["streamId"], cmd["targetRef"]))).revision == 3
                assert (await s.get(Offer, (bound["streamId"], 1))).event_id == a["eventId"]
        assert (await c.post(BASE + "revoke", headers=owner, json=bound)).status_code == 200
        assert (await c.post(BASE + "pull", headers=auth, json=query)).status_code == 401


async def test_xhs_rejects_non_private_gap_replay_and_revoked_grant(live_pg_server, monkeypatch):
    async with setup(live_pg_server, monkeypatch) as (_, c, owner, token), connect(live_pg_server, token) as ws:
        def evidence(frame):
            challenge = frame["params"]["challenge"]
            account = "a"*64
            return {"challenge": challenge, "loginRef": "b"*64, "accountDigest": account, "listening": True,
                    "latestSeq": 3, "observedDigest": hashlib.sha256(f"xhs:{challenge}:{account}".encode()).hexdigest()}
        task, frame = await start(c, ws, owner, "authorize", CONSENT)
        await reply(ws, frame, evidence(frame))
        grant = (await task).json()
        auth = {"Authorization": "Bearer " + grant["token"]}
        bound = {"streamId": grant["streamId"]}
        query = {**bound, "afterSeq": 3}
        assert (await c.post(BASE + "pull", headers=auth, json={**query, "afterSeq": 0})).status_code == 409
        msg = {"seq": 4, "text": "synthetic", "direct": True, "live": True, "own": False,
               "targetRef": "c"*64, "originDigest": "d"*64}
        for patch, status in [({"seq": 5}, 409), ({"direct": False}, 409), ({}, 200), ({"text": "conflict"}, 409)]:
            task, frame = await start(c, ws, auth, "pull", query)
            await reply(ws, frame, {**evidence(frame), "latestSeq": 4, "event": {**msg, **patch}})
            assert (await task).status_code == status
        task, frame = await start(c, ws, auth, "pull", query)
        assert (await c.post(BASE + "revoke", headers=owner, json=bound)).status_code == 200
        await reply(ws, frame, {**evidence(frame), "latestSeq": 4, "event": msg})
        assert (await task).status_code == 401
