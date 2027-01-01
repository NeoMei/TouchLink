"""Real Uvicorn, PostgreSQL, device-code consent, and two authenticated WS peers."""
import asyncio
from contextlib import asynccontextmanager
from datetime import datetime, timedelta
import hashlib
import json

import httpx
import pytest
import websockets
from sqlalchemy import func, select, update

from app.config import settings
from app.db.models import (
    LoginVerification, ServiceSubscription, WeChatCsChannelGrant, WeChatCsOutboundMessage, utcnow,
)
from app.db.session import DatabaseManager
from test_wechat_device_assignment import (
    _create_cs_instance, _create_device, _grant_superbots, _login_user, _reset_pg_tables,
    isolated_pg_url, live_pg_server,
)

BASE = "/api/v1/services/wechat-cs/superbots"
CANDIDATES = BASE + "/login-candidates"
CHECKS = BASE + "/login-verifications"
CAP = "wechat_login_verification_v1"
COMMAND = "wechat.loginVerification"
ACCOUNT = "wx_target_017"


async def receive(ws):
    return json.loads(await asyncio.wait_for(ws.recv(), timeout=3))


async def rpc(ws, method, **params):
    await ws.send(json.dumps({"jsonrpc": "2.0", "id": method, "method": method, "params": params}))
    reply = await receive(ws)
    assert reply["id"] == method, reply
    return reply["result"]


async def connect(server, device, token, *, legacy=False, unlocked=True):
    ws = await websockets.connect(
        server["ws_url"] + "?device_id=" + device, additional_headers={"Authorization": "Bearer " + token},
    )
    caps = ["a11y"] if legacy else ["a11y", CAP]
    await rpc(ws, "device.register", device_id=device, device_type="phone", android_api=34,
              supported_methods=[] if legacy else [COMMAND], capabilities=caps, protocol_version="1.1")
    await rpc(ws, "device.heartbeat", capabilities=caps, a11y_enabled=True, wechat_unlocked=unlocked)
    return ws


@asynccontextmanager
async def setup(server, *, legacy=False, unlocked=True, slot="primary"):
    db = DatabaseManager(server["pg_url"])
    try:
        await _reset_pg_tables(db)
        async with httpx.AsyncClient(base_url=server["base_url"], trust_env=False) as client:
            user, uid = await _login_user(client, "owner")
            token = await _create_device(db, "target", owner_user_id=uid)
            sub = await _create_cs_instance(client, user, wechat_id=ACCOUNT, wechat_clone_slot=slot,
                                            bound_device_id="target")
            auth = {"Authorization": "Bearer " + await _grant_superbots(client, user, sub["id"])}
            ws = await connect(server, "target", token, legacy=legacy, unlocked=unlocked)
            try:
                yield client, auth, ws, user, db, sub["id"], token
            finally:
                await ws.close()
    finally:
        await db.close()


def login(item):
    return {"candidateId": item["candidateId"], "inventoryRev": item["inventoryRev"],
            "agentId": "agent_a", "agentRev": 1, "expectedGrantRev": 0, "purpose": "bind"}


async def candidate(client, auth):
    response = await client.get(CANDIDATES, headers=auth)
    assert response.status_code == 200, response.text
    assert response.headers["cache-control"] == "no-store"
    assert ACCOUNT not in response.text
    body = response.json()
    item, = body["items"]
    assert body["viewRev"] == item["inventoryRev"]
    return item


async def start(client, auth, ws, key):
    item = await candidate(client, auth)
    assert item["capabilities"] == ["verify"] and not item["blockers"]
    res = await client.post(CHECKS, headers={**auth, "Idempotency-Key": key}, json=login(item))
    assert res.status_code == 202, res.text
    frame = await receive(ws)
    assert frame["method"] == COMMAND and frame["params"]["kind"] == "verify"
    assert ACCOUNT not in json.dumps(frame)
    return CHECKS + "/" + res.json()["verificationId"], frame["params"]


async def respond_recheck(ws, frame, account=ACCOUNT):
    params = frame["params"]
    assert frame["method"] == COMMAND and params["kind"] == "recheck"
    assert "expectedDigest" not in params
    await ws.send(json.dumps({"jsonrpc": "2.0", "id": frame["id"], "result": {
        "verificationId": params["verificationId"], "observedDigest": proof(params, account),
    }}))


async def report(ws, cmd, seq, event, **extra):
    params = {k: cmd[k] for k in (
        "verificationId", "candidateId", "inventoryRev", "deviceRef", "instanceRef", "epoch", "authRev",
    )}
    params.update(extra)
    return await rpc(ws, COMMAND + "Event", seq=seq, event=event, **params)


def proof(cmd, account=ACCOUNT):
    return hashlib.sha256(f"proof:{cmd['challenge']}:{account}".encode()).hexdigest()


@pytest.fixture
def enabled(monkeypatch):
    monkeypatch.setattr(settings, "superbots_login_verification", True)


async def test_two_phones_and_grants_real_protocol(live_pg_server, monkeypatch):
    async with setup(live_pg_server) as (c, auth, ws, user, db, _, _token):
        assert (await c.get(CANDIDATES, headers=auth)).status_code == 404
        monkeypatch.setattr(settings, "superbots_login_verification", True)
        await rpc(ws, "device.heartbeat", capabilities=["a11y", CAP], a11y_enabled=True, wechat_unlocked=True)
        assert (await c.get(CANDIDATES, headers=user)).status_code == 401
        assert (await c.get(CANDIDATES, headers={"Authorization": "Bearer tl_mcp_demo"})).status_code == 401
        other_user, other_uid = await _login_user(c, "other")
        other_token = await _create_device(db, "other", owner_user_id=other_uid)
        other_sub = await _create_cs_instance(c, other_user, wechat_id="wx_other_017", bound_device_id="other")
        other_auth = {"Authorization": "Bearer " + await _grant_superbots(c, other_user, other_sub["id"])}
        other_ws = await connect(live_pg_server, "other", other_token)
        try:
            item = await candidate(c, auth)
            assert item["maskedIdentity"] == "w***17"
            assert item["deviceRef"] != (await candidate(c, other_auth))["deviceRef"]
            assert "accountId" not in item
            body = login(item)
            headers = {**auth, "Idempotency-Key": "start1"}
            assert (await c.post(CHECKS, json=body, headers=auth)).status_code == 422
            assert (await c.post(CHECKS, json={**body, "purpose": "rebind"}, headers=headers)).status_code == 422
            assert (await c.post(CHECKS, json=body, headers={**other_auth, "Idempotency-Key": "s"})).status_code == 409
            r1, r2 = await asyncio.gather(*(c.post(CHECKS, json=body, headers=headers) for _ in range(2)))
            assert r1.status_code == r2.status_code == 202, (r1.text, r2.text)
            assert r1.json() == r2.json()
            ticket = r1.json()
            path = CHECKS + "/" + ticket["verificationId"]
            assert 110 < (datetime.fromisoformat(ticket["expiresAt"]) - utcnow()).total_seconds() <= 120
            assert (await c.get(path, headers=other_auth)).status_code == 404
            assert (await c.post(CHECKS, headers=headers, json={**body, "agentId": "other"})).status_code == 409
            assert (await c.post(CHECKS, headers={**auth, "Idempotency-Key": "busy"}, json=body)).status_code == 409
            frame = await receive(ws)
            assert frame["method"] == COMMAND
            cmd = frame["params"]
            assert cmd["deviceId"] == "target" and cmd["slot"] == "primary"
            assert cmd["expectedDigest"] == hashlib.sha256(f"match:{cmd['challenge']}:{ACCOUNT}".encode()).hexdigest()
            # Ping fences all earlier WS writes. No command can be hiding on the second socket.
            assert (await rpc(other_ws, "device.ping"))["ok"]
            assert (await rpc(ws, "device.ping"))["ok"]
            assert not (await report(other_ws, cmd, 1, "acknowledged"))["accepted"]
            assert not (await report(ws, cmd, 1, "confirmed", observedDigest=proof(cmd)))["accepted"]
            for bad in ({"authRev": 999}, {"epoch": 999}, {"instanceRef": "clone"}, {"deviceRef": "wrong"}):
                assert not (await report(ws, cmd, 1, "acknowledged", **bad))["accepted"]
            assert (await report(ws, cmd, 1, "acknowledged"))["accepted"]
            assert (await report(ws, cmd, 1, "acknowledged"))["seq"] == 1
            assert (await report(ws, cmd, 2, "returning"))["accepted"]
            returning = (await c.get(path, headers=auth)).json()
            assert returning["seq"] == 2 and "proofRef" not in returning
            assert (await report(ws, cmd, 3, "confirmed", observedDigest=proof(cmd)))["accepted"]
            read = asyncio.create_task(c.get(path, headers=auth))
            await respond_recheck(ws, await receive(ws))
            passed = (await read).json()
            assert passed["state"] == "confirmed" and passed["proofRef"] and passed["subjectRef"]
            assert passed["expiresAt"] == ticket["expiresAt"] and ACCOUNT not in json.dumps(passed)
            assert (await report(ws, cmd, 4, "invalidated", reason="IDENTITY_CHANGED"))["accepted"]
            stale = (await c.get(path, headers=auth)).json()
            assert stale["state"] == "rejected" and "proofRef" not in stale
            assert (await candidate(c, auth))["inventoryRev"] > item["inventoryRev"]
            assert (await c.post(CHECKS, headers={**auth, "Idempotency-Key": "stale"}, json=body)).status_code == 409
            async with db.session_factory() as session:
                assert not await session.scalar(select(func.count()).select_from(WeChatCsOutboundMessage))
                assert await session.scalar(select(func.count()).select_from(WeChatCsChannelGrant)) == 2
        finally:
            await other_ws.close()


async def test_terminal_races_and_expiry(live_pg_server, enabled):
    async with setup(live_pg_server) as (c, auth, ws, _, db, _sub, _token):
        path, cmd = await start(c, auth, ws, "one")
        assert (await report(ws, cmd, 1, "rejected", reason="USER_REJECTED"))["accepted"]
        assert (await c.get(path, headers=auth)).json()["reason"] == "USER_REJECTED"
        path, cmd = await start(c, auth, ws, "two")
        await report(ws, cmd, 1, "acknowledged")
        await report(ws, cmd, 2, "returning")
        await report(ws, cmd, 3, "confirmed", observedDigest=proof(cmd, "wx_another_017"))
        assert (await c.get(path, headers=auth)).json()["reason"] == "IDENTITY_CHANGED"
        path, cmd = await start(c, auth, ws, "race")
        await report(ws, cmd, 1, "acknowledged")
        await report(ws, cmd, 2, "returning")
        headers = {**auth, "Idempotency-Key": "cancel"}
        # Cancel can race a final proof in either order on this socket.
        await ws.send(json.dumps({"id": "confirm", "method": COMMAND + "Event", "params": {
            **{k: cmd[k] for k in ("verificationId", "candidateId", "inventoryRev", "deviceRef",
                                   "instanceRef", "epoch", "authRev")},
            "event": "confirmed", "seq": 3, "observedDigest": proof(cmd),
        }}))
        cancelled = await c.post(path + "/cancel", headers=headers)
        assert cancelled.json()["state"] == "cancelled"
        frames = [await receive(ws), await receive(ws)]
        assert sum(f.get("params", {}).get("kind") == "cancel" for f in frames) == 1
        assert (await c.post(path + "/cancel", headers=headers)).json() == cancelled.json()
        assert not (await report(ws, cmd, 3, "confirmed", observedDigest=proof(cmd)))["accepted"]
        assert "proofRef" not in (await c.get(path, headers=auth)).json()
        path, cmd = await start(c, auth, ws, "expires")
        await report(ws, cmd, 1, "acknowledged")
        await report(ws, cmd, 2, "returning")
        async with db.session_factory.begin() as session:
            await session.execute(update(LoginVerification).where(LoginVerification.id == cmd["verificationId"])
                                  .values(expires_at=utcnow() - timedelta(seconds=1)))
        assert not (await report(ws, cmd, 3, "confirmed", observedDigest=proof(cmd)))["accepted"]
        assert (await c.get(path, headers=auth)).json()["state"] == "expired"


@pytest.mark.parametrize("options,blocker", [
    ({"legacy": True}, "UNSUPPORTED"), ({"unlocked": False}, "LOCKED"), ({"slot": "clone"}, "INSTANCE_UNSUPPORTED"),
])
async def test_fail_closed(live_pg_server, enabled, options, blocker):
    async with setup(live_pg_server, **options) as (c, auth, ws, *_):
        item = await candidate(c, auth)
        assert item["capabilities"] == [] and blocker in item["blockers"]
        res = await c.post(CHECKS, headers={**auth, "Idempotency-Key": "blocked"}, json=login(item))
        assert res.status_code == 409
        assert (await rpc(ws, "device.ping"))["ok"]


async def test_reconnect_rotation_and_revocation(live_pg_server, enabled):
    async with setup(live_pg_server) as (c, auth, ws, _, db, sub, token):
        path, cmd = await start(c, auth, ws, "reconnect")
        await ws.close()
        assert "OFFLINE" in (await candidate(c, auth))["blockers"]
        replacement = await connect(live_pg_server, "target", token)
        try:
            assert not (await report(replacement, cmd, 1, "acknowledged"))["accepted"]
            assert (await c.get(path, headers=auth)).json()["state"] == "rejected"
            path, cmd = await start(c, auth, replacement, "rotate")
            await report(replacement, cmd, 1, "acknowledged")
            await report(replacement, cmd, 2, "returning")
            async with db.session_factory.begin() as session:
                await session.execute(update(ServiceSubscription).where(ServiceSubscription.id == sub)
                                      .values(binding_version=2, wechat_id="wx_rotated_017"))
            assert not (await report(replacement, cmd, 3, "confirmed", observedDigest=proof(cmd)))["accepted"]
            assert (await c.get(path, headers=auth)).status_code == 403
            async with db.session_factory.begin() as session:
                await session.execute(update(WeChatCsChannelGrant).where(WeChatCsChannelGrant.subscription_id == sub)
                                      .values(revoked_at=utcnow()))
            assert (await c.get(path, headers=auth)).status_code == 401
            await replacement.send(json.dumps({
                "id": "hb", "method": "device.heartbeat", "params": {
                    "capabilities": ["a11y", CAP], "a11y_enabled": True, "wechat_unlocked": True,
                },
            }))
            cancel = (await receive(replacement))["params"]
            assert cancel["kind"] == "cancel" and cancel["verificationId"] == cmd["verificationId"]
            assert (await receive(replacement))["id"] == "hb"
        finally:
            await replacement.close()


@pytest.mark.parametrize("action,terminal", [
    ("cancel", "cancelled"), ("switch", "rejected"), ("expire", "expired"),
])
async def test_unconsumed_confirmation_cannot_outlive_identity(live_pg_server, enabled, action, terminal):
    async with setup(live_pg_server) as (c, auth, ws, _, db, _sub, _token):
        path, cmd = await start(c, auth, ws, "first")
        await report(ws, cmd, 1, "acknowledged")
        await report(ws, cmd, 2, "returning")
        assert (await report(ws, cmd, 3, "confirmed", observedDigest=proof(cmd)))["state"] == "confirmed"
        pending = asyncio.create_task(c.get(path, headers=auth))
        frame = await receive(ws)
        if action == "cancel":
            assert (await c.post(path + "/cancel", headers={**auth, "Idempotency-Key": "cancel"})).json()["state"] == terminal
            assert (await receive(ws))["params"]["kind"] == "cancel"
        elif action == "expire":
            async with db.session_factory.begin() as session:
                await session.execute(update(LoginVerification).where(LoginVerification.id == cmd["verificationId"])
                                      .values(expires_at=utcnow() - timedelta(seconds=1)))
        await respond_recheck(ws, frame, "wx_changed_017" if action == "switch" else ACCOUNT)
        result = (await pending).json()
        assert result["state"] == terminal
        assert "proofRef" not in result and "subjectRef" not in result
        assert (await c.get(path, headers=auth)).json() == result


async def test_compiled_android_protocol(live_pg_server, enabled):
    """Optional cross-runtime run, using the debug unit-test classpath (see README)."""
    import os

    classpath = os.getenv("TOUCHLINK_LOGIN_JVM_CLASSPATH")
    if not classpath:
        pytest.skip("Set TOUCHLINK_LOGIN_JVM_CLASSPATH for the compiled Android peer")
    async with setup(live_pg_server) as (c, auth, ws, *_):
        path, cmd = await start(c, auth, ws, "kotlin")
        phone = await asyncio.create_subprocess_exec(
            os.path.join(os.environ["JAVA_HOME"], "bin", "java"), "-cp", classpath,
            "com.touchlink.android.wechat.LoginVerificationTest",
            stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
        )
        try:
            phone.stdin.write((json.dumps(cmd) + "\n").encode())
            for seq in range(1, 4):
                frame = json.loads(await asyncio.wait_for(phone.stdout.readline(), 5))
                assert ACCOUNT not in json.dumps(frame)
                await ws.send(json.dumps({**frame, "id": str(seq)}))
                answer = await receive(ws)
                assert answer["result"]["accepted"] and answer["result"]["seq"] == seq
            pending = asyncio.create_task(c.get(path, headers=auth))
            rpc_frame = await receive(ws)
            phone.stdin.write((json.dumps(rpc_frame["params"]) + "\n").encode())
            answer = json.loads(await asyncio.wait_for(phone.stdout.readline(), 3))
            await ws.send(json.dumps({"jsonrpc": "2.0", "id": rpc_frame["id"], "result": answer}))
            readback = (await pending).json()
            assert readback["state"] == "confirmed" and readback["proofRef"]
            assert await asyncio.wait_for(phone.wait(), 3) == 0
        finally:
            if phone.returncode is None:
                phone.kill()
                await phone.wait()


@pytest.mark.parametrize("mutation", ["transfer", "rotate", "shared"])
async def test_device_boundary_rechecked_on_every_read(live_pg_server, enabled, mutation):
    from app.db.models import Device

    async with setup(live_pg_server) as (c, auth, ws, _, db, _sub, _token):
        path, cmd = await start(c, auth, ws, "check")
        await report(ws, cmd, 1, "acknowledged")
        await report(ws, cmd, 2, "returning")
        async with db.session_factory.begin() as session:
            dev = await session.get(Device, "target")
            if mutation == "transfer":
                dev.owner_user_id = "different-owner"
            elif mutation == "rotate":
                dev.token_hash = hashlib.sha256(b"rotated").hexdigest()
            else:
                dev.pool_name = "public"
        assert not (await report(ws, cmd, 3, "confirmed", observedDigest=proof(cmd)))["accepted"]
        result = await c.get(path, headers=auth)
        if mutation == "rotate":
            assert result.json()["state"] == "rejected"
        else:
            assert result.status_code == 403
        assert "proofRef" not in result.json()


async def test_missing_fresh_proof_is_terminal(live_pg_server, enabled):
    async with setup(live_pg_server) as (c, auth, ws, *_):
        path, cmd = await start(c, auth, ws, "missing")
        await report(ws, cmd, 1, "acknowledged")
        await report(ws, cmd, 2, "returning")
        await report(ws, cmd, 3, "confirmed", observedDigest=proof(cmd))
        pending = asyncio.create_task(c.get(path, headers=auth))
        frame = await receive(ws)
        # A recorded original proof cannot answer a new challenge.
        await ws.send(json.dumps({"id": frame["id"], "result": {
            "verificationId": cmd["verificationId"], "observedDigest": proof(cmd),
        }}))
        result = (await pending).json()
        assert result["state"] == "rejected" and "proofRef" not in result
        assert (await c.get(path, headers=auth)).json() == result
