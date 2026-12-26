from __future__ import annotations

from datetime import datetime, timedelta, timezone
from typing import Any

import pytest

from app.core.security import hash_secret
from app.db.models import Device, ServiceSubscription, User
from app.db.session import DatabaseManager
from app.gateway.ws_hub import DeviceWsHub
from app.services.wechat_cs_channel import (
    clear_persisted_permanent_verifications_on_sub,
    evaluate_subscription_wechat_login_state,
    record_device_chat_live_event,
    record_device_contact_verified_event,
    rehydrate_device_permanent_verifications,
)
from app.services.wechat_operator_relay import update_operator_relay_config
from app.services.wechat_verified_chat_prepare import (
    VERIFIED_CHAT_PREPARE_CAPABILITY,
    verify_hub_contact_credential,
)


class _DummyWs:
    async def send_json(self, payload: dict[str, Any]) -> None:
        return None

    async def close(self, code: int = 1000, reason: str = "") -> None:
        return None


REAL_OCR_CAPS = [
    "intent",
    "a11y",
    "wechat_clone_isolation",
    "wechat_in_app_account_check",
    "wechat_stable_contact_id",
    "wechat_contact_profile_verify",
    "wechat_managed_profile_v1",
    "wechat_scoped_ingress_v1",
    VERIFIED_CHAT_PREPARE_CAPABILITY,
]


@pytest.mark.asyncio
async def test_permanent_multi_contact_verifications_survive_time_reconnect_and_server_restart(tmp_path):
    db_file = tmp_path / "perm_verify.sqlite3"
    db = DatabaseManager(f"sqlite+aiosqlite:///{db_file}")
    await db.init_db()

    clock = {"now": datetime(2026, 12, 26, 12, 0, 0, tzinfo=timezone.utc)}
    dev_id = "touchlink-perm-dev-01"
    tok_hash = hash_secret("dev_secret_token_01")

    try:
        async with db.session_factory() as session:
            user = User(
                id="usr_perm_1",
                username="neomei_perm_test",
                email="perm@example.com",
                display_name="梅雪峰",
                status="active",
            )
            dev = Device(
                id=dev_id,
                owner_user_id=user.id,
                token_hash=tok_hash,
                device_type="phone",
                model_name="OnePlus",
                status="idle",
                capabilities=list(REAL_OCR_CAPS),
            )
            sub = ServiceSubscription(
                id="sub_perm_1",
                user_id=user.id,
                service_code="wechat_cs",
                channel_type="device_wechat",
                status="active",
                bound_device_id=dev_id,
                wechat_account_name="梅雪峰",
                wechat_id="neomei",
                wechat_clone_slot="primary",
                binding_version=3,
                channel_config_json={
                    "operator_relay": {
                        "enabled": True,
                        "operator_id": "op_DianDianMusic",
                        "operator_display_name": "点点",
                        "operator_wechat_id": "DianDianMusic",
                        "binding_state": "bound",
                        "identity_confidence": "verified_device",
                        "stable_contact_id_verified": True,
                        "relay_binding_version": 1,
                    }
                },
            )
            session.add_all([user, dev, sub])
            await session.commit()

        hub1 = DeviceWsHub(now_fn=lambda: clock["now"])
        sess1 = await hub1.attach(dev_id, _DummyWs(), authenticated=True, auth_token_hash=tok_hash)
        assert hub1.mark_registered(dev_id, capabilities=list(REAL_OCR_CAPS), session=sess1)

        # 1. Verify Customer (酷客 / quukk2026) and Operator (点点 / DianDianMusic) once
        cust_res = await record_device_contact_verified_event(
            db,
            hub1,
            device_id=dev_id,
            payload={
                "subscription_id": "sub_perm_1",
                "binding_version": 3,
                "pkg": "com.tencent.mm",
                "role": "customer",
                "clone_slot": "primary",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "neomei",
                "stable_contact_id": "quukk2026",
                "stable_contact_id_verified": True,
                "contact_display_name": "酷客",
                "contact_profile_title": "酷客",
                "inbound_confirmed": True,
                "source_proof": "media_projection_contact_profile",
                "capture_consent_mode": "explicit_one_time_user_consent",
                "identity_confidence": "verified_device",
                "verification_id": "local_vfy_cust_1",
                "dedupe_key": "perm_cust_1",
            },
        )
        assert cust_res["ok"] is True
        assert cust_res["contact_verification_expires_at"] is None
        cust_ctv = cust_res["contact_verification_id"]
        assert cust_ctv.startswith("ctv_")

        mgr_res = await record_device_contact_verified_event(
            db,
            hub1,
            device_id=dev_id,
            payload={
                "subscription_id": "sub_perm_1",
                "binding_version": 3,
                "pkg": "com.tencent.mm",
                "role": "manager",
                "clone_slot": "primary",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "neomei",
                "stable_contact_id": "DianDianMusic",
                "stable_contact_id_verified": True,
                "contact_display_name": "点点",
                "contact_profile_title": "点点",
                "inbound_confirmed": True,
                "source_proof": "media_projection_contact_profile",
                "capture_consent_mode": "explicit_one_time_user_consent",
                "identity_confidence": "verified_device",
                "verification_id": "local_vfy_mgr_1",
                "dedupe_key": "perm_mgr_1",
            },
        )
        assert mgr_res["ok"] is True
        assert mgr_res["contact_verification_expires_at"] is None
        mgr_ctv = mgr_res["contact_verification_id"]
        assert mgr_ctv.startswith("ctv_")

        # 2. Advance clock by 30 days (>900s) + disconnect & reconnect WebSocket -> BOTH remain valid!
        clock["now"] += timedelta(days=30)
        await hub1.detach(dev_id, sess1)

        async with db.session_factory() as session:
            sub_row = await session.get(ServiceSubscription, "sub_perm_1")
            dev_row = await session.get(Device, dev_id)
            offline_state = evaluate_subscription_wechat_login_state(dev_row, hub1, sub_row)
            assert offline_state["wechat_login_state"] == "unknown"

        sess2 = await hub1.attach(dev_id, _DummyWs(), authenticated=True, auth_token_hash=tok_hash)
        assert hub1.mark_registered(dev_id, capabilities=list(REAL_OCR_CAPS), session=sess2)

        async with db.session_factory() as session:
            sub_row = await session.get(ServiceSubscription, "sub_perm_1")
            dev_row = await session.get(Device, dev_id)
            online_state = evaluate_subscription_wechat_login_state(dev_row, hub1, sub_row)
            assert online_state["wechat_login_state"] == "logged_in"
            assert online_state["expires_at"] is None
            assert online_state["active_contact_verification_count"] == 2

        # 3. Simulate full touchlink-server restart (fresh DeviceWsHub with empty RAM) + device.register rehydration
        hub2 = DeviceWsHub(now_fn=lambda: clock["now"])
        sess_restarted = await hub2.attach(dev_id, _DummyWs(), authenticated=True, auth_token_hash=tok_hash)
        assert hub2.mark_registered(dev_id, capabilities=list(REAL_OCR_CAPS), session=sess_restarted)
        restored_subs = await rehydrate_device_permanent_verifications(db, hub2, device_id=dev_id)
        assert restored_subs == 1

        # Both customer and manager contact_verification_id credentials work after server restart without re-verifying!
        cust_ok, cust_code, _, _ = verify_hub_contact_credential(
            hub2,
            device_id=dev_id,
            expected_ws_session_id=sess_restarted.ws_session_id,
            contact_verification_id=cust_ctv,
            subscription_id="sub_perm_1",
            binding_version=3,
            verified_wechat_id="neomei",
            stable_contact_id="quukk2026",
            display_name="酷客",
            role="customer",
        )
        assert cust_ok is True and cust_code == ""

        mgr_ok, mgr_code, _, _ = verify_hub_contact_credential(
            hub2,
            device_id=dev_id,
            expected_ws_session_id=sess_restarted.ws_session_id,
            contact_verification_id=mgr_ctv,
            subscription_id="sub_perm_1",
            binding_version=3,
            verified_wechat_id="neomei",
            stable_contact_id="DianDianMusic",
            display_name="点点",
            role="operator",
        )
        assert mgr_ok is True and mgr_code == ""

        live_res = await record_device_chat_live_event(
            db,
            hub2,
            device_id=dev_id,
            payload={
                "subscription_id": "sub_perm_1",
                "binding_version": 3,
                "verified_wechat_id": "neomei",
                "wechat_clone_slot": "primary",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "stable_contact_id_verified": True,
                "identity_confidence": "verified_device",
                "stable_contact_id": "quukk2026",
                "role": "customer",
                "observed_header_title": "酷客",
                "source_proof": "media_projection_verified_live_chat",
                "capture_consent_mode": "explicit_one_time_user_consent",
                "source_msg_id": "msg_after_restart_1",
                "dedupe_key": "msg_after_restart_1",
                "content_text": "重启后无需重新核验也能收消息",
                "occurred_at": "2027-01-25T12:05:00Z",
                "direction": "inbound",
                "is_group": False,
                "contact_verification_id": cust_ctv,
            },
        )
        assert live_res["ok"] is True and live_res["accepted"] is True

        # 4. Binding version change invalidates persisted verifications so stale records cannot rehydrate
        async with db.session_factory() as session:
            sub_row = await session.get(ServiceSubscription, "sub_perm_1")
            sub_row.binding_version = 4
            clear_persisted_permanent_verifications_on_sub(sub_row)
            await session.commit()
        hub2.clear_wechat_verifications(subscription_id="sub_perm_1")

        hub3 = DeviceWsHub(now_fn=lambda: clock["now"])
        sess_v4 = await hub3.attach(dev_id, _DummyWs(), authenticated=True, auth_token_hash=tok_hash)
        assert hub3.mark_registered(dev_id, capabilities=list(REAL_OCR_CAPS), session=sess_v4)
        assert await rehydrate_device_permanent_verifications(db, hub3, device_id=dev_id) == 0
        assert hub3.get_wechat_contact_verification(dev_id, cust_ctv) is None
        assert hub3.get_wechat_contact_verification(dev_id, mgr_ctv) is None
    finally:
        await db.engine.dispose()
