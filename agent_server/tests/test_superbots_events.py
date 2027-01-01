"""Real local PostgreSQL, HTTP, device-code consent, authenticated synthetic WS.

Until B06 lands, declare only its two read-side table contracts in this test
database. No verification records or tables are provisioned by the adapter.
"""
import asyncio
from contextlib import asynccontextmanager
from datetime import timedelta
import hashlib
import socket

import httpx
import pytest
from sqlalchemy import Column, DateTime, Integer, String, Table, delete, select, update
import uvicorn

from app.api.v1.superbots_events import options
from app.config import settings
from app.db.models import (
    Base, Device, ServiceSubscription, User, WeChatCsChannelGrant, WeChatCsCustomer,
    WeChatCsInboundEvent, WeChatCsOutboundMessage, utcnow,
)
from app.main import create_app
from app.services.superbots_events import EventOffer, EventStream, _ref
from app.services.wechat_cs_channel import append_channel_event
from test_wechat_device_assignment import (
    _create_cs_instance, _create_device, _grant_superbots, _login_user, _reset_pg_tables,
    _ws_register, isolated_pg_url, live_pg_server,
)

ROOT = "/api/v1/services/wechat-cs"
BASE = ROOT + "/superbots/event-streams"
ACCOUNT = "wx_synthetic_11"
CONTACT = "wx_customer_21"


@pytest.fixture
def contracts():
    metadata = Base.metadata
    added = []
    if "superbots_login_inventory" not in metadata.tables:
        added.append(Table("superbots_login_inventory", metadata,
                           Column("grant_id", String, primary_key=True), Column("revision", Integer),
                           Column("fingerprint", String)))
        added.append(Table("superbots_login_verifications", metadata,
                           Column("id", String, primary_key=True), Column("grant_id", String),
                           Column("session_id", String), Column("inventory_rev", Integer),
                           Column("active_device_id", String), Column("state", String),
                           Column("expires_at", DateTime(timezone=True)), Column("request_hash", String),
                           Column("start_key", String)))
    try:
        yield metadata.tables["superbots_login_inventory"], metadata.tables["superbots_login_verifications"]
    finally:
        for table in added:
            metadata.remove(table)


@pytest.fixture
async def server(isolated_pg_url, contracts, monkeypatch):
    monkeypatch.setattr(options, "superbots_ordered_events", True)
    if hasattr(settings, "superbots_login_verification"):
        monkeypatch.setattr(settings, "superbots_login_verification", True)
    app = create_app(database_url=isolated_pg_url, redis_url="", bootstrap_demo=True, start_background_loops=False)
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        host = f"127.0.0.1:{sock.getsockname()[1]}"
        service = uvicorn.Server(uvicorn.Config(app, log_level="warning"))
        task = asyncio.create_task(service.serve(sockets=[sock]))
        try:
            async with asyncio.timeout(15):
                while not service.started:
                    if task.done():
                        await task
                        pytest.fail("local HTTP server failed to start")
                    await asyncio.sleep(0.01)
            await _reset_pg_tables(app.state.db)
            async with httpx.AsyncClient(base_url="http://" + host, trust_env=False) as client:
                yield app, client, "ws://" + host + "/ws/v1/device", contracts
        finally:
            service.should_exit = True
            await task


@asynccontextmanager
async def authorized(server, suffix="a"):
    app, client, ws_url, (inventories, checks) = server
    db = app.state.db
    user, uid = await _login_user(client, "event_owner_" + suffix)
    device = "device_" + suffix
    token = await _create_device(db, device, owner_user_id=uid)
    sub = await _create_cs_instance(client, user, wechat_id=ACCOUNT + suffix, bound_device_id=device)
    auth = {"Authorization": "Bearer " + await _grant_superbots(client, user, sub["id"])}
    with_login = hasattr(settings, "superbots_login_verification")
    if with_login:
        import test_login_verification as login
        ws = await login.connect({"ws_url": ws_url}, device, token)
    else:
        ws, _ = await _ws_register(ws_url, device, token, capabilities=["a11y"])
    try:
        session_id = app.state.ws_hub.get_session(device).ws_session_id
        async with db.session_factory() as session, session.begin():
            grant = await session.scalar(select(WeChatCsChannelGrant).where(
                WeChatCsChannelGrant.active_subscription_id == sub["id"]))
            if not with_login:
                tenant = (await session.get(User, uid)).tenant_id or ""
                phone = await session.get(Device, device)
                fingerprint = _ref("inventory", tenant, uid, grant.binding_version, grant.wechat_id, grant.wechat_clone_slot,
                                   device, phone.token_hash, session_id, [])
                await session.execute(inventories.insert().values(grant_id=grant.id, revision=7, fingerprint=fingerprint))
                check_id = "verification_" + suffix
                await session.execute(checks.insert().values(
                    id=check_id, grant_id=grant.id, session_id=session_id, inventory_rev=7, active_device_id=device,
                    state="confirmed", expires_at=utcnow() + timedelta(minutes=2), request_hash="digest", start_key=suffix,
                ))
            customer = WeChatCsCustomer(
                subscription_id=sub["id"], user_id=uid, customer_name="private-name", stable_contact_id=CONTACT,
                stable_contact_verified=True, stable_contact_binding_version=grant.binding_version,
            )
            session.add(customer)
        if with_login:
            path, cmd = await login.start(client, auth, ws, "login_" + suffix)
            assert (await login.report(ws, cmd, 1, "acknowledged"))["accepted"]
            assert (await login.report(ws, cmd, 2, "returning"))["accepted"]
            observed = login.proof(cmd, ACCOUNT + suffix)
            assert (await login.report(ws, cmd, 3, "confirmed", observedDigest=observed))["accepted"]
            result = asyncio.create_task(client.get(path, headers=auth))
            await login.respond_recheck(ws, await login.receive(ws), ACCOUNT + suffix)
            confirmed = (await result).json()
            assert confirmed["state"] == "confirmed"
            proof = {k: confirmed[k] for k in ("verificationId", "proofRef")}
        else:
            proof = {"verificationId": check_id, "proofRef": _ref("proof", check_id, "digest", session_id, 7)}
        yield auth, proof, sub["id"], customer.id
    finally:
        await ws.close()


async def post(client, auth, path, body, status=200):
    response = await client.post(BASE + "/" + path, headers=auth, json=body)
    assert response.status_code == status, response.text
    if status == 200:
        assert response.headers.get("Cache-Control") == "no-store"
    return response.json()


def refs(item):
    return {key: item[key] for key in ("streamId", "seq", "eventId", "payloadRef", "proofRef")}


async def append(db, sid, customer, *, kind="live", content="synthetic-text", update_recency=True):
    async with db.session_factory() as session, session.begin():
        sub = await session.get(ServiceSubscription, sid)
        live = kind != "history"
        meta = {
            "capture_kind": "verified_live_chat" if live else "user_single_chat_backfill",
            "real_device": True, "role": "customer", "contact_verification_id": "contact_evidence",
            "identity_confidence": "verified_device", "stable_contact_id_verified": True,
            "stable_contact_id": CONTACT, "verified_wechat_id": sub.wechat_id, "binding_version": sub.binding_version,
            "android_user_id": 0, "clone_slot": "primary", "wechat_clone_slot": "primary",
            "source_mode": "real_device_a11y", "source_proof": "a11y_verified_live_chat" if live else "a11y_chat_visible",
            "live_chat": live, "history_backfill": not live, "is_history": not live,
            "auto_reply_allowed": live, "reply_allowed": live, "collect_only": False, "human_takeover": False,
            "takeover_version": 0,
        }
        if kind == "legacy":
            meta = {"auto_reply_allowed": True}
        if not update_recency:
            meta["_channel_inbound_seq"] = sub.event_seq + 1  # caller cannot assert a customer update
        event, _ = await append_channel_event(
            session, sub=sub, event_type="notification_hint" if kind == "hint" else "inbound_message",
            customer_id=customer, content_text=content, raw_summary="private-summary", source_msg_id="m_" + str(sub.event_seq),
            direction="inbound", meta_json=meta, update_customer_recency=update_recency,
        )
        return event.seq


async def test_managed_ordered_pull_resolve_backfill_and_ack(server, monkeypatch):
    app, client, _, _ = server
    db = app.state.db
    async with authorized(server) as (auth, proof, sid, cid):
        monkeypatch.setattr(options, "superbots_ordered_events", False)
        await post(client, auth, "open", proof, 404)
        monkeypatch.setattr(options, "superbots_ordered_events", True)
        await post(client, {}, "open", proof, 401)
        await post(client, auth, "open", {**proof, "proofRef": "wrong"}, 409)
        await post(client, auth, "open", {**proof, "accountId": "not_from_device"}, 422)
        start = await append(db, sid, cid, kind="hint")
        identity = await post(client, auth, "open", proof)
        assert identity["startSeq"] == identity["ackSeq"] == start
        assert identity["epoch"] >= 1 and identity["authRev"] > 0
        assert ACCOUNT not in str(identity)
        stream = {"streamId": identity["streamId"]}
        # Registration correctly requires reconciliation. This case starts
        # after the synthetic device has reconciled, with no outbound work.
        async with db.session_factory() as session, session.begin():
            sub = await session.get(ServiceSubscription, sid)
            assert sub.needs_unread_reconcile
            sub.needs_unread_reconcile = False
        for kind in ("live", "hint", "legacy", "history"):
            await append(db, sid, cid, kind=kind)
        assert await post(client, auth, "open", proof) == identity
        await post(client, auth, "ack", {**stream, "ackSeq": start + 1}, 409)
        await post(client, auth, "pull", {**stream, "afterSeq": start + 1}, 409)
        page = await post(client, auth, "pull", {**stream, "limit": 2})
        assert page["ackSeq"] == start and page["hasMore"] and not page["gap"]
        assert page["protocol"]["revision"] == 2
        assert all(x not in str(page) for x in (ACCOUNT, CONTACT, "private-name", "private-summary", "synthetic-text"))
        live, hint = page["events"]
        assert [live["kind"], hint["kind"]] == ["inbound", "capabilities"]
        assert live["seq"] == start + 1 and hint["seq"] == start + 2
        assert live["target"]["ref"] == live["speakerRef"]
        resolved = await post(client, auth, "resolve", refs(live))
        assert resolved["payload"]["text"] == "synthetic-text" and not resolved["readOnly"]
        assert resolved["proof"]["deviceRef"] == identity["deviceRef"]
        digest = hashlib.sha256((identity["streamId"] + ":" + "stable:" + CONTACT).encode("utf-8")).hexdigest()
        assert resolved["proof"]["contactDigest"] == digest
        assert "contactDigest" not in str(page) and "originDigest" not in str(page)
        assert not any(x in str(resolved) for x in (CONTACT, ACCOUNT, "private-summary"))
        for key in ("eventId", "payloadRef", "proofRef", "seq"):
            await post(client, auth, "resolve", {**refs(live), key: hint[key]}, 404)
        await post(client, auth, "ack", {**stream, "ackSeq": start + 3}, 409)
        second = await post(client, auth, "pull", {**stream, "afterSeq": page["nextSeq"]})
        legacy, history = second["events"]
        assert second["backfill"] and not second["hasMore"]
        for control in (hint, legacy):
            data = await post(client, auth, "resolve", refs(control))
            assert data["readOnly"] and data["payload"] is None
            assert data["proof"] == {"type": "unconfirmed"} and CONTACT not in str(data)
        assert history["kind"] == "backfill"
        historical = await post(client, auth, "resolve", refs(history))
        assert historical["readOnly"] and historical["proof"]["contactDigest"] == digest
        assert "channelInboundSeq" not in historical["proof"]
        assert CONTACT not in str(historical)
        ack = {**stream, "ackSeq": start + 4}
        assert await post(client, auth, "ack", ack) == ack
        assert await post(client, auth, "ack", ack) == ack
        assert await post(client, auth, "ack", {**stream, "ackSeq": start + 1}) == ack
        assert not (await post(client, auth, "pull", stream))["events"]
        replay = await post(client, auth, "pull", {**stream, "afterSeq": start})
        assert replay["events"] == [live, hint, legacy, history]
        assert (await post(client, auth, "resolve", refs(live)))["readOnly"]
        v1 = (await client.get(ROOT + "/channel/events", headers=auth)).json()
        assert v1["protocol"]["revision"] == 1 and v1["acknowledged_cursor_seq"] == 0
        assert v1["latest_seq"] == start + 4
        async with db.session_factory() as session:
            assert not await session.scalar(select(WeChatCsOutboundMessage.id))


async def test_gaps_only_offer_contiguous_rows_and_revalidate_before_ack(server):
    app, client, _, _ = server
    db = app.state.db
    async with authorized(server) as (auth, proof, sid, cid):
        opened = await post(client, auth, "open", proof)
        stream = {"streamId": opened["streamId"]}
        first, hole, last = [await append(db, sid, cid) for _ in range(3)]
        async with db.session_factory() as session, session.begin():
            event = await session.scalar(select(WeChatCsInboundEvent).where(
                WeChatCsInboundEvent.subscription_id == sid, WeChatCsInboundEvent.seq == hole))
            # Simulate a missing source row. Restoration must retain its real identity.
            event.seq = last + 100
        page = await post(client, auth, "pull", stream)
        assert page["gap"] and page["nextSeq"] == first and page["latestSeq"] == last
        assert len(page["events"]) == 1
        item, = page["events"]
        assert (await post(client, auth, "resolve", refs(item)))["readOnly"]
        await post(client, auth, "pull", {**stream, "afterSeq": hole}, 409)
        await post(client, auth, "ack", {**stream, "ackSeq": last}, 409)
        async with db.session_factory() as session, session.begin():
            original = await session.get(WeChatCsInboundEvent, event.id)
            original.seq = hole
            sub = await session.get(ServiceSubscription, sid)
            sub.needs_unread_reconcile = False
        replay = await post(client, auth, "pull", {**stream, "afterSeq": first})
        assert [e["seq"] for e in replay["events"]] == [hole, last]
        for e in [item, *replay["events"]]:
            assert (await post(client, auth, "resolve", refs(e)))["readOnly"]
        async with db.session_factory() as session, session.begin():
            original = await session.get(WeChatCsInboundEvent, event.id)
            original.content_text = "changed"
        await post(client, auth, "resolve", refs(replay["events"][0]), 404)
        await post(client, auth, "ack", {**stream, "ackSeq": last}, 409)
        assert (await post(client, auth, "pull", stream))["gap"]
        async with db.session_factory() as session, session.begin():
            await session.execute(delete(WeChatCsInboundEvent).where(WeChatCsInboundEvent.id == event.id))
        await post(client, auth, "ack", {**stream, "ackSeq": last}, 409)
        async with db.session_factory() as session:
            saved = await session.get(EventStream, opened["streamId"])
            assert saved.ack_seq == opened["startSeq"]


async def test_only_current_grant_device_login_and_target_can_read_the_exact_offered_version(server):
    app, client, _, (inventories, _) = server
    db = app.state.db
    async with authorized(server) as (auth, proof, sid, cid), authorized(server, "b") as (other, bproof, other_sid, other_cid):
        opened = await post(client, auth, "open", proof)
        stream = {"streamId": opened["streamId"]}
        other_identity = await post(client, other, "open", bproof)
        await append(db, other_sid, other_cid)
        other_page = await post(client, other, "pull", {"streamId": other_identity["streamId"]})
        other_message = await post(client, other, "resolve", refs(other_page["events"][0]))
        await post(client, other, "open", proof, 409)
        seq = await append(db, sid, cid)
        page = await post(client, auth, "pull", stream)
        event, = page["events"]
        message = await post(client, auth, "resolve", refs(event))
        assert message["proof"]["contactDigest"] != other_message["proof"]["contactDigest"]
        assert message["proof"]["originDigest"] != other_message["proof"]["originDigest"]
        assert CONTACT not in str(message) and CONTACT not in str(other_message)
        ack = {**stream, "ackSeq": seq}
        for path, body in (("pull", stream), ("resolve", refs(event)), ("ack", ack)):
            await post(client, other, path, body, 409)
            await post(client, {"Authorization": "Bearer tl_mcp_unrelated"}, path, body, 401)
        async with db.session_factory() as session, session.begin():
            customer = await session.get(WeChatCsCustomer, cid)
            customer.stable_contact_id = "wx_changed_subject"
        await post(client, auth, "resolve", refs(event), 404)
        async with db.session_factory() as session, session.begin():
            grant_id = await session.scalar(select(WeChatCsChannelGrant.id).where(
                WeChatCsChannelGrant.active_subscription_id == sid))
            await session.execute(update(inventories).where(inventories.c.grant_id == grant_id).values(revision=8))
        for path, body in (("pull", stream), ("resolve", refs(event)), ("ack", ack), ("open", proof)):
            await post(client, auth, path, body, 409)
        async with db.session_factory() as session, session.begin():
            grant = await session.get(WeChatCsChannelGrant, grant_id)
            grant.revoked_at = utcnow()
            grant.active_subscription_id = None
        for path, body in (("pull", stream), ("resolve", refs(event)), ("ack", ack)):
            await post(client, auth, path, body, 401)
        async with db.session_factory() as session:
            assert (await session.get(EventStream, opened["streamId"])).ack_seq < seq


async def test_parallel_open_page_and_ack_never_reset_the_cursor_or_cross_a_binding(server):
    app, client, _, _ = server
    db = app.state.db
    async with authorized(server) as (auth, proof, sid, cid):
        a, b = await asyncio.gather(*(post(client, auth, "open", proof) for _ in range(2)))
        assert a == b
        stream = {"streamId": a["streamId"]}
        first, last = [await append(db, sid, cid) for _ in range(2)]
        pages = await asyncio.gather(*(post(client, auth, "pull", stream) for _ in range(3)))
        assert pages[0] == pages[1] == pages[2]
        await asyncio.gather(*(post(client, auth, "ack", {**stream, "ackSeq": s}) for s in (last, first, last)))
        assert (await post(client, auth, "pull", stream))["ackSeq"] == last
        await post(client, auth, "ack", {**stream, "ackSeq": True}, 422)
        async with db.session_factory() as session, session.begin():
            assert len((await session.scalars(select(EventOffer))).all()) == 2
            sub = await session.get(ServiceSubscription, sid)
            sub.binding_version += 1
        await post(client, auth, "pull", stream, 403)
        await post(client, auth, "resolve", refs(pages[0]["events"][0]), 403)
        await post(client, auth, "ack", {**stream, "ackSeq": last}, 403)


async def test_forwarding_retries_do_not_change_an_offer_but_evidence_changes_do(server):
    app, client, _, _ = server
    db = app.state.db
    async with authorized(server) as (auth, proof, sid, cid):
        opened = await post(client, auth, "open", proof)
        stream = {"streamId": opened["streamId"]}
        seq = await append(db, sid, cid)
        async with db.session_factory() as session, session.begin():
            row = await session.scalar(select(WeChatCsInboundEvent).where(
                WeChatCsInboundEvent.subscription_id == sid, WeChatCsInboundEvent.seq == seq))
            row.meta_json = {**row.meta_json, "forward_status": "pending", "human_takeover": True,
                             "collect_only": True, "auto_reply_allowed": False}
        event, = (await post(client, auth, "pull", stream))["events"]
        async with db.session_factory() as session, session.begin():
            updated = await session.get(WeChatCsInboundEvent, row.id)
            updated.meta_json = {**updated.meta_json, "forward_status": "sent", "forward_attempts": 2,
                                 "forward_retry_at": 100}
        assert (await post(client, auth, "pull", stream))["events"] == [event]
        assert (await post(client, auth, "resolve", refs(event)))["readOnly"]
        ack = {**stream, "ackSeq": seq}
        assert await post(client, auth, "ack", ack) == ack
        async with db.session_factory() as session, session.begin():
            updated = await session.get(WeChatCsInboundEvent, row.id)
            updated.meta_json = {**updated.meta_json, "contact_verification_id": "changed"}
        await post(client, auth, "resolve", refs(event), 404)


async def test_origin_digest_uses_exact_private_source_or_fallback_without_disclosure(server):
    app, client, _, _ = server
    db = app.state.db
    async with authorized(server) as (auth, proof, sid, cid):
        opened = await post(client, auth, "open", proof)
        stream = {"streamId": opened["streamId"]}
        live = await append(db, sid, cid)
        history = await append(db, sid, cid, kind="history")
        no_source = await append(db, sid, cid)
        async with db.session_factory() as session, session.begin():
            (await session.get(ServiceSubscription, sid)).needs_unread_reconcile = False
            source, fallback, missing = (await session.scalars(select(WeChatCsInboundEvent).where(
                WeChatCsInboundEvent.subscription_id == sid, WeChatCsInboundEvent.seq.in_([live, history, no_source]),
            ).order_by(WeChatCsInboundEvent.seq))).all()
            source.source_msg_id = "synthetic_原件:001"
            fallback.source_msg_id = ""
            missing.source_msg_id = ""
            originals = [source.source_msg_id, fallback.id, missing.id]
            source_id = source.id
        page = await post(client, auth, "pull", stream)
        assert "originDigest" not in str(page)
        assert not any(raw in str(page) for raw in originals + [source_id])
        for event, raw in zip(page["events"], originals, strict=True):
            message = await post(client, auth, "resolve", refs(event))
            expected = hashlib.sha256((opened["streamId"] + ":origin:" + raw).encode("utf-8")).hexdigest()
            assert message["proof"]["originDigest"] == expected
            assert message["readOnly"] == (event["seq"] != live)
            assert event["kind"] == ("inbound" if event["seq"] == live else "backfill")
            assert not any(value in str(message) for value in originals + [source_id, CONTACT])
        await post(client, auth, "ack", {**stream, "ackSeq": no_source})
        again = await post(client, auth, "resolve", refs(page["events"][-1]))
        assert again["readOnly"] and again["proof"]["originDigest"] == expected
        async with db.session_factory() as session, session.begin():
            (await session.get(WeChatCsCustomer, cid)).stable_contact_verified = False
        denied = await post(client, auth, "resolve", refs(page["events"][-1]), 404)
        assert "originDigest" not in str(denied)


async def test_pre_upgrade_idless_offer_stays_opaque_and_ackable(server):
    from app.services.superbots_events import _envelope, lock_source
    from app.core.security import hash_secret

    app, client, _, _ = server
    db = app.state.db
    async with authorized(server) as (auth, proof, sid, cid):
        stream_id = (await post(client, auth, "open", proof))["streamId"]
        seq = await append(db, sid, cid)
        async with db.session_factory() as session, session.begin():
            source = await lock_source(session, app.state.ws_hub, hash_secret(auth["Authorization"][7:]))
            stream = await session.get(EventStream, stream_id)
            row = await session.scalar(select(WeChatCsInboundEvent).where(
                WeChatCsInboundEvent.subscription_id == sid, WeChatCsInboundEvent.seq == seq))
            row.source_msg_id = ""
            old = _envelope(row, source, stream, placeholder=True)
            stream.offered_seq = seq
            session.add(EventOffer(stream_id=stream_id, seq=seq, digest=_ref("offer", old), read_only=True))
        assert (await post(client, auth, "pull", {"streamId": stream_id}))["events"] == [old]
        data = await post(client, auth, "resolve", refs(old))
        assert data["proof"] == {"type": "unconfirmed"} and data["payload"] is None
        ack = {"streamId": stream_id, "ackSeq": seq}
        assert await post(client, auth, "ack", ack) == ack
        async with db.session_factory() as session, session.begin():
            (await session.get(WeChatCsInboundEvent, row.id)).content_text = "changed"
        await post(client, auth, "resolve", refs(old), 404)


async def test_channel_sequence_is_the_original_customer_write_even_after_follow_up(server):
    app, client, _, _ = server
    db = app.state.db
    async with authorized(server) as (auth, proof, sid, cid):
        stream = {"streamId": (await post(client, auth, "open", proof))["streamId"]}
        first = await append(db, sid, cid)
        ignored = await append(db, sid, cid, update_recency=False)
        # Identical text and an intervening event must not correlate the two writes.
        last = await append(db, sid, cid)
        async with db.session_factory() as session:
            assert (await session.get(WeChatCsCustomer, cid)).last_inbound_seq == last
        page = await post(client, auth, "pull", stream)
        assert "channelInboundSeq" not in str(page)
        assert [e["seq"] for e in page["events"]] == [first, ignored, last]
        for event, expected in zip(page["events"], (first, None, last), strict=True):
            assert event["kind"] == "inbound"
            result = await post(client, auth, "resolve", refs(event))
            if expected is None:
                assert "channelInboundSeq" not in result["proof"]
            else:
                assert result["proof"]["channelInboundSeq"] == expected
        await post(client, auth, "ack", {**stream, "ackSeq": last})
        original = await post(client, auth, "resolve", refs(page["events"][0]))
        assert original["readOnly"] and original["proof"]["channelInboundSeq"] == first
        async with db.session_factory.begin() as session:
            row = await session.scalar(select(WeChatCsInboundEvent).where(
                WeChatCsInboundEvent.subscription_id == sid, WeChatCsInboundEvent.seq == first))
            row.meta_json = {**row.meta_json, "_channel_inbound_seq": last}
        await post(client, auth, "resolve", refs(page["events"][0]), 404)


async def test_legacy_inbound_needs_exact_persisted_customer_match(server):
    app, client, _, _ = server
    db = app.state.db
    async with authorized(server) as (auth, proof, sid, cid):
        stream = {"streamId": (await post(client, auth, "open", proof))["streamId"]}
        seq = await append(db, sid, cid)
        async with db.session_factory.begin() as session:
            row = await session.scalar(select(WeChatCsInboundEvent).where(
                WeChatCsInboundEvent.subscription_id == sid, WeChatCsInboundEvent.seq == seq))
            row.meta_json = {k: v for k, v in row.meta_json.items() if k != "_channel_inbound_seq"}
        event, = (await post(client, auth, "pull", stream))["events"]
        assert (await post(client, auth, "resolve", refs(event)))["proof"]["channelInboundSeq"] == seq
        async with db.session_factory.begin() as session:
            (await session.get(WeChatCsCustomer, cid)).last_inbound_at = None
        assert "channelInboundSeq" not in (await post(client, auth, "resolve", refs(event)))["proof"]
        await append(db, sid, cid)
        assert "channelInboundSeq" not in (await post(client, auth, "resolve", refs(event)))["proof"]


async def test_live_ws_original_sequence_enforces_dispatch_after_follow_up(live_pg_server, monkeypatch):
    import test_dispatch as delivery

    async with delivery.setup(live_pg_server, monkeypatch) as (client, auth, ws, cmd, db, _):
        contact = await delivery.contact(ws)
        async with db.session_factory() as session:
            stream = {"streamId": await session.scalar(select(EventStream.id))}
        payload = dict(
            subscription_id=cmd["subscriptionId"], binding_version=cmd["bindingVersion"],
            verified_wechat_id=delivery.LOGIN, wechat_clone_slot="primary", android_user_id=0,
            stable_contact_id_verified=True, identity_confidence="verified_device", stable_contact_id=delivery.STABLE,
            role="customer", observed_header_title="测试客户", source_proof="a11y_verified_live_chat",
            content_text="重复问题", direction="inbound", is_group=False,
            contact_verification_id=contact["contact_verification_id"],
        )

        async def inbound(key):
            return await delivery.rpc(ws, "event.pushEventWithAck", type="WECHAT_CHAT_LIVE", payload=dict(
                payload, dedupe_key=key, source_msg_id=key, occurred_at=utcnow().isoformat()))

        first = await inbound("one")
        last = await inbound("two")
        assert first["accepted"] and last["accepted"] and first["seq"] < last["seq"]
        assert "_channel_inbound_seq" not in first["event"]["meta"]
        replay = await inbound("one")
        assert replay["deduplicated"] and replay["seq"] == first["seq"]
        page = await post(client, auth, "pull", stream)
        messages = [await post(client, auth, "resolve", refs(event))
                    for event in page["events"] if event["kind"] == "inbound"]
        before, current = [m["proof"]["channelInboundSeq"] for m in messages]
        assert (before, current) == (first["seq"], last["seq"])
        stale = await delivery.post(client, auth, {**cmd, "lastInboundSeq": before})
        assert stale.status_code == 409 and stale.json()["detail"] == "TARGET_STALE"
        pending, frame = await delivery.submit(client, auth, {**cmd, "lastInboundSeq": current}, ws)
        await delivery.answer(ws, frame, {"receipt": delivery.observation(frame)})
        assert (await pending).json()["proof"]["kind"] == "observed"
