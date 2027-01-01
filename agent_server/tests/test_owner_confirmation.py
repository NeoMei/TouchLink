"""Isolated TL SSO mapping, real channel consent, PG, WS and the production B06 reader."""
import asyncio
from contextlib import asynccontextmanager
from datetime import timedelta
import json
import os
import secrets

import pytest
from sqlalchemy import select, update

from app.config import settings
from app.core.security import hash_secret
from app.db.models import Device, LoginVerification, User, WeChatCsOutboundMessage, utcnow
from app.services.login_verification import OWNER_CAPABILITY
import test_login_verification as login
from test_wechat_device_assignment import isolated_pg_url, live_pg_server

BASE = login.BASE + "/owner-verifications"
UID = "fixture-same-principal"
CAPS = ["a11y", login.CAP, OWNER_CAPABILITY]


@asynccontextmanager
async def owner_fixture(server, patch):
    patch.setattr(settings, "superbots_login_verification", True)
    patch.setattr(settings, "superbots_owner_confirmation", True)
    async with login.setup(server) as (c, auth, ws, _, db, sub, token):
        async with db.session_factory.begin() as session:
            device = await session.get(Device, "target")
            owner = await session.get(User, device.owner_user_id)
            owner.unihub_user_id = UID
        await login.rpc(ws, "device.register", device_id="target", device_type="phone", android_api=34,
                        supported_methods=[login.COMMAND], capabilities=CAPS, protocol_version="1.1")
        await login.rpc(ws, "device.heartbeat", capabilities=CAPS, a11y_enabled=True, wechat_unlocked=True)
        # Establish the actual bound identity. This approval never counts as owner consent.
        path, cmd = await login.start(c, auth, ws, "initial")
        for i, event in enumerate(("acknowledged", "returning", "confirmed"), 1):
            extra = {"observedDigest": login.proof(cmd)} if i == 3 else {}
            assert (await login.report(ws, cmd, i, event, **extra))["accepted"]
        pending = asyncio.create_task(c.get(path, headers=auth))
        await login.respond_recheck(ws, await login.receive(ws))
        bound = (await pending).json()
        assert bound["state"] == "confirmed"
        await c.post(path + "/cancel", headers={**auth, "Idempotency-Key": "end_initial"})
        assert (await login.receive(ws))["params"]["kind"] == "cancel"
        yield c, auth, ws, db, sub, token, bound
        async with db.session_factory() as session:
            assert not await session.scalar(select(WeChatCsOutboundMessage.id))


def request(bound):
    rid = secrets.token_hex(16)
    subject = bound["subjectRef"]
    account = "app_" + hash_secret(json.dumps(["team", "wechat", subject], separators=(",", ":")))
    return {**{k: bound[k] for k in ("subjectRef", "deviceRef", "instanceRef", "epoch", "authRev")},
            "requestId": rid, "tenantId": "team", "accountId": account, "memberId": "owner",
            "checkRef": hash_secret("original"), "grantRev": 1, "expectedRev": 0,
            "principalRef": hash_secret("sb-owner-v1:" + rid + ":" + UID)}


def proof(cmd, account=login.ACCOUNT):
    return hash_secret(f"owner-proof:{cmd['ownerContext']}:{cmd['challenge']}:{account}")


async def start(c, auth, ws, body):
    headers = {**auth, "Idempotency-Key": body["requestId"]}
    first, second = await asyncio.gather(*(c.post(BASE, headers=headers, json=body) for _ in range(2)))
    assert first.status_code == second.status_code == 202
    assert first.json() == second.json()
    cmd = (await login.receive(ws))["params"]
    assert cmd["kind"] == "verifyOwner"
    assert cmd["ownerContext"] == hash_secret(json.dumps(body, sort_keys=True, separators=(",", ":")))
    assert UID not in json.dumps(cmd) and login.ACCOUNT not in json.dumps(cmd)
    assert (await login.rpc(ws, "device.ping"))["ok"]
    return BASE + "/" + cmd["verificationId"], cmd


async def consent(ws, cmd):
    context = {"ownerContext": cmd["ownerContext"]}
    assert not (await login.report(ws, cmd, 1, "acknowledged"))["accepted"]
    assert (await login.report(ws, cmd, 1, "acknowledged", **context))["accepted"]
    assert (await login.report(ws, cmd, 2, "returning", **context))["accepted"]
    assert not (await login.report(ws, cmd, 3, "confirmed", **context, observedDigest=proof(cmd)))["accepted"]
    assert (await login.report(ws, cmd, 3, "confirmed", **context, ownerConsent=True,
                               observedDigest=proof(cmd)))["accepted"]


async def test_requires_owner_session_and_purpose(live_pg_server, monkeypatch):
    async with owner_fixture(live_pg_server, monkeypatch) as (c, auth, ws, db, _, token, bound):
        body = request(bound)
        headers = {**auth, "Idempotency-Key": body["requestId"]}
        monkeypatch.setattr(settings, "superbots_owner_confirmation", False)
        assert (await c.post(BASE, headers=headers, json=body)).status_code == 404
        monkeypatch.setattr(settings, "superbots_owner_confirmation", True)
        assert (await c.get(BASE + "/" + bound["verificationId"], headers=auth)).status_code == 404
        for key in ("principalRef", "deviceRef", "subjectRef", "instanceRef", "authRev", "epoch"):
            changed = {**body, key: 99 if isinstance(body[key], int) else "0"*64}
            assert (await c.post(BASE, headers=headers, json=changed)).status_code == 409
        assert (await c.post(BASE, headers=headers, json={**body, "confirmed": True})).status_code == 422
        await login.rpc(ws, "device.heartbeat", capabilities=CAPS[:-1], a11y_enabled=True, wechat_unlocked=True)
        assert (await c.post(BASE, headers=headers, json=body)).status_code == 409
        await login.rpc(ws, "device.heartbeat", capabilities=CAPS, a11y_enabled=True, wechat_unlocked=True)
        path, cmd = await start(c, auth, ws, body)
        assert (await c.post(BASE, headers=headers, json={**body, "grantRev": 2})).status_code == 409
        assert (await c.get(login.CHECKS + "/" + cmd["verificationId"], headers=auth)).status_code == 404
        await consent(ws, cmd)
        for who in (login.ACCOUNT, "wrong"):
            pending = asyncio.create_task(c.get(path, headers=auth))
            frame = await login.receive(ws)
            assert frame["params"]["ownerContext"] == cmd["ownerContext"]
            await ws.send(json.dumps({"jsonrpc": "2.0", "id": frame["id"], "result": {
                "verificationId": cmd["verificationId"], "observedDigest": proof(frame["params"], who)}}))
            view = (await pending).json()
            if who == login.ACCOUNT:
                assert view["state"] == "confirmed" and view["proofRef"] != bound["proofRef"]
            else:
                assert view["state"] == "rejected" and "proofRef" not in view


@pytest.mark.parametrize("action", ["cancel", "expire", "switch", "disconnect", "withdraw", "revoke", "rotate"])
async def test_confirmed_still_needs_live_original(live_pg_server, monkeypatch, action):
    async with owner_fixture(live_pg_server, monkeypatch) as (c, auth, ws, db, _, token, bound):
        path, cmd = await start(c, auth, ws, request(bound))
        await consent(ws, cmd)
        if action == "cancel":
            pending = asyncio.create_task(c.get(path, headers=auth))
            frame = await login.receive(ws)
            assert (await c.post(path + "/cancel", headers={**auth, "Idempotency-Key": "stop"})).is_success
            assert (await login.receive(ws))["params"]["kind"] == "cancel"
            await ws.send(json.dumps({"jsonrpc": "2.0", "id": frame["id"], "result": {
                "verificationId": cmd["verificationId"], "observedDigest": proof(frame["params"])}}))
            assert (await pending).json()["state"] == "cancelled"
        elif action == "expire":
            async with db.session_factory.begin() as session:
                await session.execute(update(LoginVerification).values(expires_at=utcnow()-timedelta(seconds=1)))
        elif action == "switch":
            async with db.session_factory.begin() as session:
                await session.execute(update(User).where(User.unihub_user_id == UID).values(unihub_user_id="changed"))
        elif action == "revoke":
            async with db.session_factory.begin() as session:
                await session.execute(update(login.WeChatCsChannelGrant).values(revoked_at=utcnow()))
            assert (await c.get(path, headers=auth)).status_code == 401
            return
        elif action == "rotate":
            async with db.session_factory.begin() as session:
                await session.execute(update(Device).where(Device.id == "target").values(token_hash=hash_secret("rotated")))
        elif action == "withdraw":
            assert (await login.report(ws, cmd, 4, "invalidated", ownerContext=cmd["ownerContext"],
                                       reason="USER_REJECTED"))["accepted"]
        else:
            await ws.close()
        view = (await c.get(path, headers=auth)).json()
        assert view["state"] in ("cancelled", "expired", "rejected") and "proofRef" not in view
