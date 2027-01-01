"""Isolated PostgreSQL, real HTTP and authenticated WS. No Android device."""
import asyncio
from contextlib import asynccontextmanager
import hashlib
import json
import os

import pytest
import websockets
from sqlalchemy import select

from app.api.v1.superbots_clone import CAP, METHOD, options
from app.db.models import WeChatCsChannelGrant, WeChatCsOutboundMessage, utcnow
from test_login_verification import ACCOUNT, BASE, receive, rpc
from test_superbots_events import contracts, server
from test_superbots_ready import answer, heartbeat
from test_wechat_device_assignment import (
    _create_cs_instance, _create_device, _grant_superbots, _login_user, isolated_pg_url,
)

URL = BASE + "/clone/"
VERIFY = {"systemUser": 10}


@asynccontextmanager
async def connected(server, slot="clone"):
    app, client, url, _ = server
    db = app.state.db
    user, uid = await _login_user(client, "clone_owner")
    token = await _create_device(db, "target", owner_user_id=uid)
    sub = await _create_cs_instance(client, user, wechat_id=ACCOUNT, wechat_clone_slot=slot, bound_device_id="target")
    auth = {"Authorization": "Bearer " + await _grant_superbots(client, user, sub["id"])}
    async with websockets.connect(url + "?device_id=target", additional_headers={"Authorization": "Bearer " + token}) as ws:
        await rpc(ws, "device.register", device_id="target", device_type="phone", android_api=34,
                  supported_methods=[METHOD], capabilities=[CAP, "a11y"], protocol_version="1.1")
        await heartbeat(ws, capabilities=[CAP, "a11y"])
        yield client, auth, ws, db


async def begin(c, auth, ws, path="verify", body=VERIFY):
    task = asyncio.create_task(c.post(URL + path, headers=auth, json=body))
    frame = await receive(ws)
    assert frame["method"] == METHOD and ACCOUNT not in json.dumps(frame)
    assert frame["params"]["slot"] == "clone" and frame["params"]["systemUser"] == 10
    return task, frame


def sample(frame, **patch):
    p = frame["params"]
    return dict({"challenge": p["challenge"], "systemUser": 10, "windowId": 20, "latestSeq": 0,
                 "observedDigest": hashlib.sha256(f"clone:{p['challenge']}:{ACCOUNT}".encode()).hexdigest(),
                 "loginRef": "1" * 64, "listening": True, "text": True, "attachment": False}, **patch)


async def test_unchanged_primary_and_capability_loss(server, monkeypatch):
    async with connected(server, "primary") as (c, auth, ws, _):
        assert (await c.post(URL + "verify", headers=auth, json=VERIFY)).status_code == 404
        monkeypatch.setattr(options, "superbots_clone_reception", True)
        assert (await c.post(URL + "verify", headers=auth, json=VERIFY)).status_code == 403
        assert (await rpc(ws, "device.ping"))["ok"]


async def test_clone_recheck_and_stop(server, monkeypatch):
    monkeypatch.setattr(options, "superbots_clone_reception", True)
    async with connected(server) as (c, auth, ws, db):
        await heartbeat(ws, capabilities=[CAP], wechat_listener_connected=False)
        assert (await c.post(URL + "verify", headers=auth, json=VERIFY)).status_code == 409
        await heartbeat(ws, capabilities=[CAP])
        for bad in ({"systemUser": 0}, {"systemUser": True}, {**VERIFY, "accountId": "other"}):
            assert (await c.post(URL + "verify", headers=auth, json=bad)).status_code == 422
        for patch in ({"systemUser": 0}, {"challenge": "3"*64}, {"observedDigest": "4"*64}, {"windowId": 0},
                      {"listening": False}, {"unexpected": "raw"}):
            task, frame = await begin(c, auth, ws)
            await answer(ws, frame, sample(frame, **patch))
            assert (await task).status_code == 409
        task, frame = await begin(c, auth, ws)
        await answer(ws, frame, sample(frame))
        stream = {"streamId": (await task).json()["streamId"]}
        for patch in ({"loginRef": "2"*64}, {"targetRef": "4"*64}, {"attachment": False}):
            target = {**stream, "targetRef": "3"*64, "kind": "attachment"}
            task, frame = await begin(c, auth, ws, "preflight", target)
            await answer(ws, frame, {**sample(frame, targetRef=target["targetRef"], kind="attachment", attachment=True), **patch})
            assert (await task).status_code == 409
        task, frame = await begin(c, auth, ws, "inspect", stream)
        assert (await c.post(URL + "disable", headers=auth, json=stream)).json() == {"disabled": True}
        await answer(ws, frame, sample(frame, targetRef="f"*64))
        assert (await task).status_code == 409
        assert (await c.post(URL + "inspect", headers=auth, json=stream)).status_code == 409
        await heartbeat(ws, capabilities=[])
        assert (await c.post(URL + "verify", headers=auth, json=VERIFY)).status_code == 409
        await heartbeat(ws, capabilities=[CAP])
        task, frame = await begin(c, auth, ws)
        async with db.session_factory() as s, s.begin():
            grant = await s.scalar(select(WeChatCsChannelGrant).with_for_update())
            grant.revoked_at = utcnow()
        await answer(ws, frame, sample(frame))
        assert (await task).status_code == 401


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


async def test_android_clone(server, monkeypatch):
    monkeypatch.setattr(options, "superbots_clone_reception", True)
    async with connected(server) as (c, auth, ws, db):
        async def read(path, body):
            task, frame = await begin(c, auth, ws, path, body)
            await answer(ws, frame, await android(frame, "Clone"))
            response = await task
            assert response.status_code == 200 and response.headers["cache-control"] == "no-store"
            assert ACCOUNT not in response.text and "private-1" not in response.text
            return response.json()
        first = await read("verify", VERIFY)
        assert first["capabilities"] == {"text": True, "attachment": False, "execute": False}
        stream = {"streamId": first["streamId"]}
        target = (await read("inspect", stream))["target"]
        event, = (await read("pull", {**stream, "afterSeq": 0}))["events"]
        assert event["kind"] == "backfill" and event["target"] == target
        cmd = {**stream, "targetRef": target["ref"], "kind": "text"}
        assert (await read("preflight", cmd))["target"] == target
        assert (await read("receipt", {**cmd, "operationId": "op1"}))["receiptRef"]
        assert (await read("verify", VERIFY))["epoch"] == first["epoch"] + 1
        assert (await c.post(URL + "inspect", headers=auth, json=stream)).status_code == 409
        async with db.session_factory() as s:
            assert not await s.scalar(select(WeChatCsOutboundMessage.id))
