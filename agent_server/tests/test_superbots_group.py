"""B06 -> B03 -> scoped group reader via real HTTP and authenticated WS."""
import asyncio
from contextlib import asynccontextmanager
import hashlib
import json
import os

import pytest
from sqlalchemy import select

from app.api.v1.superbots_group import CAP, METHOD, options
from app.db.models import ServiceSubscription, WeChatCsOutboundMessage
from test_login_verification import ACCOUNT, BASE, COMMAND, receive, rpc
from test_superbots_events import contracts, server
from test_superbots_ready import CAPS, answer, heartbeat, opened
from test_wechat_device_assignment import isolated_pg_url

URL = BASE + "/groups/"


@asynccontextmanager
async def room(server, monkeypatch):
    async with opened(server) as (db, sid, ws, c, auth, _, stream):
        data = {"streamId": stream["streamId"]}
        assert (await c.post(URL + "open", headers=auth, json=data)).status_code == 404
        monkeypatch.setattr(options, "superbots_group_reception", True)
        assert (await c.post(URL + "open", headers=auth, json=data)).status_code == 409
        await rpc(ws, "device.register", device_id="target", device_type="phone", android_api=34,
                  supported_methods=[COMMAND, METHOD], capabilities=CAPS + [CAP], protocol_version="1.1")
        await heartbeat(ws, capabilities=CAPS + [CAP], wechat_listener_connected=False)
        assert (await c.post(URL + "open", headers=auth, json=data)).status_code == 409
        await heartbeat(ws, capabilities=CAPS + [CAP])
        yield db, sid, ws, c, auth, data


async def begin(ws, c, auth, body):
    path = "preflight" if "eventProofRef" in body else "pull" if "afterSeq" in body else "open"
    task = asyncio.create_task(c.post(URL + path, headers=auth, json=body))
    frame = await receive(ws)
    assert frame["method"] == METHOD and ACCOUNT not in json.dumps(frame)
    return task, frame


def lease(result):
    return {k: result[k] for k in ("streamId", "groupRef", "startSeq", "proofRef", "loginRef", "membershipRef")}


def original(room, event):
    return {**lease(room), "groupStreamId": room["groupStreamId"], "seq": event["seq"],
            "eventId": event["eventId"], "eventProofRef": event["proofRef"]}


def sample(frame):
    p = frame["params"]
    return {"challenge": p["challenge"], "latestSeq": 10, "loginRef": "1"*64, "membershipRef": "2"*64,
            "groupRef": "3"*64, "active": True, "canSpeak": True,
            "observedDigest": hashlib.sha256(f"group:{p['challenge']}:{ACCOUNT}".encode()).hexdigest()}


async def test_membership_loss_and_read_only(server, monkeypatch):
    async with room(server, monkeypatch) as (db, sid, ws, c, auth, data):
        task, frame = await begin(ws, c, auth, data)
        await answer(ws, frame, sample(frame))
        query = {**lease((await task).json()), "afterSeq": 10}
        for bad in ({"groupRef": "0"*64}, {"startSeq": 0}, {"afterSeq": 9}, {"membershipRef": "7"*64}):
            assert (await c.post(URL + "pull", headers=auth, json={**query, **bad})).status_code == 409
        assert (await rpc(ws, "device.ping"))["ok"]
        event = {"text": "sensitive", "speakerRef": "4"*64, "seq": 11, "originDigest": "5"*64,
                 "member": True, "live": True, "mentioned": True, "own": False}
        for patch in ({"active": False}, {"loginRef": "6"*64}, {"membershipRef": "6"*64},
                      {"groupRef": "6"*64}, {"observedDigest": "0"*64}, {"challenge": "0"*64},
                      {"event": {**event, "seq": 12}}, {"event": {**event, "privateProfile": "bad"}}):
            task, frame = await begin(ws, c, auth, query)
            await answer(ws, frame, {**sample(frame), "latestSeq": 11, "event": event, **patch})
            response = await task
            assert response.status_code == 409 and "sensitive" not in response.text
        for patch in ({"member": False}, {"live": False}, {"own": True}):
            task, frame = await begin(ws, c, auth, query)
            await answer(ws, frame, {**sample(frame), "latestSeq": 11, "event": {**event, **patch}})
            response = await task
            item, = response.json()["events"]
            assert not item["mentionEligible"] and "help" not in item and "mentionRef" not in item
            if "member" in patch:
                assert "speakerRef" not in item and "text" not in item
        task, frame = await begin(ws, c, auth, query)
        await answer(ws, frame, {**sample(frame), "latestSeq": 11, "event": event, "canSpeak": False})
        muted, = (await task).json()["events"]
        assert muted["mentionRef"] and not muted["mentionEligible"]
        assert set(muted["help"]) == {"eventId", "groupRef", "reason"}
        # A lost listener after the request must withhold even a correct, structured reply.
        task, frame = await begin(ws, c, auth, query)
        await heartbeat(ws, capabilities=CAPS + [CAP], wechat_listener_connected=False)
        await answer(ws, frame, {**sample(frame), "latestSeq": 11, "event": event})
        lost = await task
        assert lost.status_code == 409 and "sensitive" not in lost.text
        await heartbeat(ws, capabilities=CAPS + [CAP])
        task, frame = await begin(ws, c, auth, query)
        async with db.session_factory() as s, s.begin():
            sub = await s.get(ServiceSubscription, sid, with_for_update=True)
            sub.binding_version += 1
        await answer(ws, frame, {**sample(frame), "latestSeq": 11, "event": event})
        assert (await task).status_code == 403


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


async def test_android_group(server, monkeypatch):
    async with room(server, monkeypatch) as (db, _, ws, c, auth, data):
        async def read(body):
            task, frame = await begin(ws, c, auth, body)
            await answer(ws, frame, await android(frame, "Group"))
            response = await task
            assert response.status_code == 200 and response.headers["cache-control"] == "no-store"
            assert ACCOUNT not in response.text and "@chatroom" not in response.text
            return response.json()
        opened_room = await read(data)
        assert not opened_room["execute"] and opened_room["policy"] == "mention_only"
        query = lease(opened_room)
        a, = (await read({**query, "afterSeq": 0}))["events"]
        b, = (await read({**query, "afterSeq": 1}))["events"]
        assert a["text"] == b["text"] and a["speakerRef"] != b["speakerRef"]
        assert a["target"] == b["target"] == {"kind": "group", "ref": query["groupRef"]}
        assert not a["mentionEligible"] and "mentionRef" not in a and "help" not in a
        assert b["mentionEligible"] and b["mentionRef"]
        assert b["help"] == {"eventId": b["eventId"], "groupRef": query["groupRef"], "reason": "mentioned"}
        check = original(opened_room, b)
        assert (await c.post(URL + "preflight", headers=auth, json=check)).status_code == 404
        monkeypatch.setattr(options, "superbots_group_preflight", True)
        monkeypatch.setattr(options, "superbots_group_reception", False)
        assert (await c.post(URL + "preflight", headers=auth, json=check)).status_code == 404
        monkeypatch.setattr(options, "superbots_group_reception", True)
        verified = await read(check)
        assert set(verified) == {"streamId", "groupStreamId", "groupRef", "eventId", "seq", "checkRef", "execute"}
        for key in ("streamId", "groupStreamId", "groupRef", "eventId", "seq"):
            assert verified[key] == check[key]
        assert verified["execute"] is False and len(verified["checkRef"]) == 64
        assert (await read(check))["checkRef"] != verified["checkRef"]
        assert (await read({**query, "afterSeq": 1}))["events"] == [b]
        async with db.session_factory() as s:
            assert not await s.scalar(select(WeChatCsOutboundMessage.id))


async def test_preflight_requires_same_latest_live_mention(server, monkeypatch):
    async with room(server, monkeypatch) as (db, sid, ws, c, auth, data):
        monkeypatch.setattr(options, "superbots_group_preflight", True)
        task, frame = await begin(ws, c, auth, data)
        await answer(ws, frame, sample(frame))
        opened_room = (await task).json()
        task, frame = await begin(ws, c, auth, {**lease(opened_room), "afterSeq": 10})
        event = {"text": "private text", "speakerRef": "4"*64, "seq": 11, "originDigest": "5"*64,
                 "member": True, "live": True, "mentioned": True, "own": False}
        await answer(ws, frame, {**sample(frame), "latestSeq": 11, "event": event})
        check = original(opened_room, (await task).json()["events"][0])
        path = URL + "preflight"
        for change in ({"seq": 10}, {"groupStreamId": "0"*64}, {"proofRef": "1"*64}, {"groupRef": "9"*64}):
            assert (await c.post(path, headers=auth, json={**check, **change})).status_code == 409
        for change in ({"text": "reply"}, {"afterSeq": 10}, {"seq": True}, {"execute": True}):
            assert (await c.post(path, headers=auth, json={**check, **change})).status_code == 422
        assert (await rpc(ws, "device.ping"))["ok"]

        async def recheck(patch=None, **ids):
            task, frame = await begin(ws, c, auth, {**check, **ids})
            p = frame["params"]
            assert p["action"] == "pull" and p["afterSeq"] == 10 and p["groupRef"] == check["groupRef"]
            assert not set(p).intersection(("text", "execute", "eventId", "eventProofRef"))
            await answer(ws, frame, {**sample(frame), "latestSeq": 11, "event": event, **(patch or {})})
            response = await task
            assert "private text" not in response.text and "checkRef" not in response.text
            assert response.status_code == 409

        for patch in ({"latestSeq": 12}, {"membershipRef": "7"*64}, {"loginRef": "8"*64},
                      {"active": False}, {"canSpeak": False}, {"groupRef": "6"*64}):
            await recheck(patch)
        for delta in ({"member": False}, {"own": True}, {"mentioned": False}, {"live": False},
                      {"speakerRef": "6"*64}, {"text": "changed"}, {"originDigest": "7"*64}):
            await recheck({"event": {**event, **delta}})
        await recheck(eventId="0"*64)
        await recheck(eventProofRef="0"*64)
        task, frame = await begin(ws, c, auth, check)
        async with db.session_factory() as s, s.begin():
            sub = await s.get(ServiceSubscription, sid, with_for_update=True)
            sub.binding_version += 1
        await answer(ws, frame, {**sample(frame), "latestSeq": 11, "event": event})
        lost = await task
        assert lost.status_code == 403 and "checkRef" not in lost.text
        async with db.session_factory() as s:
            assert not await s.scalar(select(WeChatCsOutboundMessage.id))
