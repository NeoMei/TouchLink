from __future__ import annotations

from datetime import timedelta
from pathlib import Path

import httpx
import pytest
from httpx import ASGITransport, AsyncClient
from sqlalchemy import select

from app.api.v1.auth_unihub import _ensure_user_device
from app.db.models import Device, ServiceSubscription, User, WeChatCsCustomer, WeChatCsOutboundMessage, utcnow
from app.main import create_app
from app.services.unihub_client import UniHubClient, UniHubError
from app.services.wechat_cs_engine import is_valid_wechat_id as engine_is_valid_wechat_id
from app.services.wechat_cs_superbots import is_valid_wechat_id as sb_is_valid_wechat_id
from app.services.wechat_operator_relay import confirm_operator_pairing, issue_operator_pairing


@pytest.mark.asyncio
async def test_personal_device_isolated_from_tenant_api_and_second_phone_no_hijack(tmp_path: Path):
    db_path = tmp_path / "audit_iso.db"
    app = create_app(
        database_url=f"sqlite+aiosqlite:///{db_path}",
        redis_url="",
        bootstrap_demo=True,
        start_background_loops=False,
    )
    async with app.router.lifespan_context(app):
        async with app.state.db.session_factory() as session:
            user = User(
                unihub_user_id="uh_personal_01",
                username="personal_u1",
                display_name="Personal U1",
                role="user",
            )
            session.add(user)
            await session.flush()
            first = await _ensure_user_device(
                session, user=user, preferred_device_id="tl-phone-1", model_name="Phone1"
            )
            first_tok_hash = (await session.get(Device, "tl-phone-1")).token_hash
            # Signing in on a second phone with a distinct unused preferred_device_id must NOT hijack phone-1
            second = await _ensure_user_device(
                session, user=user, preferred_device_id="tl-phone-2", model_name="Phone2"
            )
            await session.commit()
            assert first["device_id"] == "tl-phone-1"
            assert second["device_id"] == "tl-phone-2"
            assert (await session.get(Device, "tl-phone-1")).token_hash == first_tok_hash

        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            # Tenant API key must NEVER see or control personal user-owned devices (tenant_id=None, owner_user_id!=None)
            res = await client.get("/api/v1/devices", headers={"X-API-Key": "tk_demo_local_dev_key"})
            assert res.status_code == 200
            dev_ids = {d["device_id"] for d in res.json()}
            assert "tl-phone-1" not in dev_ids
            assert "tl-phone-2" not in dev_ids

            pause_res = await client.post("/api/v1/devices/tl-phone-1/pause", headers={"X-API-Key": "tk_demo_local_dev_key"})
            assert pause_res.status_code == 404


@pytest.mark.asyncio
async def test_startup_reaper_marks_inflight_accepted_outbound_as_unknown(tmp_path: Path):
    db_path = tmp_path / "audit_reaper.db"
    app = create_app(
        database_url=f"sqlite+aiosqlite:///{db_path}",
        redis_url="",
        bootstrap_demo=False,
        start_background_loops=False,
    )
    async with app.router.lifespan_context(app):
        async with app.state.db.session_factory() as session:
            user = User(unihub_user_id="uh_r1", username="reaper_u", display_name="R", role="user")
            session.add(user)
            await session.flush()
            sub = ServiceSubscription(user_id=user.id, service_code="wechat_cs", status="active")
            session.add(sub)
            await session.flush()
            cust = WeChatCsCustomer(subscription_id=sub.id, user_id=user.id, customer_name="C1")
            session.add(cust)
            await session.flush()
            out = WeChatCsOutboundMessage(
                subscription_id=sub.id,
                user_id=user.id,
                client_request_id="req_inflight_1",
                customer_id=cust.id,
                customer_name="C1",
                reply_text="hello",
                status="accepted",
                delivery_confidence="accepted_only",
            )
            session.add(out)
            await session.commit()
            out_id = out.id

        await app.state.dispatcher.reconcile_orphaned_tasks()

        async with app.state.db.session_factory() as session:
            refreshed = await session.get(WeChatCsOutboundMessage, out_id)
            assert refreshed is not None
            assert refreshed.status == "unknown"
            assert refreshed.delivery_confidence == "unknown"
            assert refreshed.error_code == "SERVER_RESTARTED_SEND_UNKNOWN"


@pytest.mark.asyncio
async def test_stale_heartbeat_sweep_emits_device_offline_and_needs_reconcile(tmp_path: Path):
    db_path = tmp_path / "audit_stale_hb.db"
    app = create_app(
        database_url=f"sqlite+aiosqlite:///{db_path}",
        redis_url="",
        bootstrap_demo=False,
        start_background_loops=False,
    )
    async with app.router.lifespan_context(app):
        async with app.state.db.session_factory() as session:
            user = User(unihub_user_id="uh_hb1", username="hb_u", display_name="HB", role="user")
            session.add(user)
            await session.flush()
            dev = Device(id="dev-stale-1", owner_user_id=user.id, token_hash="h", status="idle")
            session.add(dev)
            sub = ServiceSubscription(
                user_id=user.id,
                service_code="wechat_cs",
                status="active",
                bound_device_id="dev-stale-1",
                needs_unread_reconcile=False,
            )
            session.add(sub)
            await session.commit()
            sub_id = sub.id

        class _DummyWs:
            async def close(self, code=1000, reason=""):
                pass

        sess = await app.state.ws_hub.attach("dev-stale-1", _DummyWs())
        sess.last_seen = utcnow() - timedelta(seconds=600)

        await app.state.dispatcher._sweep_stale_devices()

        async with app.state.db.session_factory() as session:
            sub_after = await session.get(ServiceSubscription, sub_id)
            dev_after = await session.get(Device, "dev-stale-1")
            assert dev_after is not None and dev_after.status == "offline"
            assert sub_after is not None
            assert sub_after.needs_unread_reconcile is True
            assert sub_after.last_device_disconnect_at is not None


@pytest.mark.asyncio
async def test_unihub_client_maps_httpx_errors_and_wechat_id_validators_match(monkeypatch):
    async def fail_timeout(client, url, **kwargs):
        raise httpx.ReadTimeout("timed out")

    async def fail_connect(client, url, **kwargs):
        raise httpx.ConnectError("unreachable")

    uh = UniHubClient(origin="https://unihub.test", app_id="app-1")
    monkeypatch.setattr(httpx.AsyncClient, "get", fail_timeout)
    with pytest.raises(UniHubError) as exc1:
        await uh.native_get_methods()
    assert exc1.value.status_code == 504
    assert exc1.value.error_code == "unihub_timeout"

    monkeypatch.setattr(httpx.AsyncClient, "get", fail_connect)
    with pytest.raises(UniHubError) as exc2:
        await uh.native_get_methods()
    assert exc2.value.status_code == 502
    assert exc2.value.error_code == "unihub_unreachable"

    for sample in ("1234abcd", "wxid_abc123", "quukk2026", "none", "bad-", "ab", "foo*bar"):
        assert engine_is_valid_wechat_id(sample) == sb_is_valid_wechat_id(sample)


@pytest.mark.asyncio
async def test_confirm_operator_pairing_preserves_matching_operator_permanent_verification(tmp_path: Path):
    db_path = tmp_path / "audit_op_perm.db"
    app = create_app(
        database_url=f"sqlite+aiosqlite:///{db_path}",
        redis_url="",
        bootstrap_demo=False,
        start_background_loops=False,
    )
    async with app.router.lifespan_context(app):
        async with app.state.db.session_factory() as session:
            user = User(unihub_user_id="uh_op1", username="op_u", display_name="OP", role="user")
            session.add(user)
            await session.flush()
            sub = ServiceSubscription(
                user_id=user.id,
                service_code="wechat_cs",
                status="active",
                bound_device_id="dev-op-1",
                wechat_id="wx_main_01",
                binding_version=2,
                channel_config_json={
                    "operator_relay": {
                        "enabled": True,
                        "binding_state": "unbound",
                        "relay_binding_version": 1,
                    },
                    "permanent_verifications": {
                        "binding_version": 2,
                        "device_id": "dev-op-1",
                        "verified_wechat_id": "wx_main_01",
                        "wechat_clone_slot": "primary",
                        "contacts": {
                            "customer:wx_cust_1": {
                                "contact_verification_id": "ctv_c1",
                                "stable_contact_id": "wx_cust_1",
                                "contact_display_name": "客户A",
                                "live_role": "customer",
                            },
                            "operator:wx_mgr_1": {
                                "contact_verification_id": "ctv_op1",
                                "stable_contact_id": "wx_mgr_1",
                                "contact_display_name": "经理A",
                                "live_role": "operator",
                            },
                        },
                    }
                },
            )
            session.add(sub)
            await session.flush()
            pairing, _, _ = await issue_operator_pairing(
                session,
                sub=sub,
                ws_hub=app.state.ws_hub,
                expected_operator_display_name="经理A",
                expected_operator_wechat_id="wx_mgr_1",
            )
            pairing.status = "device_verified"
            pairing.observed_sender_name = "经理A"
            pairing.observed_sender_wechat_id = "wx_mgr_1"
            pairing.observed_stable_contact_key = "wx_mgr_1"
            pairing.observed_clone_slot = "primary"
            pairing.observed_wechat_id = "wx_main_01"
            pairing.observed_device_id = "dev-op-1"
            pairing.observed_identity_confidence = "verified_device"
            pairing.real_device_verified = True
            pairing.verified_at = utcnow()
            pairing.test_notice_status = "ui_displayed"
            pairing.test_notice_id = "ntc_test_1"
            await session.flush()

            await confirm_operator_pairing(
                session,
                sub=sub,
                pairing_id=pairing.id,
                admin_confirmed_receipt=True,
            )
            contacts = sub.channel_config_json["permanent_verifications"]["contacts"]
            assert "customer:wx_cust_1" in contacts
            assert "operator:wx_mgr_1" in contacts
