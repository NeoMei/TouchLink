"""Real loopback service, authenticated phone WS and isolated PostgreSQL."""
import asyncio
import hashlib
import hmac
import json
import time
from uuid import uuid4

from app.db.models import WeChatCsOperatorMessage
from app.services.handoff_bridge import HandoffReceipt
from app.services.superbots_events import EventStream
from app.services.wechat_cs_channel import append_channel_event
from test_dispatch import (
    ROOT, SECRET, STABLE, ServiceSubscription, WeChatCsCustomer, WeChatCsOutboundMessage, answer, bind, connect, contact, hash_secret,
    isolated_pg_url, live_pg_server, receive, select, settings, setup,
)

BASE = ROOT.rsplit("/", 1)[0]
STEPS = BASE + "/handoff/steps"
NOTICES = BASE + "/handoff/notices"


async def checkpoint(c, auth, stream):
    page = (await c.post(BASE + "/event-streams/pull", headers=auth, json={"streamId": stream})).json()
    ack = await c.post(BASE + "/event-streams/ack", headers=auth,
                      json={"streamId": stream, "ackSeq": page["nextSeq"]})
    assert ack.is_success


async def fixture(db, c, auth, cmd, *, duplicate_names=True):
    async with db.session_factory.begin() as s:
        sub = await s.get(ServiceSubscription, cmd["subscriptionId"], with_for_update=True)
        stream = await s.scalar(select(EventStream))
        sub.channel_config_json = {**sub.channel_config_json, "operator_relay": dict(
            enabled=True, operator_id="manager", binding_state="bound", relay_binding_version=2,
            identity_confidence="verified_device", stable_contact_id_verified=True,
            operator_display_name="同名", operator_wechat_id="wxid_operator",
        )}
        customer = await s.scalar(select(WeChatCsCustomer).where(WeChatCsCustomer.subscription_id == sub.id))
        if duplicate_names:
            customer.customer_name = "同名"
        other = WeChatCsCustomer(subscription_id=sub.id, user_id=sub.user_id, customer_name="同名",
                                 customer_key="wxid:wxid_other", stable_contact_id="wxid_other",
                                 stable_contact_verified=True, stable_contact_binding_version=sub.binding_version)
        s.add(other)
        event, _ = await append_channel_event(s, sub=sub, customer_id=customer.id, event_type="inbound_message",
                                              content_text="hello", source_msg_id=uuid4().hex)
        data = dict(tenantId=cmd["tenantId"], accountId=cmd["accountId"], legacyAccountId="legacy",
                    conversationId="conversation", subscriptionId=sub.id, deviceId=sub.bound_device_id,
                    customerRef="stable:" + STABLE, handoffId=uuid4().hex, managerId=uuid4().hex,
                    stepId=uuid4().hex, direction="take", channel="operator", lookupOnly=False,
                    operatorRef="manager", relayBindingVersion=2, channelSeq=event.seq, guard=dict(
                        epoch=cmd["delivery"]["epoch"], authRev=cmd["delivery"]["authRev"], bindingVersion=sub.binding_version,
                        ownerRev=3, takeoverVersion=1, lastInboundSeq=1, backfillRev=0))
    await checkpoint(c, auth, stream.id)
    return stream.id, data


def post(c, auth, cmd, kind="steps", secret=SECRET):
    raw = json.dumps(cmd).encode()
    stamp = str(int(time.time()))
    signed = "\n".join(("POST /handoff/" + kind, stamp, hash_secret(auth["Authorization"][7:]), hashlib.sha256(raw).hexdigest()))
    sig = hmac.new(secret.encode(), signed.encode(), hashlib.sha256).hexdigest()
    return c.post(BASE + "/handoff/" + kind, content=raw,
                  headers={**auth, "X-SB-Timestamp": stamp, "X-SB-Signature": sig})


async def test_take_race_and_original_after_disconnect(live_pg_server, monkeypatch):
    async with setup(live_pg_server, monkeypatch) as (c, auth, ws, base, db, _):
        stream, first = await fixture(db, c, auth, base)
        assert (await post(c, auth, first)).status_code == 404
        monkeypatch.setattr(settings, "superbots_handoff_enabled", True)
        assert (await post(c, auth, first, secret="other")).status_code == 403
        assert (await post(c, auth, {**first, "lookupOnly": True})).status_code == 422
        for invalid in (dict(tenantId="elsewhere"), dict(accountId="other"), dict(deviceId="other"),
                        dict(relayBindingVersion=3), dict(customerRef="stable:wxid_other"), dict(channelSeq=99),
                        dict(operatorRef="other"), dict(guard={**first["guard"], "epoch": 999})):
            assert (await post(c, auth, {**first, **invalid})).status_code == 409
        backup = {**first, "managerId": uuid4().hex, "stepId": uuid4().hex, "channel": "workspace",
                  "channelTakeoverVersion": 0, "guard": {**first["guard"], "takeoverVersion": 2}}
        race = await asyncio.gather(post(c, auth, first), post(c, auth, backup))
        assert sorted(r.status_code for r in race) == [200, 409]
        winning = next(i for i, r in enumerate(race) if r.is_success)
        original = (first, backup)[winning]
        receipt = race[winning].json()
        assert receipt["controller"] == "human"
        assert (await post(c, auth, original)).json() == receipt
        assert (await post(c, auth, {**original, "managerId": "other"})).status_code == 409
        await checkpoint(c, auth, stream)
        give_back = {**original, "stepId": uuid4().hex, "direction": "return",
                     "guard": {**original["guard"], "ownerRev": 5}}
        assert (await post(c, auth, {**give_back, "managerId": "other"})).status_code == 409
        async with db.session_factory.begin() as s:
            rows = (await s.scalars(select(WeChatCsCustomer))).all()
            assert [r.stable_contact_id for r in rows if r.human_takeover] == [STABLE]
            assert not (await s.scalar(select(WeChatCsOutboundMessage)))
        await ws.close()
        assert (await post(c, auth, give_back)).status_code == 409
        monkeypatch.setattr(settings, "superbots_handoff_enabled", False)
        assert (await c.get(STEPS + "/" + original["stepId"], headers=auth)).json() == receipt
        assert (await c.get(STEPS + "/" + give_back["stepId"], headers=auth)).status_code == 404
        async with db.session_factory.begin() as s:
            assert (await s.scalar(select(WeChatCsCustomer).where(WeChatCsCustomer.stable_contact_id == STABLE))).human_takeover


async def test_escalation_pins_original_channel_version_and_returns_only_to_same_manager(live_pg_server, monkeypatch):
    monkeypatch.setattr(settings, "superbots_handoff_enabled", True)
    async with setup(live_pg_server, monkeypatch) as (c, auth, _, base, db, _):
        stream, first = await fixture(db, c, auth, base)
        step = {**first, "stepId": uuid4().hex, "managerId": uuid4().hex, "channel": "workspace",
                "guard": {**first["guard"], "takeoverVersion": 2, "ownerRev": 4}}
        assert (await post(c, auth, step)).status_code == 409
        assert (await post(c, auth, {**step, "channelTakeoverVersion": 1})).status_code == 409
        step["channelTakeoverVersion"] = 0
        assert (await post(c, auth, step)).json()["controller"] == "human"
        await checkpoint(c, auth, stream)
        assert (await post(c, auth, first)).status_code == 409
        release = {**step, "direction": "return", "stepId": uuid4().hex,
                   "guard": {**step["guard"], "ownerRev": 6}}
        del release["channelTakeoverVersion"]
        assert (await post(c, auth, {**release, "managerId": first["managerId"]})).status_code == 409
        assert (await post(c, auth, release)).json()["controller"] == "ai"
        async with db.session_factory.begin() as s:
            cust = await s.scalar(select(WeChatCsCustomer).where(WeChatCsCustomer.stable_contact_id == STABLE))
            assert not cust.human_takeover and cust.takeover_version == 3
            assert not (await s.scalar(select(WeChatCsOperatorMessage)))


async def test_reverified_reconnect_keeps_original_manager_and_rejects_old_epoch(live_pg_server, monkeypatch):
    monkeypatch.setattr(settings, "superbots_handoff_enabled", True)
    async with setup(live_pg_server, monkeypatch) as (c, auth, ws, base, db, token):
        _, take = await fixture(db, c, auth, base, duplicate_names=False)
        assert (await post(c, auth, take)).json()["controller"] == "human"
        await ws.close()
        ws2 = await connect(live_pg_server, token)
        try:
            await contact(ws2)
            async with db.session_factory.begin() as s:
                sub = await s.get(ServiceSubscription, base["subscriptionId"], with_for_update=True)
                sub.needs_unread_reconcile = False
            await bind(c, auth, ws2, base)
            epoch = base["delivery"]["epoch"]
            assert epoch > take["guard"]["epoch"]
            async with db.session_factory.begin() as s:
                stream = await s.scalar(select(EventStream).where(EventStream.epoch == epoch))
            await checkpoint(c, auth, stream.id)
            release = {**take, "stepId": uuid4().hex, "direction": "return", "guard": {**take["guard"], "ownerRev": 5}}
            assert (await post(c, auth, release)).json()["detail"] == "HANDOFF_STALE"
            release["guard"]["epoch"] = epoch
            assert (await post(c, auth, {**release, "managerId": "other"})).status_code == 409
            assert (await post(c, auth, release)).json()["controller"] == "ai"
        finally:
            await ws2.close()


async def test_release_blocked_by_pending_or_newer_question(live_pg_server, monkeypatch):
    monkeypatch.setattr(settings, "superbots_handoff_enabled", True)
    async with setup(live_pg_server, monkeypatch) as (c, auth, _, base, db, _):
        stream, take = await fixture(db, c, auth, base)
        assert (await post(c, auth, take)).is_success
        release = {**take, "stepId": uuid4().hex, "direction": "return", "guard": {**take["guard"], "ownerRev": 5}}
        assert (await post(c, auth, release)).status_code == 409
        await checkpoint(c, auth, stream)
        async with db.session_factory.begin() as s:
            cust = await s.scalar(select(WeChatCsCustomer).where(WeChatCsCustomer.stable_contact_id == STABLE))
            pending = WeChatCsOutboundMessage(subscription_id=cust.subscription_id, user_id=cust.user_id,
                client_request_id=uuid4().hex, customer_id=cust.id, customer_name="fixture", status="unknown")
            s.add(pending)
        assert (await post(c, auth, release)).json()["detail"] == "UNVERIFIED_SEND_PENDING"
        async with db.session_factory.begin() as s:
            (await s.get(WeChatCsOutboundMessage, pending.id)).status = "failed"
            sub = await s.get(ServiceSubscription, cust.subscription_id, with_for_update=True)
            event, _ = await append_channel_event(s, sub=sub, customer_id=cust.id, event_type="inbound_message",
                                                  content_text="again", source_msg_id=uuid4().hex)
        await checkpoint(c, auth, stream)
        assert (await post(c, auth, release)).status_code == 409
        new = {**release, "stepId": uuid4().hex, "channelSeq": event.seq, "guard": {**release["guard"], "lastInboundSeq": 2}}
        returned = await post(c, auth, new)
        assert returned.json()["controller"] == "ai"
        assert (await c.get(STEPS + "/" + new["stepId"], headers=auth)).json() == returned.json()
        async with db.session_factory.begin() as s:
            current = await s.get(WeChatCsCustomer, cust.id)
            assert not current.human_takeover and current.takeover_version == 2


async def test_notice_has_independent_gate_and_never_enters_customer_outbox(live_pg_server, monkeypatch):
    monkeypatch.setattr(settings, "superbots_handoff_enabled", True)
    async with setup(live_pg_server, monkeypatch) as (c, auth, ws, base, db, _):
        _, step = await fixture(db, c, auth, base)
        notice = {k: v for k, v in step.items() if k not in ("direction", "stepId", "lookupOnly")}
        notice["noticeId"] = uuid4().hex
        assert (await post(c, auth, notice, "notices")).status_code == 404
        monkeypatch.setattr(settings, "superbots_handoff_notices", True)
        assert (await post(c, auth, {**notice, "channel": "workspace"}, "notices")).status_code == 422
        assert (await post(c, auth, {**notice, "text": "other"}, "notices")).status_code == 422
        task = asyncio.create_task(post(c, auth, notice, "notices"))
        # No actual device action. Refuse any preparation RPC.
        while not task.done():
            try:
                frame = await asyncio.wait_for(receive(ws), 0.2)
                await answer(ws, frame, {"ok": False, "error_code": "NO_DEVICE"})
            except TimeoutError:
                pass
        result = (await task).json()
        assert result["state"] in ("failed", "unknown")
        assert (await post(c, auth, notice, "notices")).json() == result
        assert (await c.get(NOTICES + "/" + notice["noticeId"], headers=auth)).json() == result
        async with db.session_factory.begin() as s:
            assert not (await s.scalar(select(WeChatCsOutboundMessage)))
            assert len((await s.scalars(select(HandoffReceipt))).all()) == 1
            assert len((await s.scalars(select(WeChatCsOperatorMessage))).all()) <= 1


async def test_notice_cutover_fence_survives_pause_and_disabled_switch(live_pg_server, monkeypatch):
    from test_superbots_cutover import configure, get, switch
    monkeypatch.setattr(settings, "superbots_handoff_enabled", True)
    monkeypatch.setattr(settings, "superbots_handoff_notices", True)
    async with setup(live_pg_server, monkeypatch) as (c, auth, ws, base, db, _):
        await configure(monkeypatch, ws, base, db)
        _, step = await fixture(db, c, auth, base)
        notice = {k: v for k, v in step.items() if k not in ("direction", "stepId", "lookupOnly")}
        notice["noticeId"] = uuid4().hex

        async def blocked(**kw):
            response = await post(c, auth, {**notice, **kw}, "notices")
            assert response.status_code == 409 and response.json()["detail"] == "CUTOVER_BLOCKED"
            control = await post(c, auth, {**step, **kw})
            assert control.status_code == 409 and control.json()["detail"] == "CUTOVER_BLOCKED"

        await blocked()
        draining = await switch(c, auth, "draining", await get(c, auth))
        draft = await switch(c, auth, "next_draft", draining)
        await blocked(executionEpoch=draft["executionEpoch"])
        active = await switch(c, auth, "next_auto", draft)
        await blocked()
        await blocked(executionEpoch=draft["executionEpoch"])
        paused = await switch(c, auth, "paused", active)
        await blocked(executionEpoch=active["executionEpoch"])
        monkeypatch.setattr(settings, "superbots_cutover_enabled", False)
        await blocked(executionEpoch=paused["executionEpoch"])
        async with db.session_factory.begin() as s:
            assert not (await s.scalar(select(HandoffReceipt)))
            assert not (await s.scalar(select(WeChatCsOperatorMessage)))


async def test_workbench_step_roundtrip(live_pg_server, monkeypatch):
    import os
    from pathlib import Path
    import pytest
    if not os.getenv("SUPERBOTS_SOURCE"):
        pytest.skip("Set SUPERBOTS_SOURCE to the SB workbench checkout")
    monkeypatch.setattr(settings, "superbots_handoff_enabled", True)
    async with setup(live_pg_server, monkeypatch) as (c, auth, _, base, db, _):
        stream, step = await fixture(db, c, auth, base)
        proc = await asyncio.create_subprocess_exec(
            "node", str(Path(__file__).with_name("handoff_peer.mjs")),
            stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.DEVNULL,
        )
        data = dict(url=live_pg_server["base_url"], token=auth["Authorization"][7:], secret=SECRET, stream=stream, cmd=step)
        try:
            await asyncio.wait_for(proc.communicate(json.dumps(data).encode()), 40)
            assert proc.returncode == 0
        finally:
            if proc.returncode is None:
                proc.kill()
                await proc.wait()
