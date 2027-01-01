"""Isolated PG + loopback HTTP/WS. No Android, external service, or device invocation."""
import asyncio
from copy import deepcopy
from dataclasses import replace
from datetime import timedelta
import hashlib
import hmac
import json
import os
from pathlib import Path
import threading
import time
from uuid import uuid4

import asyncpg
import httpx
import pytest
import uvicorn
from sqlalchemy import select, update

import test_dispatch as d
from app.api.v1.task_actions import task_router
from app.core.security import hash_secret
from app.db.models import WeChatCsCustomer, WeChatCsOutboundMessage, utcnow
from app.main import create_app
from app.services.dispatch import digest
from app.services.task_actions import Adapter, Observation, Permit, TaskOrder, TaskService
from app.services.task_wechat_followup import WechatFollowup
from test_wechat_device_assignment import _free_port, isolated_pg_url

ROOT = "/api/v1/services/wechat-cs/superbots/task-deliveries"


class Channel:
    def __init__(self):
        self.calls = []
        self.result = None
        self.lock_count = 0
        self.disabled = False
        self.permit = None

    async def lock(self, session, credential, tenant, account, target, action):
        self.lock_count += 1
        if not self.disabled and await self.read(session, credential, account):
            return self.permit

    async def read(self, session, credential, account):
        return credential == self.credential and self.permit.account == account

    async def perform(self, cmd, context):
        self.calls.append((cmd.delivery.operationId, context))
        return await self.lookup(cmd.delivery.operationId, context)

    async def lookup(self, operation, context):
        if self.result is not None:
            return Observation(operation, context, "observed", self.result, "1" * 32)


@pytest.fixture
def server(isolated_pg_url):
    assert not os.getenv("TEST_POSTGRES_URL") and "@127.0.0.1:" in isolated_pg_url
    port = _free_port()
    app = create_app(database_url=isolated_pg_url, redis_url="", bootstrap_demo=True, start_background_loops=False)
    channel = Channel()
    adapter = Adapter(WechatFollowup(), channel.lock, channel.read, channel.perform, channel.lookup, enabled=True)
    service = TaskService(app.state.db, app.state.ws_hub, (adapter,), enabled=True)
    app.include_router(task_router(service, d.SECRET.encode()), prefix=ROOT.rsplit("/", 1)[0])
    runner = uvicorn.Server(uvicorn.Config(app, host="127.0.0.1", port=port, log_level="warning"))
    thread = threading.Thread(target=runner.run, daemon=True)
    thread.start()
    try:
        for _ in range(200):
            if runner.started:
                break
            time.sleep(0.05)
        assert runner.started
        yield dict(base_url=f"http://127.0.0.1:{port}", ws_url=f"ws://127.0.0.1:{port}/ws/v1/device",
                   pg_url=isolated_pg_url, channel=channel, service=service)
    finally:
        runner.should_exit = True
        thread.join(5)


def configure(server, auth, original, text="隔离核对"):
    raw = deepcopy(original)
    dly = raw["delivery"]
    native = dly["targetRef"]
    target = "target_" + digest(["team", raw["accountId"], "legacy", str(dly["epoch"]), raw["customerRef"]])
    dly.update(action="wechat.followup", targetRef=target, snapshotDigest=hash_secret(text))
    manual = dict(action=dly["action"], accountId=raw["accountId"], epoch=dly["epoch"], authRev=dly["authRev"],
                  grantRev=1, agentRev=1, conversationId="thread", assignmentRev=1, consentRef="consent", body=text)
    cmd = {k: raw[k] for k in ("tenantId", "accountId", "deviceId", "delivery", "sendId", "challengeRef", "requestId", "part")}
    cmd.update(manual=manual, targetRev=1, subjectRef=native, approvalId=uuid4().hex, approvalDigest=digest("approved"))
    facts = dict(channel="wechat.private", instance="primary", verifiedFriend=True, owner="ai", optedOut=False,
                 handoff=False, conversationId="thread", assigned=True, assignmentRev=1, consentRef="consent",
                 consentAccountId=raw["accountId"], consentTargetRef=target, contactAllowed=True, canSend=True,
                 canReadOriginal=True, consentUntil=utcnow()+timedelta(hours=1), legacyAccountId="legacy",
                 customerRef=raw["customerRef"], takeoverVersion=0, lastInboundSeq=0,
                 bindingVersion=raw["bindingVersion"], subscriptionId=raw["subscriptionId"])
    channel = server["channel"]
    channel.credential = hash_secret(auth["Authorization"][7:])
    channel.permit = Permit("team", raw["accountId"], raw["deviceId"], dly["instanceRef"], dly["action"],
                            dly["epoch"], dly["authRev"], 1, 1, dly["executionEpoch"], target, 1, native,
                            utcnow()-timedelta(minutes=1), utcnow()+timedelta(hours=1), True, facts)
    channel.result = dict(channel="wechat.private", instance="primary", conversationId="thread",
                          senderObserved=True, recipientObserved=True, group=False, messageDigest=digest(text))
    return cmd


async def send(client, auth, cmd, *, secret=d.SECRET):
    method, route, body = ("GET", ROOT+"/"+cmd, b"") if isinstance(cmd, str) else ("POST", ROOT, json.dumps(cmd).encode())
    ts = str(int(time.time()))
    data = "\n".join((method+" "+route, ts, hash_secret(auth["Authorization"][7:]), hashlib.sha256(body).hexdigest()))
    signature = hmac.new(secret.encode(), data.encode(), hashlib.sha256).hexdigest()
    return await client.request(method, route, headers={**auth, "X-SB-Timestamp": ts, "X-SB-Signature": signature}, content=body)


async def test_primary_once_and_dual_evidence(server, monkeypatch):
    async with d.setup(server, monkeypatch) as (c, auth, _, original, db, _):
        cmd = configure(server, auth, original)
        service, channel = server["service"], server["channel"]
        service.enabled = False
        assert (await send(c, auth, cmd)).status_code == 404
        service.enabled = True
        assert (await send(c, auth, cmd, secret="wrong")).status_code == 403
        for patch in [dict(optedOut=True), dict(handoff=True), dict(consentRef="old"), dict(instance="clone"),
                      dict(consentUntil=utcnow()), dict(consentAccountId="different"), dict(assigned=False)]:
            old = channel.permit
            channel.permit = replace(old, facts={**old.facts, **patch})
            assert (await send(c, auth, cmd)).status_code == 409
            channel.permit = old
        assert not channel.calls
        channel.result["recipientObserved"] = False
        bad = await send(c, auth, cmd)
        assert bad.status_code == 409, bad.text
        assert len(channel.calls) == 1
        assert (await send(c, auth, cmd)).json()["proof"]["kind"] == "unknown"
        assert (await d.legacy(c, auth, {**original, "requestId": cmd["requestId"]})).json()["error_code"] == "DISPATCH_LOOKUP_ONLY"
        service.enabled = False
        channel.result["recipientObserved"] = True
        result = await send(c, auth, cmd["delivery"]["operationId"])
        assert result.json()["proof"]["kind"] == "observed"
        assert len(channel.calls) == 1 and d.STABLE not in result.text
        async with db.session_factory() as session:
            assert (await session.scalar(select(WeChatCsOutboundMessage))).status == "ui_displayed"
            assert cmd["manual"]["body"] not in str((await session.scalar(select(TaskOrder))).receipt)


async def test_expiry_new_inbound_restart_and_limits(server, monkeypatch):
    async with d.setup(server, monkeypatch) as (c, auth, _, original, db, _):
        channel = server["channel"]
        for n in (199, 200, 239, 240):
            cmd = configure(server, auth, original, "x" * (n-2)+"😀")
            channel.permit = replace(channel.permit, enabled=False)
            assert (await send(c, auth, cmd)).status_code == (422 if n == 240 else 409)
        cmd = configure(server, auth, original)
        async with db.session_factory.begin() as session:
            await session.execute(update(WeChatCsCustomer).values(last_inbound_seq=1))
        assert (await send(c, auth, cmd)).status_code == 409
        async with db.session_factory.begin() as session:
            await session.execute(update(WeChatCsCustomer).values(last_inbound_seq=0))
        channel.result = None
        result = await send(c, auth, cmd)
        assert result.json()["proof"]["kind"] == "unknown", result.text
        assert (await send(c, auth, cmd)).json() == result.json()
        assert (await send(c, auth, dict(cmd, challengeRef=uuid4().hex))).status_code == 409
        assert len(channel.calls) == 1


@pytest.mark.skipif(not os.getenv("SUPERBOTS_SOURCE"), reason="requires the SB checkout")
async def test_b26_registered_task_peer(server, monkeypatch):
    async with d.setup(server, monkeypatch) as (_, auth, _, original, _, _):
        cmd = configure(server, auth, original)
        pg = server["pg_url"].replace("postgresql+asyncpg:", "postgresql:")
        admin = await asyncpg.connect(pg)
        name = "sb_" + uuid4().hex
        try:
            await admin.execute("CREATE DATABASE " + name)
            process = await asyncio.create_subprocess_exec(
                "node", "--experimental-strip-types", str(Path(__file__).with_name("task_followup_peer.mjs")),
                stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
            )
            try:
                process.stdin.write(json.dumps(dict(
                    url=pg.rsplit("/", 1)[0]+"/"+name, route=server["base_url"]+ROOT,
                    cmd={**cmd, "subscriptionId": original["subscriptionId"], "customerRef": original["customerRef"],
                         "bindingVersion": original["bindingVersion"]},
                    token=auth["Authorization"][7:], secret=d.SECRET,
                )).encode()+b"\n")
                line = await asyncio.wait_for(process.stdout.readline(), 15)
                assert line.startswith(b"consent-")
                server["channel"].permit.facts["consentRef"] = line.decode().strip()
                out, _ = await asyncio.wait_for(process.communicate(b"ready\n"), 15)
                assert process.returncode == 0 and out.strip().endswith(b"verified")
                assert len(server["channel"].calls) == 1
            finally:
                if process.returncode is None:
                    process.kill()
                    await process.wait()
        finally:
            await admin.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)")
            await admin.close()


async def test_lost_reply_cannot_create_a_second_effect(server, monkeypatch):
    async with d.setup(server, monkeypatch) as (c, auth, _, original, db, _):
        cmd = configure(server, auth, original)
        channel, service = server["channel"], server["service"]
        entered = threading.Event()
        op = cmd["delivery"]["operationId"]

        async def timeout(task, context):
            channel.calls.append((task.delivery.operationId, context))
            entered.set()
            await asyncio.sleep(10)

        service.timeout = 0.5
        service.adapters["wechat.followup"] = replace(service.adapters["wechat.followup"], perform=timeout)
        pending = asyncio.create_task(send(c, auth, cmd))
        assert await asyncio.to_thread(entered.wait, 3)
        assert (await send(c, auth, op)).json()["proof"]["kind"] == "unknown"
        assert (await send(c, auth, cmd)).json()["proof"]["kind"] == "unknown"
        assert (await pending).json()["proof"]["kind"] == "unknown"
        assert (await send(c, auth, op)).json()["proof"]["kind"] == "observed"
        async with db.session_factory() as session:
            assert len((await session.scalars(select(TaskOrder))).all()) == 1
        assert len(channel.calls) == 1
