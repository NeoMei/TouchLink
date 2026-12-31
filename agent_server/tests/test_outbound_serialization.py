"""Device operations with real database transactions and an in-memory phone transport."""
import asyncio
import secrets
from types import SimpleNamespace

import pytest
import pytest_asyncio
from httpx import ASGITransport, AsyncClient
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from app.core.security import hash_secret
from app.db.models import Device, ServiceSubscription, User, WeChatCsCustomer, WeChatCsOutboundMessage
from app.main import create_app
from app.services.wechat_cs_channel import execute_idempotent_outbound_send
from app.services.wechat_ui_locator import device_exec_lock


@pytest_asyncio.fixture
async def channel(tmp_path):
    app = create_app(database_url=f"sqlite+aiosqlite:///{tmp_path}/queue.db", redis_url="",
                     bootstrap_demo=False, start_background_loops=False)
    async with app.router.lifespan_context(app):
        db, hub = app.state.db, app.state.ws_hub
        token = "tl_mcp_" + secrets.token_hex(16)
        did = "fixture-" + secrets.token_hex(6)
        sub = ServiceSubscription(id="sub", user_id="u", service_code="wechat_cs", status="active",
                                  channel_type="device_wechat", wechat_id="fixture01", bound_device_id=did,
                                  mcp_token_hash=hash_secret(token), binding_version=2)
        async with db.session_factory() as session:
            session.add_all([User(id="u", username="fixture"), sub,
                             Device(id=did, owner_user_id="u", status="idle", token_hash=hash_secret(did)),
                             WeChatCsCustomer(id="cust", user_id="u", subscription_id=sub.id, customer_name="fixture",
                                              last_inbound_seq=7)])
            await session.commit()

        methods = []

        async def respond(frame):
            methods.append((frame["method"], device_exec_lock.is_locked(did)))
            hub.resolve_response(did, {"id": frame["id"], "result": {"ok": True, "status": "fixture"}})

        phone = await hub.attach(did, SimpleNamespace(send_json=respond))
        hub.mark_registered(did)
        try:
            async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test",
                                   headers={"X-API-Key": token}) as http:
                yield SimpleNamespace(db=db, hub=hub, sub=sub, did=did, methods=methods, http=http)
        finally:
            await hub.detach(did, phone)


@pytest.mark.asyncio
async def test_pinyin_operations_hold_device_lock_and_release(channel):
    c = channel
    for action, method in [("draft", "Draft"), ("approve", "ApproveSend"), ("cancel", "Cancel")]:
        res = await c.http.post("/api/v1/services/wechat-cs/esp32-pinyin-draft",
                                json={"subscription_id": "sub", "action": action, "draft_id": "local",
                                      "stable_contact_id": "fixture02", "target_text": "示例"})
        assert res.status_code == 200 and res.json()["ok"]
        assert c.methods[-1] == ("wechat.esp32Pinyin" + method, True)
        assert not device_exec_lock.is_locked(c.did)
    assert len(c.methods) == 3


async def _send(c, **kwargs):
    return await execute_idempotent_outbound_send(
        c.db, c.hub, sub=c.sub, customer_name="fixture", reply_text="示例", client_request_id="same", **kwargs,
    )


@pytest.mark.asyncio
@pytest.mark.parametrize("online", [True, False])
async def test_concurrent_request_commit_replays_winner_without_second_send(channel, online):
    c = channel
    if not online:
        await c.hub.detach(c.did, c.hub.get_session(c.did))
    barrier = asyncio.Barrier(2)

    class CommitTogether(AsyncSession):
        async def commit(self):
            if any(isinstance(obj, WeChatCsOutboundMessage) for obj in self.new):
                await asyncio.wait_for(barrier.wait(), 4)
            await super().commit()

    # Both sessions pass the initial read. Let SQLite arbitrate the actual unique constraint.
    c.db.session_factory = async_sessionmaker(c.db.engine, class_=CommitTogether, expire_on_commit=False)
    dispatcher = SimpleNamespace(_device_to_task={c.did: "patrol"})
    replies = await asyncio.gather(_send(c, dispatcher=dispatcher), _send(c, dispatcher=dispatcher))
    assert sorted(r["idempotent_replay"] for r in replies) == [False, True]
    async with c.db.session_factory() as session:
        row = (await session.scalars(select(WeChatCsOutboundMessage))).one()
        assert row.error_code == ("DEVICE_BUSY" if online else "DEVICE_OFFLINE")
        assert row.expected_last_inbound_seq == (7 if online else None)
        assert all(r["outbound"]["id"] == row.id for r in replies)
    assert not c.methods


@pytest.mark.asyncio
async def test_inbound_during_device_queue_wait_cancels_implicit_cursor(channel):
    c = channel
    async with device_exec_lock.serial_hold(c.did, "patrol"):
        task = asyncio.create_task(_send(c))
        async with asyncio.timeout(5):
            while True:
                async with c.db.session_factory() as session:
                    if await session.scalar(select(WeChatCsOutboundMessage.id)):
                        customer = await session.get(WeChatCsCustomer, "cust")
                        customer.last_inbound_seq += 1
                        await session.commit()
                        break
                await asyncio.sleep(0.01)
    result = await asyncio.wait_for(task, 5)
    assert result["error_code"] == "STALE_DRAFT_NEW_INBOUND"
    assert result["outbound"]["status"] == "cancelled_stale"
    assert not c.methods


@pytest.mark.asyncio
@pytest.mark.parametrize("replace_phone", [False, True])
async def test_queued_approval_never_moves_to_another_connection(channel, monkeypatch, replace_phone):
    c = channel
    queued = asyncio.Event()
    hold = device_exec_lock.serial_hold

    def observe_wait(device_id, owner, wait_timeout_sec):
        assert wait_timeout_sec == 15.0
        queued.set()
        return hold(device_id, owner, wait_timeout_sec=2 if replace_phone else 0.1)

    monkeypatch.setattr(device_exec_lock, "serial_hold", observe_wait)
    async with hold(c.did, "patrol"):
        task = asyncio.create_task(c.http.post(
            "/api/v1/services/wechat-cs/esp32-pinyin-draft",
            json={"subscription_id": "sub", "action": "approve", "draft_id": "local",
                  "stable_contact_id": "fixture02", "target_text": "示例"},
        ))
        await asyncio.wait_for(queued.wait(), 3)
        if replace_phone:
            previous = c.hub.get_session(c.did)
            replacement = await c.hub.attach(c.did, previous.websocket)
            c.hub.mark_registered(c.did)
        else:
            res = await asyncio.wait_for(task, 3)
            assert res.status_code == 409 and res.json()["detail"].startswith("DEVICE_BUSY:")
            assert device_exec_lock.current_owner(c.did) == "patrol"
    if replace_phone:
        try:
            res = await asyncio.wait_for(task, 3)
            assert res.status_code == 502 and res.json()["detail"].startswith("ESP32_PINYIN_RPC_FAILED:")
        finally:
            await c.hub.detach(c.did, replacement)
    assert not c.methods
    assert not device_exec_lock.is_locked(c.did)
