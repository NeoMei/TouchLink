"""A temporary PG, loopback servers, real grant and synthetic registered phone."""
import asyncio
from contextlib import asynccontextmanager
import hashlib
import hmac
import json
import secrets
import time
from uuid import uuid4

import pytest
from sqlalchemy import select
from sqlalchemy.exc import IntegrityError

from app.config import settings
from app.core.security import hash_secret
from app.db.models import ServiceSubscription, WeChatCsCustomer, WeChatCsOutboundMessage
from app.services.cutover import Transition
from test_dispatch import (
    CAPS, LOGIN, SECRET, answer, legacy, observation, path, post, rpc, second_process, setup, submit, successor,
)
from test_wechat_device_assignment import isolated_pg_url, live_pg_server

URL = "/api/v1/services/wechat-cs/superbots/cutover"
KEY = secrets.token_hex(32)


async def get(c, auth):
    response = await c.get(URL, headers=auth)
    assert response.status_code == 200 and response.headers["cache-control"] == "no-store", response.text
    assert LOGIN not in response.text and "stable:" not in response.text and "tl_sb_" not in response.text
    return response.json()


async def switch(c, auth, stage, view, status=200, *, secret=KEY, **changes):
    raw = json.dumps({"stage": stage, "expectedEpoch": view["executionEpoch"], "expectedSeq": view["latestSeq"],
                      "comparisonRef": view["comparisonRef"], "evidenceRef": secrets.token_hex(32), **changes}).encode()
    stamp = str(int(time.time()))
    signed = "\n".join(("POST /cutover", stamp, hash_secret(auth["Authorization"][7:]), hashlib.sha256(raw).hexdigest()))
    sig = hmac.new(secret.encode(), signed.encode(), hashlib.sha256).hexdigest()
    response = await c.post(URL, content=raw, headers={**auth, "X-SB-Timestamp": stamp, "X-SB-Signature": sig})
    if status is None:
        return response.status_code
    assert response.status_code == status, response.text
    return response.json()


@asynccontextmanager
async def enabled(server, monkeypatch):
    async with setup(server, monkeypatch) as (c, auth, ws, cmd, db, token):
        assert (await c.get(URL, headers=auth)).status_code == 404
        await configure(monkeypatch, ws, cmd, db)
        yield c, auth, ws, cmd, db


async def configure(monkeypatch, ws, cmd, db):
    monkeypatch.setattr(settings, "superbots_cutover_enabled", True)
    monkeypatch.setattr(settings, "superbots_cutover_secret", KEY)
    monkeypatch.setattr(settings, "superbots_cutover_auto_subscriptions", [cmd["subscriptionId"]])
    await db.init_db()
    await rpc(ws, "device.heartbeat", capabilities=CAPS + ["wechat_scoped_ingress_v1"],
              a11y_enabled=True, wechat_unlocked=True, screen_on=True, wechat_window_ocr=True,
              wechat_listener_enabled=True, wechat_listener_connected=True,
              wechat_scan_age_ms=0, wechat_patrol_age_ms=0)


async def auto(c, auth, cmd):
    first = await get(c, auth)
    assert first["stage"] == "legacy" and not first["blockers"], first
    drain = await switch(c, auth, "draining", first)
    draft = await switch(c, auth, "next_draft", drain)
    active = await switch(c, auth, "next_auto", draft)
    cmd["delivery"]["executionEpoch"] = active["executionEpoch"]
    return active


async def test_epoch_and_old_process_fence(live_pg_server, monkeypatch):
    async with enabled(live_pg_server, monkeypatch) as (c, auth, ws, cmd, db):
        first = await get(c, auth)
        await switch(c, auth, "draining", first, 403, secret=SECRET)
        await switch(c, auth, "next_auto", first, 409)
        statuses = await asyncio.gather(*(switch(c, auth, "draining", first, None) for _ in range(2)))
        assert sorted(statuses) == [200, 409]
        drain = await get(c, auth)
        await switch(c, auth, "paused", first, 409)
        await switch(c, auth, "next_auto", drain, 409)
        await switch(c, auth, "next_draft", drain, 409, comparisonRef="f"*64)
        assert (await post(c, auth, cmd)).status_code == 409
        # An earlier binary that knows nothing about Authority cannot write a claim either.
        with pytest.raises(IntegrityError, match="CUTOVER_BLOCKED"):
            async with db.session_factory.begin() as s:
                sub = await s.get(ServiceSubscription, cmd["subscriptionId"])
                s.add(WeChatCsOutboundMessage(subscription_id=sub.id, user_id=sub.user_id, status="accepted",
                      client_request_id=uuid4().hex))
        draft = await switch(c, auth, "next_draft", drain)
        assert (await post(c, auth, cmd)).status_code == 409
        active = await switch(c, auth, "next_auto", draft)
        for value in (active["executionEpoch"] - 1, active["executionEpoch"] + 1):
            cmd["delivery"]["executionEpoch"] = value
            assert (await post(c, auth, cmd)).status_code == 409
        cmd["delivery"]["executionEpoch"] = active["executionEpoch"]
        pending, frame = await submit(c, auth, cmd, ws)
        await answer(ws, frame, {"receipt": observation(frame)})
        proof = (await pending).json()["proof"]
        assert proof["kind"] == "observed"
        stop = await switch(c, auth, "draining", active)
        assert (await post(c, auth, successor(cmd))).status_code == 409
        assert (await c.get(path(cmd), headers=auth)).json()["proof"] == proof
        assert (await post(c, auth, cmd)).json()["proof"] == proof
        async with db.session_factory.begin() as s:
            sub = await s.get(ServiceSubscription, cmd["subscriptionId"])
            sub.consumer_cursor_seq = sub.event_seq
        rollback = await switch(c, auth, "legacy_draft", await get(c, auth))
        assert rollback["executionEpoch"] > stop["executionEpoch"]
        assert (await legacy(c, auth, successor(cmd))).json()["error_code"] == "CUTOVER_BLOCKED"
        assert (await rpc(ws, "device.ping"))["ok"]
        async with second_process(live_pg_server) as (old, _, _):
            assert (await legacy(old, auth, successor(cmd))).json()["error_code"] == "CUTOVER_BLOCKED"
            assert (await old.get(URL, headers=auth)).status_code == 404
            assert (await old.get(path(cmd), headers=auth)).json()["proof"] == proof


async def test_unknown_human_and_cursor_survive_stop(live_pg_server, monkeypatch):
    async with enabled(live_pg_server, monkeypatch) as (c, auth, ws, cmd, db):
        active = await auto(c, auth, cmd)
        pending, frame = await submit(c, auth, cmd, ws)
        stop = await switch(c, auth, "draining", active)
        assert stop["unknown"] == 1 and "UNRESOLVED_SEND" in stop["blockers"]
        await answer(ws, frame, {})
        assert (await pending).json()["proof"]["kind"] == "unknown"
        async with db.session_factory.begin() as s:
            cust = await s.scalar(select(WeChatCsCustomer))
            cust.human_takeover = True
            cust.takeover_version += 1
            sub = await s.get(ServiceSubscription, cmd["subscriptionId"])
            sub.require_unread_reconcile()
        now = await get(c, auth)
        assert now["humanCount"] == now["unknown"] == 1 and now["unreadPending"]
        assert now["ackSeq"] == active["ackSeq"] and now["legacySeq"] == active["legacySeq"]
        await switch(c, auth, "legacy_draft", now, 409)
        await switch(c, auth, "next_draft", now, 409)
        await ws.close()
        paused = await switch(c, auth, "paused", now)
        assert paused["stage"] == "paused" and paused["unknown"] == paused["humanCount"] == 1
        assert (await c.get(path(cmd), headers=auth)).json()["proof"]["kind"] == "unknown"
        async with db.session_factory() as s:
            assert [r.stage for r in (await s.scalars(select(Transition).order_by(Transition.execution_epoch)))] == [
                "draining", "next_draft", "next_auto", "draining", "paused",
            ]


async def test_watermark_difference_and_allowlist(live_pg_server, monkeypatch):
    from app.services.superbots_events import EventStream

    async with enabled(live_pg_server, monkeypatch) as (c, auth, ws, cmd, db):
        drain = await switch(c, auth, "draining", await get(c, auth))
        async with db.session_factory.begin() as s:
            sub = await s.get(ServiceSubscription, cmd["subscriptionId"])
            sub.event_seq += 1
        lag = await get(c, auth)
        assert lag["gap"] == 1 and "WATERMARK_PENDING" in lag["blockers"]
        await switch(c, auth, "next_draft", drain, 409)
        async with db.session_factory.begin() as s:
            stream = await s.get(EventStream, lag["streamId"])
            stream.ack_seq = stream.offered_seq = lag["latestSeq"]
        await switch(c, auth, "next_draft", drain, 409)
        await switch(c, auth, "legacy_draft", await get(c, auth), 409)
        draft = await switch(c, auth, "next_draft", await get(c, auth))
        monkeypatch.setattr(settings, "superbots_cutover_auto_subscriptions", [])
        await switch(c, auth, "next_auto", draft, 409)
        await switch(c, auth, "next_auto", await get(c, auth), 409)
        monkeypatch.setattr(settings, "superbots_cutover_auto_subscriptions", [cmd["subscriptionId"]])
        active = await switch(c, auth, "next_auto", await get(c, auth))
        cmd["delivery"]["executionEpoch"] = active["executionEpoch"]
        monkeypatch.setattr(settings, "superbots_cutover_auto_subscriptions", [])
        assert (await post(c, auth, cmd)).json()["detail"] == "CUTOVER_BLOCKED"
        assert (await rpc(ws, "device.ping"))["ok"]
