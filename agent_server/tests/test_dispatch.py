"""Loopback only: isolated PostgreSQL, Uvicorn, device consent and authenticated WS."""
import asyncio
import base64
from contextlib import asynccontextmanager
from datetime import timedelta
import hashlib
import hmac
import json
import os
import secrets
import sys
import time
from uuid import uuid4

import httpx
import pytest
import websockets
from sqlalchemy import select, update

import test_login_verification as login
from app.api.v1.superbots_events import options
from app.services.superbots_events import _ref
from app.config import settings
from app.core.security import hash_secret
from app.db.models import (
    DispatchReceipt, ServiceSubscription, WeChatCsChannelGrant, WeChatCsCustomer, WeChatCsOutboundMessage, utcnow,
)
from app.db.session import DatabaseManager
from test_wechat_device_assignment import (
    _create_cs_instance, _create_device, _grant_superbots, _login_user, _reset_pg_tables,
    isolated_pg_url, live_pg_server,
)

ROOT = "/api/v1/services/wechat-cs/superbots/deliveries"
LEGACY = "/api/v1/services/wechat-cs/channel/messages/send"
LOGIN = "wxid_dispatch_main"
STABLE = "wxid_dispatch_customer"
SECRET = secrets.token_hex(32)
CAPS = ["a11y", "wechat_in_app_account_check", "wechat_clone_isolation", "wechat_contact_profile_verify",
        "wechat_stable_contact_id", "wechat_dispatch_v1", "wechat_login_verification_v1"]


async def receive(ws):
    return json.loads(await asyncio.wait_for(ws.recv(), timeout=5))


async def rpc(ws, method, **params):
    await ws.send(json.dumps(dict(jsonrpc="2.0", id=method, method=method, params=params)))
    res = await receive(ws)
    assert res["id"] == method, res
    return res["result"]


async def answer(ws, frame, result):
    await ws.send(json.dumps(dict(jsonrpc="2.0", id=frame["id"], result=result)))


async def connect(server, token, *, device="phone", caps=CAPS):
    ws = await websockets.connect(server["ws_url"] + "?device_id=" + device,
                                  additional_headers={"Authorization": "Bearer " + token})
    await rpc(ws, "device.register", device_id=device, device_type="phone", android_api=34,
              supported_methods=["wechat.loginVerification", "wechat.dispatchText", "wechat.dispatchAttachment", "wechat.dispatchLookup"],
              capabilities=caps, protocol_version="1.1")
    await rpc(ws, "device.heartbeat", capabilities=caps, a11y_enabled=True, wechat_unlocked=True, screen_on=True)
    return ws


async def contact(ws):
    result = await rpc(ws, "event.push", type="WECHAT_CONTACT_VERIFIED", payload={
        "role": "customer", "clone_slot": "primary", "wechat_clone_slot": "primary", "android_user_id": 0,
        "is_clone": False, "verified_wechat_id": LOGIN, "stable_contact_id": STABLE,
        "stable_contact_id_verified": True, "contact_display_name": "测试客户", "source_proof": "a11y_contact_profile",
        "identity_confidence": "verified_device", "dedupe_key": uuid4().hex,
    })
    assert result["ok"], result
    return result


def new_part(base, part=0, *, media=False):
    cmd = {**base, "delivery": {**base["delivery"], "snapshotRef": uuid4().hex},
           "part": part, "requestId": uuid4().hex, "challengeRef": str(uuid4()), "sendId": uuid4().hex}
    if media:
        cmd.pop("text", None)
        raw = b"isolated test file"
        cmd["attachment"] = dict(sha256=hashlib.sha256(raw).hexdigest(), name="sample.txt", original=False,
                                 data=base64.b64encode(raw).decode())
        cmd["assetId"] = uuid4().hex
        snapshot = json.dumps(dict(assetId=cmd["assetId"], label="[文件] sample.txt", original=False,
                                   sha256=cmd["attachment"]["sha256"]), ensure_ascii=False, separators=(",", ":"))
    else:
        snapshot = cmd["text"] = "隔离核对 " + uuid4().hex
    cmd["delivery"]["snapshotDigest"] = hash_secret(snapshot)
    return cmd


def command(sid, binding):
    return new_part(dict(tenantId="team", accountId="app", deviceId="phone", subscriptionId=sid,
                         partCount=1, bindingVersion=binding, takeoverVersion=0, lastInboundSeq=0,
                         customerRef="stable:" + STABLE, delivery=dict(
                             operationId=str(uuid4()), executionEpoch=4, instanceRef="primary", epoch=2,
                             authRev=binding, action="wechat.direct", targetRef="target",
                             expiresAt=(utcnow() + timedelta(minutes=5)).isoformat())))


async def bind(c, auth, ws, cmd):
    path, request = await login.start(c, auth, ws, uuid4().hex)
    for seq, event in enumerate(["acknowledged", "returning", "confirmed"], 1):
        extra = dict(observedDigest=login.proof(request, LOGIN)) if seq == 3 else {}
        assert (await login.report(ws, request, seq, event, **extra))["accepted"]
    result = asyncio.create_task(c.get(path, headers=auth))
    await login.respond_recheck(ws, await receive(ws), LOGIN)
    verified = (await result).json()
    proof = {k: verified[k] for k in ("verificationId", "proofRef")}
    stream = await c.post(ROOT.rsplit("/", 1)[0] + "/event-streams/open", headers=auth, json=proof)
    assert stream.status_code == 200, stream.text
    source = stream.json()
    # The SB binding is committed. Close the visible B06 prompt before touching a chat.
    close = await c.post(path + "/cancel", headers={**auth, "Idempotency-Key": uuid4().hex})
    assert close.json()["state"] == "cancelled"
    assert (await receive(ws))["params"]["kind"] == "cancel"
    identity = json.dumps([cmd["tenantId"], "wechat", source["accountId"]], separators=(",", ":"))
    cmd.update(accountId="app_" + hash_secret(identity), deviceId=source["deviceRef"])
    cmd["delivery"].update(instanceRef=source["instanceRef"], targetRef=_ref("contact", source["accountId"], STABLE),
                           epoch=source["epoch"], authRev=source["authRev"])


def successor(cmd):
    new = new_part(cmd)
    new["delivery"]["operationId"] = str(uuid4())
    return new


@asynccontextmanager
async def setup(server, monkeypatch):
    monkeypatch.setattr(settings, "superbots_login_verification", True)
    monkeypatch.setattr(options, "superbots_ordered_events", True)
    monkeypatch.setattr(settings, "superbots_dispatch_enabled", True)
    monkeypatch.setattr(settings, "superbots_dispatch_secret", SECRET)
    db = DatabaseManager(server["pg_url"])
    try:
        await _reset_pg_tables(db)
        async with httpx.AsyncClient(base_url=server["base_url"], trust_env=False, timeout=10) as client:
            user, uid = await _login_user(client, "dispatch_owner")
            token = await _create_device(db, "phone", owner_user_id=uid)
            sid = (await _create_cs_instance(client, user, wechat_id=LOGIN, bound_device_id="phone"))["id"]
            auth = {"Authorization": "Bearer " + await _grant_superbots(client, user, sid)}
            ws = await connect(server, token)
            try:
                binding = (await contact(ws))["binding_version"]
                async with db.session_factory.begin() as session:
                    sub = await session.get(ServiceSubscription, sid)
                    sub.needs_unread_reconcile = False
                    cust = await session.scalar(select(WeChatCsCustomer).where(WeChatCsCustomer.subscription_id == sid))
                    if not cust:
                        session.add(WeChatCsCustomer(subscription_id=sid, user_id=uid, customer_name="测试客户",
                                    customer_key="wxid:" + STABLE, stable_contact_id=STABLE,
                                    stable_contact_verified=True, stable_contact_binding_version=binding))
                cmd = command(sid, binding)
                await bind(client, auth, ws, cmd)
                yield client, auth, ws, cmd, db, token
            finally:
                await ws.close()
    finally:
        await db.close()


def post(c, auth, cmd, *, secret=SECRET, ts=None):
    raw = json.dumps(cmd, ensure_ascii=False).encode()
    stamp = str(ts or int(time.time()))
    signed = "\n".join(("POST /deliveries", stamp, hash_secret(auth["Authorization"][7:]), hashlib.sha256(raw).hexdigest()))
    sig = hmac.new(secret.encode(), signed.encode(), hashlib.sha256).hexdigest()
    return c.post(ROOT, content=raw, headers={**auth, "X-SB-Timestamp": stamp, "X-SB-Signature": sig})


def path(cmd):
    return ROOT + "/" + cmd["delivery"]["operationId"] + "/" + str(cmd["part"])


def legacy(c, auth, cmd):
    return c.post(LEGACY, headers=auth, json=dict(client_request_id=cmd["requestId"], reply_text=cmd["text"],
                  subscription_id=cmd["subscriptionId"], customer_ref=cmd["customerRef"],
                  expected_binding_version=cmd["bindingVersion"], expected_takeover_version=0, expected_last_inbound_seq=0))


async def submit(c, auth, cmd, ws):
    pending = asyncio.create_task(post(c, auth, cmd))
    frame = asyncio.create_task(receive(ws))
    done, _ = await asyncio.wait([pending, frame], return_when=asyncio.FIRST_COMPLETED)
    if pending in done:
        frame.cancel()
        pytest.fail(pending.result().text)
    return pending, frame.result()


def observation(frame, **kw):
    params = frame["params"]
    d = params.get("dispatch", params)
    return {**dict(key=d["key"], context=d["context"], kind="observed", nativeRef=uuid4().hex), **kw}


async def test_observation_and_replay(live_pg_server, monkeypatch):
    async with setup(live_pg_server, monkeypatch) as (c, auth, ws, cmd, db, _):
        pending, frame = await submit(c, auth, cmd, ws)
        assert frame["method"] == "wechat.dispatchText"
        assert frame["params"]["target_text"] == cmd["text"]
        assert (await post(c, auth, cmd)).json()["proof"]["kind"] == "unknown"
        assert (await legacy(c, auth, cmd)).json()["error_code"] == "DISPATCH_LOOKUP_ONLY"
        receipt = observation(frame)
        await answer(ws, frame, {"receipt": receipt})
        response = await pending
        assert response.status_code == 200, response.text
        proof = response.json()["proof"]
        assert proof["kind"] == "observed" and proof["nativeRef"] == receipt["nativeRef"]
        assert proof["requestId"] == cmd["requestId"] and proof["sendId"] == cmd["sendId"]
        assert (await post(c, auth, cmd)).json()["proof"] == proof
        assert (await c.get(path(cmd), headers=auth)).json()["proof"] == proof
        assert (await post(c, auth, new_part(cmd))).status_code == 409
        async with db.session_factory() as session:
            outbound = (await session.scalars(select(WeChatCsOutboundMessage))).one()
            assert outbound.status == "ui_displayed" and not outbound.reply_text
            assert cmd["text"] not in str(outbound.verification_json) and STABLE not in response.text


async def test_authority_and_stale_guards(live_pg_server, monkeypatch):
    async with setup(live_pg_server, monkeypatch) as (c, auth, ws, cmd, db, _):
        monkeypatch.setattr(settings, "superbots_dispatch_enabled", False)
        assert (await post(c, auth, cmd)).status_code == 404
        monkeypatch.setattr(settings, "superbots_dispatch_enabled", True)
        assert (await c.post(ROOT, headers=auth, json=cmd)).status_code == 403
        assert (await post(c, auth, cmd, secret="wrong")).status_code == 403
        assert (await post(c, auth, cmd, ts=int(time.time())-100)).status_code == 403
        assert (await post(c, {"Authorization": "Bearer tl_sb_invalid"}, cmd)).status_code == 401
        invalid = await post(c, auth, {**cmd, "text": "private-invalid"})
        assert invalid.status_code == 422 and "private" not in invalid.text
        for field, value in dict(tenantId="other", accountId="other", deviceId="other", subscriptionId="other", bindingVersion=55,
                                 takeoverVersion=1, lastInboundSeq=1, customerRef="stable:other").items():
            assert (await post(c, auth, {**cmd, field: value})).status_code == 409
        for field, value in dict(targetRef="wrong", epoch=cmd["delivery"]["epoch"]+1, instanceRef="clone", authRev=55, expiresAt=(utcnow()-timedelta(seconds=1)).isoformat()).items():
            assert (await post(c, auth, {**cmd, "delivery": {**cmd["delivery"], field: value}})).status_code == 409
        async with db.session_factory.begin() as session:
            await session.execute(update(WeChatCsCustomer).values(human_takeover=True))
        assert (await post(c, auth, cmd)).status_code == 409
        async with db.session_factory.begin() as session:
            await session.execute(update(WeChatCsCustomer).values(human_takeover=False))
            assert not await session.scalar(select(DispatchReceipt.id))
        await rpc(ws, "device.heartbeat", capabilities=["a11y"], a11y_enabled=True, wechat_unlocked=True)
        assert (await post(c, auth, cmd)).status_code == 409


async def test_lost_result_and_late_conflict(live_pg_server, monkeypatch):
    async with setup(live_pg_server, monkeypatch) as (c, auth, ws, cmd, db, _):
        pending, frame = await submit(c, auth, cmd, ws)
        await answer(ws, frame, {"ok": True, "tap_send_ok": True, "receipt": observation(frame, context="stale")})
        unknown = (await pending).json()["proof"]
        assert unknown["kind"] == "unknown"
        assert (await legacy(c, auth, new_part(cmd))).json()["error_code"] == "UNVERIFIED_SEND_PENDING"
        assert (await post(c, auth, successor(cmd))).status_code == 409
        monkeypatch.setattr(settings, "superbots_dispatch_enabled", False)
        a = asyncio.create_task(c.get(path(cmd), headers=auth))
        one = await receive(ws)
        b = asyncio.create_task(c.get(path(cmd), headers=auth))
        two = await receive(ws)
        assert one["method"] == two["method"] == "wechat.dispatchLookup"
        assert set(one["params"]) == {"key", "context"}
        await answer(ws, one, observation(one))
        proof = (await a).json()["proof"]
        assert proof["kind"] == "observed" and proof["proofRef"] != unknown["proofRef"]
        await answer(ws, two, {**two["params"], "kind": "not_executed"})
        frozen = (await b).json()
        assert frozen["blocked"] and frozen["proof"] == proof
        assert frozen["conflictingProof"]["kind"] == "not_executed"
        assert "nativeRef" not in frozen["conflictingProof"]
        assert (await c.get(path(cmd), headers=auth)).json() == frozen
        assert (await legacy(c, auth, new_part(cmd))).json()["error_code"] == "UNVERIFIED_SEND_PENDING"
        async with db.session_factory.begin() as session:
            await session.execute(update(WeChatCsChannelGrant).values(revoked_at=utcnow()))
        assert (await c.get(path(cmd), headers=auth)).status_code == 403


async def test_partial_batch_does_not_advance(live_pg_server, monkeypatch):
    async with setup(live_pg_server, monkeypatch) as (c, auth, ws, cmd, db, _):
        cmd["partCount"] = 3
        second, third = new_part(cmd, 1, media=True), new_part(cmd, 2, media=True)
        assert (await post(c, auth, second)).status_code == 409
        pending, first = await submit(c, auth, cmd, ws)
        await answer(ws, first, {"receipt": observation(first)})
        assert (await pending).json()["proof"]["kind"] == "observed"
        assert (await legacy(c, auth, new_part(cmd))).json()["error_code"] == "UNVERIFIED_SEND_PENDING"
        changed = {**second, "attachment": {**second["attachment"], "name": "other.txt"}}
        assert (await post(c, auth, changed)).status_code == 422
        pending, chunk = await submit(c, auth, second, ws)
        p = chunk["params"]
        assert chunk["method"] == "wechat.dispatchAttachment" and p["phase"] == "chunk"
        await answer(ws, chunk, dict(ok=True, offset=len(base64.b64decode(p["data"])), transfer=p["transfer"]))
        prepare = await receive(ws)
        assert prepare["params"]["phase"] == "prepare"
        await answer(ws, prepare, dict(ok=True, transfer=p["transfer"], ticket=uuid4().hex, sha256=p["meta"]["sha256"]))
        commit = await receive(ws)
        assert commit["params"]["phase"] == "commit"
        await answer(ws, commit, dict(ok=True, transfer=p["transfer"], tap_send_ok=True))
        assert (await pending).json()["proof"]["kind"] == "unknown"
        assert (await post(c, auth, third)).status_code == 409
        assert (await post(c, auth, second)).json()["proof"]["kind"] == "unknown"
        assert (await post(c, auth, cmd)).json()["proof"]["kind"] == "observed"
        async with db.session_factory() as session:
            assert len((await session.scalars(select(DispatchReceipt))).all()) == 2


async def kotlin(frame, journal):
    cp = os.environ["TOUCHLINK_DISPATCH_JVM_CLASSPATH"]
    peer = await asyncio.create_subprocess_exec(
        os.path.join(os.environ["JAVA_HOME"], "bin", "java"), "-cp", cp,
        "com.touchlink.android.wechat.DispatchJournalTest", str(journal),
        stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
    )
    try:
        out, _ = await asyncio.wait_for(peer.communicate(json.dumps(frame).encode()), 8)
        assert not peer.returncode
        return json.loads(out)
    finally:
        if peer.returncode is None:
            peer.kill()
            await peer.wait()


@pytest.mark.skipif(not os.getenv("TOUCHLINK_DISPATCH_JVM_CLASSPATH"), reason="requires compiled Android debug classes")
async def test_kotlin_journal_after_disconnect(live_pg_server, monkeypatch, tmp_path):
    async with setup(live_pg_server, monkeypatch) as (c, auth, ws, cmd, db, token):
        cmd["partCount"] = 2
        pending, frame = await submit(c, auth, cmd, ws)
        receipt = (await kotlin(frame, tmp_path))["receipt"]
        assert receipt["kind"] == "observed"
        await ws.close()
        assert (await pending).json()["proof"]["kind"] == "unknown"
        ws2 = await connect(live_pg_server, token)
        try:
            lookup = asyncio.create_task(c.get(path(cmd), headers=auth))
            read = await receive(ws2)
            assert read["method"] == "wechat.dispatchLookup"
            original = await kotlin(read, tmp_path)
            assert original == receipt
            await answer(ws2, read, original)
            assert (await lookup).json()["proof"]["nativeRef"] == receipt["nativeRef"]
            await contact(ws2)
            media = new_part(cmd, 1, media=True)
            # The old batch remains bound to the old WS epoch even after unread reconciliation.
            blocked = await post(c, auth, media)
            assert blocked.status_code == 409 and blocked.json()["detail"] == "STALE_INVENTORY"
            async with db.session_factory.begin() as session:
                sub = await session.get(ServiceSubscription, cmd["subscriptionId"])
                assert sub.needs_unread_reconcile
                sub.needs_unread_reconcile = False
            assert (await post(c, auth, media)).status_code == 409
            media = new_part(successor(cmd), 0, media=True)
            media["partCount"] = 1
            await bind(c, auth, ws2, media)
            # The prior operation is partial. Its reservation must lapse before a fresh batch.
            assert (await post(c, auth, media)).json()["detail"] == "UNVERIFIED_SEND_PENDING"
            async with db.session_factory.begin() as session:
                await session.execute(update(DispatchReceipt).values(hold_until=utcnow()-timedelta(seconds=2)))
            pending, frame = await submit(c, auth, media, ws2)
            for phase in ("chunk", "prepare", "commit"):
                if phase != "chunk":
                    frame = await receive(ws2)
                assert frame["params"]["phase"] == phase
                result = await kotlin(frame, tmp_path)
                await answer(ws2, frame, result)
            assert (await pending).json()["proof"]["kind"] == "observed"
            for file in tmp_path.iterdir():
                assert STABLE not in file.read_text() and cmd["text"] not in file.read_text()
        finally:
            await ws2.close()


@asynccontextmanager
async def second_process(server):
    from test_wechat_device_assignment import _free_port
    port = _free_port()
    base = f"http://127.0.0.1:{port}"
    proc = await asyncio.create_subprocess_exec(
        sys.executable, "-B", "-c",
        "import os,uvicorn; from app.main import create_app; "
        "app=create_app(redis_url='',bootstrap_demo=False,start_background_loops=False); "
        "uvicorn.run(app,host='127.0.0.1',port=int(os.environ['TEST_PORT']),log_level='error')",
        env={**os.environ, "TEST_PORT": str(port), "DATABASE_URL": server["pg_url"],
             "SUPERBOTS_LOGIN_VERIFICATION": "true", "SUPERBOTS_ORDERED_EVENTS": "true",
             "SUPERBOTS_DISPATCH_ENABLED": "true", "SUPERBOTS_DISPATCH_SECRET": SECRET},
    )
    try:
        async with httpx.AsyncClient(base_url=base, trust_env=False, timeout=10) as c:
            async with asyncio.timeout(12):
                while True:
                    try:
                        if (await c.get("/healthz")).status_code == 200:
                            break
                    except httpx.ConnectError:
                        pass
                    await asyncio.sleep(.05)
            yield c, {"ws_url": f"ws://127.0.0.1:{port}/ws/v1/device"}, proc
    finally:
        if proc.returncode is None:
            proc.terminate()
            await proc.wait()


async def test_two_processes_crash_after_claim(live_pg_server, monkeypatch):
    async with setup(live_pg_server, monkeypatch) as (c, auth, ws, cmd, db, token):
        async with second_process(live_pg_server) as (other, server, proc):
            async with await connect(server, token) as second:
                await contact(second)
                async with db.session_factory.begin() as session:
                    await session.execute(update(ServiceSubscription).values(needs_unread_reconcile=False))
                await bind(other, auth, second, cmd)
                pending, frame = await submit(other, auth, cmd, second)
                assert frame["method"] == "wechat.dispatchText"
                contenders = await asyncio.gather(post(c, auth, cmd), post(other, auth, cmd), legacy(c, auth, cmd))
                assert contenders[0].json() == contenders[1].json()
                assert contenders[0].json()["proof"]["kind"] == "unknown"
                assert contenders[2].json()["error_code"] == "DISPATCH_LOOKUP_ONLY"
                proc.kill()
                await proc.wait()
                with pytest.raises(httpx.TransportError):
                    await pending
        recovery = asyncio.create_task(c.get(path(cmd), headers=auth))
        query = await receive(ws)
        assert query["method"] == "wechat.dispatchLookup"
        assert query["params"]["context"] == frame["params"]["dispatch"]["context"]
        await answer(ws, query, {**query["params"], "kind": "not_executed"})
        proof = (await recovery).json()["proof"]
        assert proof["kind"] == "not_executed" and proof["basis"] == "non_execution"
        assert (await post(c, auth, cmd)).json()["proof"] == proof
        async with db.session_factory() as session:
            assert (await session.scalars(select(WeChatCsOutboundMessage))).one().status == "failed"


async def test_two_workers_one_rpc_and_native_reuse(live_pg_server, monkeypatch):
    async with setup(live_pg_server, monkeypatch) as (c, auth, ws, cmd, db, token):
        async with second_process(live_pg_server) as (other, server, _):
            async with await connect(server, token) as second:
                await contact(second)
                async with db.session_factory.begin() as session:
                    await session.execute(update(ServiceSubscription).values(needs_unread_reconcile=False))
                calls = [asyncio.create_task(post(client, auth, cmd)) for client in (c, other)]
                readers = {asyncio.create_task(receive(sock)): sock for sock in (ws, second)}
                done, waiting = await asyncio.wait(readers, return_when=asyncio.FIRST_COMPLETED)
                assert len(done) == 1
                first = done.pop()
                receipt = observation(first.result())
                await answer(readers[first], first.result(), {"receipt": receipt})
                results = await asyncio.gather(*calls)
                assert results[0].status_code == 200
                assert results[1].status_code in (200, 409)  # stale session can only read a persisted winner
                assert not any(task.done() for task in waiting)
                for task in waiting:
                    task.cancel()
                await asyncio.gather(*waiting, return_exceptions=True)
                assert (await c.get(path(cmd), headers=auth)).json()["proof"]["kind"] == "observed"
                new = successor(cmd)
                new["delivery"]["executionEpoch"] -= 1
                assert (await post(c, auth, new)).json()["detail"] == "STALE_EPOCH"
                new["delivery"]["executionEpoch"] += 1
                pending, frame = await submit(c, auth, new, ws)
                await answer(ws, frame, {"receipt": observation(frame, nativeRef=receipt["nativeRef"])})
                frozen = (await pending).json()
                assert frozen["blocked"] and frozen["proof"]["kind"] == "unknown"


@pytest.mark.skipif(not (os.getenv("SUPERBOTS_SOURCE") and os.getenv("TOUCHLINK_DISPATCH_JVM_CLASSPATH")),
                    reason="requires SuperBots checkout and Android debug classes")
@pytest.mark.parametrize("with_cutover", [False, True])
async def test_superbots_v14_worker_through_kotlin(live_pg_server, monkeypatch, tmp_path, with_cutover):
    import asyncpg
    from pathlib import Path

    async with setup(live_pg_server, monkeypatch) as (c, auth, ws, cmd, db, _):
        async with db.session_factory.begin() as session:
            await session.execute(update(WeChatCsCustomer).values(last_inbound_seq=1))
        if with_cutover:
            from test_superbots_cutover import auto, configure
            await configure(monkeypatch, ws, cmd, db)
            await auto(c, auth, cmd)
        pg = live_pg_server["pg_url"].replace("postgresql+asyncpg:", "postgresql:")
        assert "@127.0.0.1:" in pg and not os.getenv("TEST_POSTGRES_URL")
        admin = await asyncpg.connect(pg)
        name = "sb_" + uuid4().hex
        try:
            await admin.execute("CREATE DATABASE " + name)
            node = await asyncio.create_subprocess_exec(
                "node", str(Path(__file__).with_name("dispatch_peer.mjs")),
                stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
            )
            try:
                peer = asyncio.create_task(node.communicate(json.dumps(dict(
                    url=pg.rsplit("/", 1)[0] + "/" + name, route=live_pg_server["base_url"] + ROOT,
                    cmd=cmd, token=auth["Authorization"][7:], secret=SECRET,
                )).encode()))
                msg = asyncio.create_task(receive(ws))
                done, _ = await asyncio.wait([msg, peer], return_when=asyncio.FIRST_COMPLETED)
                if peer in done:
                    msg.cancel()
                    pytest.fail("worker stopped before delivery")
                frame = msg.result()
                assert frame["method"] == "wechat.dispatchText"
                await answer(ws, frame, await kotlin(frame, tmp_path))
                out, _ = await asyncio.wait_for(peer, 10)
                assert node.returncode == 0 and out.strip().endswith(b"verified")
            finally:
                if node.returncode is None:
                    node.kill()
                    await node.wait()
        finally:
            await admin.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)")
            await admin.close()


async def test_legacy_request_already_claimed(live_pg_server, monkeypatch):
    async with setup(live_pg_server, monkeypatch) as (c, auth, ws, cmd, db, _):
        async with db.session_factory.begin() as session:
            await session.execute(update(WeChatCsCustomer).values(human_takeover=True))
        rejected = (await legacy(c, auth, cmd)).json()
        assert rejected["error_code"] == "HUMAN_TAKEOVER"
        async with db.session_factory.begin() as session:
            await session.execute(update(WeChatCsCustomer).values(human_takeover=False))
        assert (await post(c, auth, cmd)).json()["detail"] == "REQUEST_ALREADY_CLAIMED"
        async with db.session_factory() as session:
            assert not await session.scalar(select(DispatchReceipt.id))


async def test_attachment_rechecks_before_commit(live_pg_server, monkeypatch):
    async with setup(live_pg_server, monkeypatch) as (c, auth, ws, cmd, db, _):
        media = new_part(cmd, media=True)
        pending, chunk = await submit(c, auth, media, ws)
        p = chunk["params"]
        await answer(ws, chunk, dict(ok=True, transfer=p["transfer"], offset=len(base64.b64decode(p["data"]))))
        prepare = await receive(ws)
        async with db.session_factory.begin() as session:
            await session.execute(update(WeChatCsCustomer).values(last_inbound_seq=2))
        await answer(ws, prepare, dict(ok=True, transfer=p["transfer"], ticket=uuid4().hex, sha256=p["meta"]["sha256"]))
        abort = await receive(ws)
        assert abort["params"]["phase"] == "abort"
        await answer(ws, abort, dict(ok=True, transfer=p["transfer"]))
        assert (await pending).json()["proof"]["kind"] == "unknown"
