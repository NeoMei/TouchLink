"""Signed B12 customer replies over B04. Real PG, loopback HTTP and synthetic WS only."""
import asyncio
import json
from uuid import uuid4

import pytest
from sqlalchemy import select

import test_dispatch as delivery
from app.config import settings
from app.db.models import ServiceSubscription, WeChatCsCustomer, WeChatCsOutboundMessage
from app.services.dispatch import ClaimedPart, digest
from app.services.wechat_ui_locator import device_exec_lock
from test_handoff_bridge import checkpoint, fixture, post
from test_superbots_cutover import auto, configure
from test_wechat_device_assignment import isolated_pg_url, live_pg_server


async def take(monkeypatch, c, auth, ws, cmd, db, *, enable=True, backup=False):
    monkeypatch.setattr(settings, "superbots_handoff_enabled", True)
    if enable:
        monkeypatch.setattr(settings, "superbots_manager_replies", True)
    await configure(monkeypatch, ws, cmd, db)
    await auto(c, auth, cmd)
    stream, step = await fixture(db, c, auth, cmd)
    step["executionEpoch"] = cmd["delivery"]["executionEpoch"]
    if backup:
        step.update(channel="workspace", channelTakeoverVersion=0)
        step["guard"]["takeoverVersion"] = 2
    result = (await post(c, auth, step)).json()
    assert result["controller"] == "human"
    await checkpoint(c, auth, stream)
    cmd.update(takeoverVersion=step["guard"]["takeoverVersion"], lastInboundSeq=step["channelSeq"],
               manager=dict(handoffId=step["handoffId"], managerId=step["managerId"], proofRef=result["proofRef"]))
    return step


@pytest.mark.parametrize("backup", [False, True])
async def test_authorized_manager_preserves_control_and_recovers_original(live_pg_server, monkeypatch, backup):
    async with delivery.setup(live_pg_server, monkeypatch) as (c, auth, ws, cmd, db, _):
        step = await take(monkeypatch, c, auth, ws, cmd, db, backup=backup)
        bare = {k: v for k, v in cmd.items() if k != "manager"}
        # The extra authority does not change any previously issued batch hash.
        original = ClaimedPart.model_validate_json(json.dumps(bare))
        old = original.model_dump(mode="json")
        for key in ("manager", "text", "attachment", "assetId", "part", "requestId", "sendId", "challengeRef"):
            old.pop(key)
        for key in ("snapshotDigest", "snapshotRef"):
            old["delivery"].pop(key)
        assert original.batch() == digest(old)
        assert (await delivery.post(c, auth, bare)).status_code == 409
        for change in [dict(managerId="other"), dict(handoffId="other"), dict(proofRef="f"*48)]:
            invalid = {**cmd, "manager": {**cmd["manager"], **change}}
            assert (await delivery.post(c, auth, invalid)).status_code == 409
        assert (await delivery.post(c, auth, {**cmd, "lastInboundSeq": cmd["lastInboundSeq"]+1})).status_code == 409
        assert (await delivery.post(c, auth, {**cmd, "partCount": 2})).status_code == 422
        assert (await delivery.post(c, auth, delivery.new_part(cmd, media=True))).status_code == 422
        monkeypatch.setattr(settings, "superbots_manager_replies", False)
        assert (await delivery.post(c, auth, cmd)).status_code == 409
        monkeypatch.setattr(settings, "superbots_manager_replies", True)
        pending, frame = await delivery.submit(c, auth, cmd, ws)
        assert frame["method"] == "wechat.dispatchText"
        assert frame["params"]["expected_stable_contact_id"] == delivery.STABLE
        assert cmd["manager"]["proofRef"] not in str(frame)
        await delivery.answer(ws, frame, {})
        assert (await pending).json()["proof"]["kind"] == "unknown"
        release = {**step, "direction": "return", "stepId": uuid4().hex}
        assert (await post(c, auth, release)).json()["detail"] == "UNVERIFIED_SEND_PENDING"
        assert (await delivery.post(c, auth, cmd)).json()["proof"]["kind"] == "unknown"
        monkeypatch.setattr(settings, "superbots_manager_replies", False)
        task = asyncio.create_task(c.get(delivery.path(cmd), headers=auth))
        lookup = await delivery.receive(ws)
        assert lookup["method"] == "wechat.dispatchLookup"
        await delivery.answer(ws, lookup, delivery.observation(frame))
        assert (await task).json()["proof"]["kind"] == "observed"
        async with db.session_factory.begin() as session:
            outbound, = (await session.scalars(select(WeChatCsOutboundMessage))).all()
            customer = await session.get(WeChatCsCustomer, outbound.customer_id)
            assert customer.human_takeover and customer.takeover_version == cmd["takeoverVersion"]
            assert outbound.actor == "human_operator" and outbound.status == "ui_displayed"
        assert (await post(c, auth, release)).json()["controller"] == "ai"
        monkeypatch.setattr(settings, "superbots_manager_replies", True)
        new = delivery.successor(cmd)
        new["takeoverVersion"] += 1
        assert (await delivery.post(c, auth, new)).status_code == 409


async def test_unarmed_take_does_not_inherit_later_enablement(live_pg_server, monkeypatch):
    async with delivery.setup(live_pg_server, monkeypatch) as (c, auth, ws, cmd, db, _):
        await take(monkeypatch, c, auth, ws, cmd, db, enable=False)
        monkeypatch.setattr(settings, "superbots_manager_replies", True)
        assert (await delivery.post(c, auth, cmd)).json()["detail"] == "MANAGER_CHANGED"


async def test_rebind_between_reservation_and_device_guard_prevents_rpc(live_pg_server, monkeypatch):
    async with delivery.setup(live_pg_server, monkeypatch) as (c, auth, ws, cmd, db, _):
        await take(monkeypatch, c, auth, ws, cmd, db)
        async with device_exec_lock.serial_hold("phone", "test-manager-rebind"):
            pending = asyncio.create_task(delivery.post(c, auth, cmd))
            async with asyncio.timeout(5):
                while True:
                    async with db.session_factory.begin() as session:
                        if await session.scalar(select(WeChatCsOutboundMessage.id)):
                            sub = await session.get(ServiceSubscription, cmd["subscriptionId"], with_for_update=True)
                            cfg = sub.channel_config_json
                            sub.channel_config_json = {**cfg, "operator_relay": {
                                **cfg["operator_relay"], "operator_wechat_id": "wxid_other_operator"}}
                            break
                    await asyncio.sleep(0.01)
        assert (await asyncio.wait_for(pending, 3)).json()["proof"]["kind"] == "unknown"
        with pytest.raises(TimeoutError):
            await asyncio.wait_for(ws.recv(), 0.1)
