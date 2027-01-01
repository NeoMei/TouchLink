from datetime import timedelta
import secrets

import pytest
from httpx import ASGITransport, AsyncClient
import asyncio
import uvicorn
import websockets
from test_wechat_device_assignment import _free_port, _ws_register

from app.main import create_app

from app.db.models import Device, PendingPhone, utcnow
from app.core.security import hash_secret
from test_task_platform_unihub import FakeUniHubClient
from test_wechat_cs_superbots_consent import _make_app_for_backend, isolated_pg_url


@pytest.mark.asyncio
@pytest.mark.parametrize("backend", ["postgres", "sqlite"])
async def test_enroll_claim_and_retry(backend, tmp_path, isolated_pg_url):
    app = _make_app_for_backend(backend, tmp_path, isolated_pg_url)
    app.state.unihub = FakeUniHubClient()
    enroll = "/api/v1/auth/phone-enrollment"
    exchange = "/api/v1/auth/unihub/device-exchange"
    install = {"installation_key": secrets.token_hex(32)}
    auth = {"unihub_access_token": "uh_dev_tok_publisher"}
    async with app.router.lifespan_context(app):
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            r = await client.post(enroll, json=install)
            assert r.status_code == 200
            did = r.json()["device_id"]
            assert r.json() == {"state": "pending_owner", "device_id": did, "online": False}
            assert (await client.post(enroll, json=install)).json() == r.json()
            async with app.state.db.session_factory() as session:
                assert await session.get(Device, did) is None
                pending = await session.get(PendingPhone, did)
                pending.expires_at = utcnow() - timedelta(seconds=5)
                await session.commit()
            claim = dict(auth, **install, device_id=did)
            assert (await client.post(exchange, json=claim)).status_code == 409
            assert (await client.post(enroll, json=install)).json() == r.json()
            assert (await client.post(exchange, json=dict(auth, device_id=did))).status_code == 403
            accepted = await client.post(exchange, json=claim)
            assert accepted.status_code == 200, accepted.text
            device = accepted.json()["device"]
            assert device["device_id"] == did and device["device_token"]
            assert (await client.post(enroll, json=install)).json()["state"] == "registered"
            other = dict(claim, unihub_access_token="uh_dev_tok_worker")
            assert (await client.post(exchange, json=other)).status_code == 409
            async with app.state.db.session_factory() as session:
                assert await session.get(PendingPhone, did) is None
                phone = await session.get(Device, did)
                assert phone.device_type == "phone" and phone.status == "offline"
                assert phone.token_hash == hash_secret(device["device_token"])
                assert phone.owner_user_id == accepted.json()["user"]["id"]
            assert (await client.post(enroll, json={"mac":"A8:12:34:56:78:90"})).status_code == 422


@pytest.mark.asyncio
async def test_account_confirmation_required_for_websocket(isolated_pg_url):
    app = create_app(
        database_url=isolated_pg_url, redis_url="", bootstrap_demo=True, start_background_loops=False,
    )
    app.state.unihub = FakeUniHubClient()
    install = {"installation_key": secrets.token_hex(32)}
    port = _free_port()
    server = uvicorn.Server(uvicorn.Config(app, host="127.0.0.1", port=port, log_level="error"))
    task = asyncio.create_task(server.serve())
    try:
        async with asyncio.timeout(15):
            while not server.started:
                await asyncio.sleep(0.03)
            async with AsyncClient(base_url=f"http://127.0.0.1:{port}") as client:
                path = "/api/v1/auth/phone-enrollment"
                did = (await client.post(path, json=install)).json()["device_id"]
                url = f"ws://127.0.0.1:{port}/ws/v1/device"
                with pytest.raises(websockets.exceptions.InvalidStatus):
                    async with websockets.connect(f"{url}?device_id={did}"):
                        pytest.fail("a pending installation cannot receive commands")
                auth = {"unihub_access_token": "uh_dev_tok_worker"}
                exchange = "/api/v1/auth/unihub/device-exchange"
                result = await client.post(exchange, json=dict(auth, **install, device_id=did))
                token = result.json()["device"]["device_token"]
                assert (await client.post(exchange, json=auth)).json()["device"]["device_id"] != did
                ws, ack = await _ws_register(url, did, token, capabilities=["intent", "a11y"])
                try:
                    assert ack["result"]["ok"] is True
                    assert (await client.post(path, json=install)).json()["online"] is True
                finally:
                    await ws.close()
    finally:
        server.should_exit = True
        await asyncio.wait_for(task, 8)
