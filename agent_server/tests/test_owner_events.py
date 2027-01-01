"""Isolated PG, authenticated WS and the B03 HTTP consumer. No phone or external recipient."""
import asyncio
import os
import json
from pathlib import Path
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
                                              content_text="fixture", source_msg_id=uuid4().hex, meta_json=dict(
            capture_kind="verified_live_chat", real_device=True, role="customer", contact_verification_id="ok",
            identity_confidence="verified_device", stable_contact_id_verified=True, stable_contact_id=STABLE,
            verified_wechat_id=LOGIN, binding_version=cmd["bindingVersion"], android_user_id=0,
            clone_slot="primary", wechat_clone_slot="primary", source_mode="real_device_a11y",
            source_proof="a11y_verified_live_chat", live_chat=True, history_backfill=False, is_history=False,
        ))
        cmd["lastInboundSeq"] = event.seq
        return stream.id


async def resolve(client, auth, event):
    body = {k: event[k] for k in ("streamId", "eventId", "seq", "payloadRef", "proofRef")}
    res = await client.post(STREAM + "/resolve", headers=auth, json=body)
    assert res.status_code == 200
    return res.json()


async def peer(*args, data):
    proc = await asyncio.create_subprocess_exec(*args, stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE)
    try:
        raw, _ = await asyncio.wait_for(proc.communicate(json.dumps(data).encode()), 12)
        assert proc.returncode == 0
        return json.loads(raw)
    finally:
        if proc.returncode is None:
            proc.kill()
            await proc.wait()


async def test_manual_evidence_and_original_echo(live_pg_server, monkeypatch):
    # connect's default argument retains the original list.
    CAPS.append(CAP)
    try:
        async with setup(live_pg_server, monkeypatch) as (c, auth, ws, cmd, db, _):
            stream = await source(db, cmd)
            cv = await contact(ws)
            cp = os.getenv("TOUCHLINK_OWNER_JVM_CLASSPATH")
            if cp:
                await asyncio.sleep(0.85)  # synthetic before/after frames span 800 ms
            report = dict(contact=cv["contact_verification_id"], stable=STABLE, subscriptionId=cmd["subscriptionId"],
                          bindingVersion=cmd["bindingVersion"], loginDigest=hash_secret(LOGIN), text=cmd["text"],
                          basis="touch_send_new_right_bubble", nativeRef=uuid4().hex, occurredMs=int(time.time()*1000))

            if cp:
                report = await peer(os.path.join(os.environ["JAVA_HOME"], "bin", "java"), "-cp", cp,
                                    "com.touchlink.android.wechat.OwnerObservationTest", data={**report, "login": LOGIN})
                assert report["basis"] == "edit_send_new_right_bubble"
            else:
                report["occurredMs"] += 1

            async def push(**kw):
                return await rpc(ws, "event.push", type=EVENT, payload={**report, **kw})

            assert not (await push())["ok"]
            monkeypatch.setattr(settings, "superbots_owner_events", True)
            for wrong in (dict(loginDigest="0"*64), dict(contact="old"), dict(stable="same_name"),
                          dict(nativeRef=""), dict(occurredMs=1), dict(origin="system"), dict(basis="bubble"),
                          dict(bindingVersion=99)):
                assert not (await push(**wrong))["ok"]
            # A newer inbound overtook the report between tap and confirmation.
            await asyncio.sleep(0.01)
            await source(db, cmd)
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
            if os.getenv("SUPERBOTS_OWNER_SOURCE"):
                resolver = Path(os.environ["SUPERBOTS_OWNER_SOURCE"]) / "src/server/workbench/owner-resolve.ts"
                result = await peer("node", "--input-type=module", "-e", """
                    import {readFileSync} from "node:fs";
                    const {resolveOwnerObservation}=await import(process.argv[1]);
                    const [phone,events,device]=JSON.parse(readFileSync(0,'utf8'));
                    const values=[];
                    for (const event of events) {
                      const p=await resolveOwnerObservation(phone,event,device,true);
                      values.push([p.origin,p.nativeRef,p.takeoverVersion]);
                    }
                    console.log(JSON.stringify(values));
                """, resolver.resolve().as_uri(), data=[
                    dict(channel_base_url=str(c.base_url).rstrip("/"), channel_token=auth["Authorization"][7:],
                         binding_version=cmd["bindingVersion"]), [own, echo], cmd["deviceId"]])
                assert result == [["manual", report["nativeRef"], 1], ["system", native, 1]]
            a = await resolve(c, auth, own)
            b = await resolve(c, auth, echo)
            assert a["readOnly"] and b["readOnly"] and a["payload"]["text"] == cmd["text"]
            assert "channelInboundSeq" not in a["proof"] and "channelInboundSeq" not in b["proof"]
            assert a["proof"]["nativeRef"] == report["nativeRef"] and a["proof"]["fresh"]
            assert a["proof"]["takeoverVersion"] == 1 and a["proof"]["type"] == "verified_manual_outbound"
            assert b["payload"] is None and b["proof"]["nativeRef"] == native
            assert b["event"]["operationId"] == cmd["delivery"]["operationId"]
            assert b["proof"]["requestId"] == cmd["requestId"] and b["proof"]["part"] == 0
            assert (await c.post(STREAM + "/ack", headers=auth, json={"streamId": stream, "ackSeq": echo["seq"]})).is_success
            assert not (await resolve(c, auth, own))["proof"]["fresh"]
    finally:
        CAPS.remove(CAP)


async def test_sqlite_session_queue_precedes_manual_validation(tmp_path, monkeypatch):
    """Hold the real session queue until its first inbound has been committed."""
    import socket
    import httpx
    import uvicorn
    from app.main import create_app
    from test_dispatch import (
        _create_cs_instance, _create_device, _grant_superbots, _login_user,
        bind, command, connect, options,
    )
    monkeypatch.setattr(settings, "superbots_owner_events", True)
    monkeypatch.setattr(settings, "superbots_login_verification", True)
    monkeypatch.setattr(options, "superbots_ordered_events", True)
    app = create_app(database_url="sqlite+aiosqlite:///" + str(tmp_path / "owner.db"),
                     redis_url="", bootstrap_demo=True, start_background_loops=False)
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        host = f"127.0.0.1:{sock.getsockname()[1]}"
        service = uvicorn.Server(uvicorn.Config(app, log_level="warning"))
        task = asyncio.create_task(service.serve(sockets=[sock]))
        release = asyncio.Event()
        try:
            async with asyncio.timeout(15):
                while not service.started:
                    if task.done():
                        await task
                        raise AssertionError("loopback start failed")
                    await asyncio.sleep(.01)
            async with httpx.AsyncClient(base_url="http://" + host, trust_env=False) as c:
                db, hub = app.state.db, app.state.ws_hub
                user, uid = await _login_user(c, "owner_queue")
                token = await _create_device(db, "phone", owner_user_id=uid)
                sid = (await _create_cs_instance(c, user, wechat_id=LOGIN, bound_device_id="phone"))["id"]
                auth = {"Authorization": "Bearer " + await _grant_superbots(c, user, sid)}
                ws = await connect({"ws_url": "ws://" + host + "/ws/v1/device"}, token, caps=[*CAPS, CAP])
                try:
                    cv = await contact(ws)
                    cmd = command(sid, cv["binding_version"])
                    await bind(c, auth, ws, cmd)
                    cv = await contact(ws)
                    session = hub.get_session("phone")
                    started = asyncio.Event()

                    async def first_inbound():
                        started.set()
                        await release.wait()
                        await source(db, cmd)
                    assert hub.enqueue_session_job("phone", session, first_inbound)
                    await asyncio.wait_for(started.wait(), 3)
                    report = dict(contact=cv["contact_verification_id"], stable=STABLE, subscriptionId=sid,
                                  bindingVersion=cmd["bindingVersion"], loginDigest=hash_secret(LOGIN), text="synthetic",
                                  basis="touch_send_new_right_bubble", nativeRef=uuid4().hex,
                                  occurredMs=int(time.time()*1000)+2000)
                    pending = asyncio.create_task(rpc(ws, "event.push", type=EVENT, payload=report))
                    async with asyncio.timeout(3):
                        while session.event_queue.empty() and not pending.done():
                            await asyncio.sleep(.01)
                    assert not pending.done()
                    release.set()
                    first = await pending
                    assert first["ok"] and first["takeoverVersion"] == 1
                    assert (await rpc(ws, "event.push", type=EVENT, payload=report))["seq"] == first["seq"]
                finally:
                    release.set()
                    await ws.close()
        finally:
            release.set()
            service.should_exit = True
            await task
