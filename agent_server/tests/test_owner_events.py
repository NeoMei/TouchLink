"""Isolated PG, authenticated WS and the B03 HTTP consumer. No phone or external recipient."""
import time
from uuid import uuid4

from app.services.owner_events import CAP, EVENT
from app.services.superbots_events import EventStream
from app.services.wechat_cs_channel import append_channel_event
from test_dispatch import (
    CAPS, LOGIN, ROOT, STABLE, ServiceSubscription, WeChatCsCustomer, answer, contact, hash_secret,
    isolated_pg_url, live_pg_server, observation, post, rpc, select, settings, setup, submit,
)

STREAM = ROOT.rsplit("/", 1)[0] + "/event-streams"


async def source(db, cmd):
    async with db.session_factory.begin() as session:
        sub = await session.get(ServiceSubscription, cmd["subscriptionId"], with_for_update=True)
        stream = await session.scalar(select(EventStream))
        customer = await session.scalar(select(WeChatCsCustomer).where(WeChatCsCustomer.subscription_id == sub.id))
        event, _ = await append_channel_event(session, sub=sub, customer_id=customer.id, event_type="inbound_message",
                                              content_text="fixture", source_msg_id=uuid4().hex)
        cmd["lastInboundSeq"] = event.seq
        return stream.id


async def resolve(client, auth, event):
    body = {k: event[k] for k in ("streamId", "eventId", "seq", "payloadRef", "proofRef")}
    res = await client.post(STREAM + "/resolve", headers=auth, json=body)
    assert res.status_code == 200
    return res.json()


async def test_manual_evidence_and_original_echo(live_pg_server, monkeypatch):
    monkeypatch.setattr("test_dispatch.CAPS", CAPS + [CAP])
    # connect's default argument retains the original list.
    CAPS.append(CAP)
    try:
        async with setup(live_pg_server, monkeypatch) as (c, auth, ws, cmd, db, _):
            stream = await source(db, cmd)
            cv = await contact(ws)
            report = dict(contact=cv["contact_verification_id"], stable=STABLE, subscriptionId=cmd["subscriptionId"],
                          bindingVersion=cmd["bindingVersion"], loginDigest=hash_secret(LOGIN), text=cmd["text"],
                          basis="touch_send_new_right_bubble", nativeRef=uuid4().hex, occurredMs=int(time.time()*1000))

            async def push(**kw):
                return await rpc(ws, "event.push", type=EVENT, payload={**report, **kw})

            assert not (await push())["ok"]
            monkeypatch.setattr(settings, "superbots_owner_events", True)
            for wrong in (dict(loginDigest="0"*64), dict(contact="old"), dict(stable="same_name"),
                          dict(nativeRef=""), dict(occurredMs=1), dict(origin="system"), dict(bindingVersion=99)):
                assert not (await push(**wrong))["ok"]
            first = await push()
            assert first["ok"] and first["takeoverVersion"] == 1
            assert (await push())["seq"] == first["seq"]
            assert not (await push(text="different"))["ok"]
            assert (await post(c, auth, cmd)).status_code == 409
            cmd["takeoverVersion"] = 1
            pending, frame = await submit(c, auth, cmd, ws)
            native = uuid4().hex
            await answer(ws, frame, {"receipt": observation(frame, nativeRef=native)})
            assert (await pending).json()["proof"]["kind"] == "observed"
            assert not (await push(nativeRef=native))["ok"]
            page = (await c.post(STREAM + "/pull", headers=auth, json={"streamId": stream})).json()
            own, echo = page["events"][-2:]
            assert own["kind"] == "own" and echo["kind"] == "echo"
            assert own["target"] == echo["target"] == {"kind": "private", "ref": cmd["delivery"]["targetRef"]}
            assert cmd["text"] not in str(page) and STABLE not in str(page)
            a = await resolve(c, auth, own)
            b = await resolve(c, auth, echo)
            assert a["readOnly"] and b["readOnly"] and a["payload"]["text"] == cmd["text"]
            assert a["proof"]["nativeRef"] == report["nativeRef"] and a["proof"]["fresh"]
            assert a["proof"]["takeoverVersion"] == 1 and a["proof"]["type"] == "verified_manual_outbound"
            assert b["payload"] is None and b["proof"]["nativeRef"] == native
            assert b["event"]["operationId"] == cmd["delivery"]["operationId"]
            assert b["proof"]["requestId"] == cmd["requestId"] and b["proof"]["part"] == 0
            assert (await c.post(STREAM + "/ack", headers=auth, json={"streamId": stream, "ackSeq": echo["seq"]})).is_success
            assert not (await resolve(c, auth, own))["proof"]["fresh"]
    finally:
        CAPS.remove(CAP)
