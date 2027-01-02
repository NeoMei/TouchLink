import hashlib
from datetime import datetime, timedelta, timezone
from types import SimpleNamespace

import pytest

from app.db.models import (
    Device,
    ServiceSubscription,
    User,
    WeChatCsChannelGrant,
    WeChatCsCustomer,
    WeChatCsDeviceAuthorization,
    WeChatCsManagedDeviceAssignment,
    WeChatCsOperatorCommand,
    WeChatCsOutboundMessage,
    WeChatCsRelaySession,
)
from app.db.session import DatabaseManager
from app.services import wechat_cs_channel as channel
from app.services.wechat_cs_device_assignment import (
    compute_reconcile_epoch,
    resolve_device_managed_profile,
    reconcile_tail_proofs,
)


def _registered_hub():
    return SimpleNamespace(
        get_session=lambda _did: SimpleNamespace(
            registered=True,
            capabilities=["wechat_managed_profile_v1"],
            supported_methods=["wechat.verifiedSendReply"],
        ),
        is_connected=lambda _did: True,
    )


def _base_perm_config(*, device_id="dev_rec", binding_version=2, wechat_id="neomei", contacts=None):
    return {
        "operator_relay": {"enabled": True, "binding_state": "bound", "operator_wechat_id": "DianDianMusic",
                           "stable_contact_id_verified": True},
        "permanent_verifications": {
            "binding_version": binding_version,
            "device_id": device_id,
            "verified_wechat_id": wechat_id,
            "contacts": contacts
            if contacts is not None
            else {
                "customer:quukk2026": {
                    "contact_verification_id": "ctv_cust_1",
                    "stable_contact_id": "quukk2026",
                    "contact_display_name": "酷客",
                    "live_role": "customer",
                    "source_proof": "media_projection_contact_profile",
                },
                "operator:DianDianMusic": {
                    "contact_verification_id": "ctv_mgr_1",
                    "stable_contact_id": "DianDianMusic",
                    "contact_display_name": "点点",
                    "live_role": "operator",
                    "source_proof": "media_projection_contact_profile",
                },
            },
        }
    }


@pytest.mark.asyncio
async def test_managed_profile_exposes_reconcile_state_and_epoch():
    db = DatabaseManager("sqlite+aiosqlite:///:memory:")
    await db.init_db()
    t_recon = datetime(2026, 12, 31, 9, 40, 0, tzinfo=timezone.utc)
    try:
        async with db.session_factory() as s:
            u = User(id="u_rec", username="rec", role="user", status="active")
            d = Device(
                id="dev_rec",
                owner_user_id="u_rec",
                token_hash="tok_rec",
                status="idle",
                android_api=35,
                capabilities=["intent", "a11y", "wechat_managed_profile_v1"],
            )
            sub = ServiceSubscription(
                id="sub_rec",
                user_id="u_rec",
                service_code="wechat_cs",
                status="active",
                mode="external_mcp",
                external_reply_only=True,
                channel_type="device_wechat",
                bound_device_id="dev_rec",
                wechat_id="neomei",
                wechat_account_name="梅雪峰",
                wechat_clone_slot="primary",
                binding_version=2,
                needs_unread_reconcile=True,
                last_device_reconnect_at=t_recon,
                channel_config_json=_base_perm_config(),
            )
            auth = WeChatCsDeviceAuthorization(
                id="wca_rec",
                device_code_hash="dch_rec",
                user_code="REC-1234",
                user_id="u_rec",
                subscription_id="sub_rec",
                status="claimed",
                expires_at=t_recon + timedelta(hours=1),
            )
            grant = WeChatCsChannelGrant(
                id="wcg_rec",
                subscription_id="sub_rec",
                active_subscription_id="sub_rec",
                user_id="u_rec",
                authorization_id="wca_rec",
                token_hash="gth_rec",
                binding_version=2,
                bound_device_id="dev_rec",
                wechat_account_name="梅雪峰",
                wechat_id="neomei",
                wechat_clone_slot="primary",
            )
            assign = WeChatCsManagedDeviceAssignment(
                id="asgn_rec",
                subscription_id="sub_rec",
                user_id="u_rec",
                grant_id="wcg_rec",
                device_id="dev_rec",
                active_device_id="dev_rec",
                enabled=True,
                confirmed_primary_only=True,
                binding_version=2,
                wechat_id="neomei",
                wechat_account_name="梅雪峰",
            )
            full_tail = "长" * 160 + "末尾"
            customer = WeChatCsCustomer(
                subscription_id=sub.id, user_id=u.id, customer_name="fixture", stable_contact_id="quukk2026",
                stable_contact_binding_version=2, stable_contact_verified=True, last_reply_text=full_tail,
            )
            s.add_all([u, d, sub, auth, grant, assign, customer])
            await s.commit()

            profile = await resolve_device_managed_profile(
                s,
                device_id="dev_rec",
                expected_token_hash="tok_rec",
            )
            assert profile["enabled"] is True
            assert profile["known_contact_tails"]["quukk2026"] == full_tail[:160]
            assert profile["known_contact_tail_digests"]["quukk2026"] == hashlib.sha256(full_tail.encode()).hexdigest()
            assert profile["needs_unread_reconcile"] is True
            assert profile["reconcile_epoch"] == compute_reconcile_epoch(sub)
            assert profile["reconcile_epoch"].startswith("v2:r:")
            assert {c["stable_contact_id"] for c in profile["permanent_verified_contacts"]} == {
                "quukk2026",
                "DianDianMusic",
            }
    finally:
        await db.close()


@pytest.mark.asyncio
async def test_scoped_reconcile_fail_closed_invariants_and_full_clearance():
    db = DatabaseManager("sqlite+aiosqlite:///:memory:")
    await db.init_db()
    hub = _registered_hub()
    t1 = datetime(2026, 12, 31, 9, 40, 0, tzinfo=timezone.utc)
    try:
        async with db.session_factory() as s:
            u = User(id="u_sc", username="sc", role="user")
            d = Device(id="dev_rec", owner_user_id="u_sc", token_hash="tok", status="online")
            sub = ServiceSubscription(
                id="sub_rec",
                user_id="u_sc",
                service_code="wechat_cs",
                status="active",
                channel_type="device_wechat",
                bound_device_id="dev_rec",
                wechat_id="neomei",
                wechat_clone_slot="primary",
                binding_version=2,
                needs_unread_reconcile=True,
                last_device_reconnect_at=t1,
                channel_config_json=_base_perm_config(),
            )
            s.add_all([u, d, sub])
            await s.commit()
            epoch1 = compute_reconcile_epoch(sub)

        base_payload = {
            "subscription_id": "sub_rec",
            "verified_wechat_id": "neomei",
            "binding_version": 2,
            "android_user_id": 0,
            "wechat_clone_slot": "primary",
            "top_header_clean": False,
            "verified_contacts_clean": True,
            "reconcile_scope": "managed_contacts_complete",
            "reconcile_epoch": epoch1,
            "reconcile_direct_visit": True,
            "reconciled_stable_contact_ids": ["quukk2026", "DianDianMusic"],
        }

        # 1. Legacy P1-03 payload (top_header_clean=False without scoped proof) MUST still fail
        assert not await channel.record_device_home_patrol_clean(
            db,
            hub,
            device_id="dev_rec",
            payload={
                "subscription_id": "sub_rec",
                "verified_wechat_id": "neomei",
                "binding_version": 2,
                "android_user_id": 0,
                "wechat_clone_slot": "primary",
                "top_header_clean": False,
                "verified_contacts_clean": True,
            },
        )

        # 2. Missing reconcile_direct_visit=True -> rejected
        assert not await channel.record_device_home_patrol_clean(
            db, hub, device_id="dev_rec", payload={**base_payload, "reconcile_direct_visit": False}
        )

        # 3. Partial contact coverage (missing operator DianDianMusic) -> rejected
        assert not await channel.record_device_home_patrol_clean(
            db, hub, device_id="dev_rec", payload={**base_payload, "reconciled_stable_contact_ids": ["quukk2026"]}
        )

        # 4. Stale/mismatched reconcile_epoch -> rejected
        assert not await channel.record_device_home_patrol_clean(
            db, hub, device_id="dev_rec", payload={**base_payload, "reconcile_epoch": "v2:r:2026-12-31T08:00:00+00:00"}
        )

        # 5. Spoofed source signals / invalid types -> rejected
        for bad in (
            {"android_user_id": False},
            {"android_user_id": 999},
            {"is_clone": True},
            {"top_header_clean": "false"},
            {"reconciled_stable_contact_ids": ["quukk2026", 123]},
            {"reconcile_scope": "partial"},
        ):
            assert not await channel.record_device_home_patrol_clean(
                db, hub, device_id="dev_rec", payload={**base_payload, **bad}
            )

        async with db.session_factory() as s:
            assert (await s.get(ServiceSubscription, "sub_rec")).needs_unread_reconcile is True

        # 6. Complete direct-visit managed-contact proof with matching epoch -> clears even when top_header_clean=False!
        assert await channel.record_device_home_patrol_clean(
            db, hub, device_id="dev_rec", payload=base_payload
        )
        async with db.session_factory() as s:
            assert (await s.get(ServiceSubscription, "sub_rec")).needs_unread_reconcile is False

        # 7. After a fresh reconnect, epoch advances -> replaying epoch1 MUST be rejected, new epoch succeeds!
        async with db.session_factory() as s:
            sub = await s.get(ServiceSubscription, "sub_rec")
            sub.needs_unread_reconcile = True
            sub.last_device_reconnect_at = t1 + timedelta(minutes=5)
            await s.commit()
            epoch2 = compute_reconcile_epoch(sub)
        assert epoch2 != epoch1

        assert not await channel.record_device_home_patrol_clean(
            db, hub, device_id="dev_rec", payload=base_payload
        )
        assert await channel.record_device_home_patrol_clean(
            db, hub, device_id="dev_rec", payload={**base_payload, "reconcile_epoch": epoch2}
        )
        async with db.session_factory() as s:
            assert (await s.get(ServiceSubscription, "sub_rec")).needs_unread_reconcile is False

        # 8. Empty authoritative permanent_verifications MUST fail-closed on Path B (only Path A can clear)
        async with db.session_factory() as s:
            sub = await s.get(ServiceSubscription, "sub_rec")
            sub.needs_unread_reconcile = True
            sub.channel_config_json = _base_perm_config(contacts={})
            await s.commit()
        assert not await channel.record_device_home_patrol_clean(
            db, hub, device_id="dev_rec", payload={**base_payload, "reconcile_epoch": epoch2}
        )
        async with db.session_factory() as s:
            assert (await s.get(ServiceSubscription, "sub_rec")).needs_unread_reconcile is True
    finally:
        await db.close()


def test_reconcile_scope_is_bound_to_complete_receipts_and_current_operator():
    from app.services.wechat_cs_device_assignment import extract_authoritative_permanent_contacts

    sub = ServiceSubscription(binding_version=2, channel_config_json=_base_perm_config())
    def contacts():
        return extract_authoritative_permanent_contacts(
            sub, device_id="dev_rec", binding_version=2, verified_wechat_id="neomei"
        )

    assert len(contacts()) == 2
    before = compute_reconcile_epoch(sub)
    sub.channel_config_json["operator_relay"]["operator_wechat_id"] = "new_operator"
    assert compute_reconcile_epoch(sub) != before
    assert contacts() == []
    for field, value in (("binding_version", "two"), ("wechat_clone_slot", "clone"), ("contacts", {"unknown": {}})):
        sub.channel_config_json = _base_perm_config()
        sub.channel_config_json["permanent_verifications"][field] = value
        assert contacts() == []
    sub.channel_config_json = _base_perm_config()
    sub.channel_config_json["permanent_verifications"]["contacts"]["customer:quukk2026"]["contact_verification_id"] = "new"
    assert compute_reconcile_epoch(sub) != before


@pytest.mark.asyncio
async def test_terminal_evidence_is_bound_to_latest_round_reply_and_binding():
    db = DatabaseManager("sqlite+aiosqlite:///:memory:")
    await db.init_db()
    now = datetime.now(timezone.utc)
    try:
        async with db.session_factory() as session:
            cfg = _base_perm_config()
            cfg["operator_relay"]["relay_binding_version"] = 3
            sub = ServiceSubscription(
                id="s", user_id="u", service_code="wechat_cs", status="active", channel_type="device_wechat",
                bound_device_id="dev_rec", binding_version=2, wechat_id="neomei", wechat_clone_slot="primary",
                needs_unread_reconcile=True, channel_config_json=cfg,
            )
            shared = dict(subscription_id="s", user_id="u")
            mgr = dict(**shared, binding_version=2, relay_binding_version=3, handle_code="001",
                       identity_confidence="verified_device", customer_id="c")
            proof = "a" * 64
            command = WeChatCsOperatorCommand(
                **mgr, status="executed", command_kind="release", sender_wechat_id="DianDianMusic",
                device_id="dev_rec", source_msg_id="op_" + proof, dedupe_key="liveop:s:op:" + proof,
                clone_slot="primary", created_at=now,
            )
            relay = WeChatCsRelaySession(**mgr, status="released", round_seq=1, client_request_id="r",
                                         customer_name="fixture", closed_at=now)
            customer = WeChatCsCustomer(
                **shared, id="c", stable_contact_id="quukk2026", stable_contact_binding_version=2,
                stable_contact_verified=True, last_reply_text="fixture", last_message_at=now, last_inbound_seq=3,
                takeover_version=7, customer_name="fixture",
            )
            sent = WeChatCsOutboundMessage(
                **shared, expected_binding_version=2, expected_takeover_version=7, expected_last_inbound_seq=3,
                customer_id="c", customer_name="fixture", client_request_id="o", status="ui_displayed",
                delivery_confidence="ui_verified", device_id="dev_rec", reply_text="fixture", completed_at=now,
            )
            session.add_all([User(id="u", username="fixture"), Device(id="dev_rec", owner_user_id="u", token_hash="test"),
                             sub, customer, command, relay, sent])
            await session.commit()
            good = await reconcile_tail_proofs(session, sub)
            assert good == {"DianDianMusic": proof, "quukk2026": hashlib.sha256(b"fixture").hexdigest()}
            from app.db.models import WeChatCsInboundEvent
            newer = WeChatCsInboundEvent(**shared, customer_id="c", device_id="dev_rec", seq=4,
                                         binding_version=2, event_type="notification_hint", created_at=now)
            session.add(newer)
            await session.flush()
            assert "quukk2026" not in await reconcile_tail_proofs(session, sub)
            newer.created_at = now - timedelta(seconds=2)
            await session.flush()
            assert await reconcile_tail_proofs(session, sub) == good
            await session.delete(newer)
            await session.flush()
            epoch = compute_reconcile_epoch(sub, good)
            for obj, attr, bad, removed in (
                (command, "device_id", "other", "DianDianMusic"), (command, "status", "failed", "DianDianMusic"),
                (command, "relay_binding_version", 4, "DianDianMusic"), (relay, "status", "active_takeover", "DianDianMusic"),
                (command, "source_msg_id", "op_" + "b" * 64, "DianDianMusic"),
                (sent, "status", "unknown", "quukk2026"), (sent, "expected_last_inbound_seq", 2, "quukk2026"),
                (sent, "delivery_confidence", "pending", "quukk2026"), (customer, "takeover_version", 8, "quukk2026"),
            ):
                saved = getattr(obj, attr)
                setattr(obj, attr, bad)
                await session.flush()
                reduced = await reconcile_tail_proofs(session, sub)
                assert removed not in reduced and len(reduced) == 1
                assert compute_reconcile_epoch(sub, reduced) != epoch
                setattr(obj, attr, saved)
            session.add(WeChatCsOperatorCommand(**mgr, command_kind="reply", dedupe_key="other",
                                                created_at=now + timedelta(seconds=1)))
            await session.commit()
            assert "DianDianMusic" not in await reconcile_tail_proofs(session, sub)
        assert not await channel.record_device_home_patrol_clean(
            db, _registered_hub(), device_id="dev_rec",
            payload=dict(subscription_id="s", verified_wechat_id="neomei", binding_version=2, android_user_id=0,
                         wechat_clone_slot="primary", top_header_clean=False, verified_contacts_clean=True,
                         reconcile_scope="managed_contacts_complete", reconcile_epoch=epoch,
                         reconcile_direct_visit=True, reconciled_stable_contact_ids=list(good)),
        )
    finally:
        await db.close()


@pytest.mark.asyncio
async def test_inbound_tail_requires_current_uninterrupted_verified_round():
    from app.db.models import WeChatCsInboundEvent
    db = DatabaseManager("sqlite+aiosqlite:///:memory:")
    await db.init_db()
    try:
        async with db.session_factory() as session:
            sub = ServiceSubscription(
                id="s", user_id="u", service_code="wechat_cs", status="active", channel_type="device_wechat",
                bound_device_id="dev_rec", binding_version=2, wechat_id="neomei", wechat_clone_slot="primary",
                needs_unread_reconcile=True, channel_config_json=_base_perm_config(),
            )
            now = datetime.now(timezone.utc)
            texts = ["第一条客户消息", "第二条客户消息", "第三条客户消息"]
            cust = WeChatCsCustomer(
                subscription_id="s", user_id="u", id="c", customer_name="test", stable_contact_id="quukk2026",
                stable_contact_binding_version=2, stable_contact_verified=True, last_message_at=now,
                last_inbound_at=now, last_inbound_seq=3, takeover_version=7, last_incoming_text=texts[-1],
            )
            def event(seq, text):
                return WeChatCsInboundEvent(
                    subscription_id="s", user_id="u", customer_id="c", device_id="dev_rec", seq=seq,
                    binding_version=2, event_type="inbound_message", content_text=text, meta_json={
                        "role": "customer", "takeover_version": 7, "stable_contact_id": "quukk2026",
                        "stable_contact_id_verified": True, "source_proof": "media_projection_verified_live_chat",
                    })
            events = [event(i+1, text) for i, text in enumerate(texts)]
            session.add_all([User(id="u", username="test"), Device(id="dev_rec", owner_user_id="u", token_hash="test"),
                             sub, cust, *events])
            await session.commit()
            proof = await reconcile_tail_proofs(session, sub)
            expected = hashlib.sha256("".join(hashlib.sha256(x.encode()).hexdigest() for x in texts).encode()).hexdigest()
            assert proof["inbound:quukk2026"] == expected
            for obj, field, bad in [(events[1], "device_id", "foreign"), (cust, "takeover_version", 8),
                                    (events[0], "meta_json", dict(events[0].meta_json, is_history=True)),
                                    (cust, "human_takeover", True), (cust, "last_inbound_seq", 4)]:
                before = getattr(obj, field)
                setattr(obj, field, bad)
                await session.flush()
                assert "inbound:quukk2026" not in await reconcile_tail_proofs(session, sub)
                setattr(obj, field, before)
            events[1].event_type = "notification_hint"
            events[1].raw_summary = texts[-1]
            events[1].needs_read_confirm = True
            events[1].meta_json = dict(source_proof="notification_listener_user_handle", real_device=True, android_user_id=0)
            events[1].created_at = now - timedelta(seconds=15)
            events[2].created_at = now
            events[2].meta_json = dict(events[2].meta_json, real_device=True, android_user_id=0)
            await session.flush()
            assert (await reconcile_tail_proofs(session, sub))["live:quukk2026"] == hashlib.sha256(texts[-1].encode()).hexdigest()
            for obj, field, bad in [(events[1], "device_id", "other"), (events[1], "raw_summary", "different"),
                                    (events[1], "created_at", now-timedelta(minutes=4)),
                                    (events[2], "meta_json", dict(events[2].meta_json, history_backfill=True)),
                                    (cust, "human_takeover", True), (events[2], "needs_read_confirm", True)]:
                before = getattr(obj, field)
                setattr(obj, field, bad)
                await session.flush()
                assert "live:quukk2026" not in await reconcile_tail_proofs(session, sub)
                setattr(obj, field, before)
            # A fresh LIVE read after a confirmed device reconnect may corroborate
            # the same text despite width changes in punctuation. Hash the LIVE text.
            notice, live = events[1:]
            notice.raw_summary = "你好，方便吗？请回复"
            live.content_text = cust.last_incoming_text = "你好,方便吗?请回复"
            digest = hashlib.sha256(live.content_text.encode()).hexdigest()

            async def live_digest():
                await session.flush()
                return (await reconcile_tail_proofs(session, sub)).get("live:quukk2026")

            assert await live_digest() == digest
            live.seq = cust.last_inbound_seq = 7
            notice.created_at = now - timedelta(seconds=273)
            assert await live_digest() is None
            markers = []
            for seq, kind in enumerate(("device_offline", "device_online", "resync_required"), 3):
                row = event(seq, "")
                row.event_type = kind
                row.customer_id = None
                row.created_at = now - timedelta(seconds=45-seq)
                markers.append(row)
            session.add_all(markers)
            assert await live_digest() == digest
            for obj, field, bad in [
                (markers[0], "device_id", "other"), (markers[1], "binding_version", 3),
                (markers[2], "event_type", "device_online"), (markers[1], "wechat_clone_slot", "clone"),
                (markers[0], "created_at", now), (notice, "created_at", now-timedelta(seconds=301)),
                (notice, "raw_summary", "你好，方便吗？请回电"), (notice, "raw_summary", "你好，方便吗！请回复"),
                (notice, "raw_summary", "你好，方便吗？ 请回复"),
            ]:
                before = getattr(obj, field)
                setattr(obj, field, bad)
                assert await live_digest() is None
                setattr(obj, field, before)
            for marker in markers:
                marker.created_at -= timedelta(seconds=90)
            assert await live_digest() is None
            for marker in markers:
                marker.created_at += timedelta(seconds=90)
            assert await live_digest() == digest
            intervening = event(6, "other")
            session.add(intervening)
            assert await live_digest() is None
            intervening.event_type = "notification_hint"
            assert await live_digest() is None
            await session.delete(intervening)
            assert await live_digest() == digest
            hint = event(8, "hint")
            hint.event_type = "notification_hint"
            session.add(hint)
            await session.flush()
            assert "live:quukk2026" not in await reconcile_tail_proofs(session, sub)
            assert "inbound:quukk2026" not in await reconcile_tail_proofs(session, sub)
    finally:
        await db.close()


@pytest.mark.asyncio
async def test_live_inbound_dedup_across_repeated_media_and_reconnect_convergence():
    db = DatabaseManager("sqlite+aiosqlite:///:memory:")
    await db.init_db()
    t0 = datetime(2027, 1, 2, 4, 0, 0, tzinfo=timezone.utc)
    try:
        async with db.session_factory() as session:
            u = User(id="u_live", username="live", role="user", status="active")
            d = Device(
                id="dev_rec",
                owner_user_id="u_live",
                token_hash="tok",
                status="idle",
                android_api=35,
                capabilities=["intent", "a11y", "wechat_managed_profile_v1"],
            )
            sub = ServiceSubscription(
                id="sub_live",
                user_id="u_live",
                service_code="wechat_cs",
                status="active",
                mode="external_mcp",
                external_reply_only=True,
                channel_type="device_wechat",
                bound_device_id="dev_rec",
                wechat_id="neomei",
                wechat_account_name="梅雪峰",
                wechat_clone_slot="primary",
                binding_version=2,
                needs_unread_reconcile=True,
                last_device_reconnect_at=t0,
                channel_config_json=_base_perm_config(),
            )
            cust = WeChatCsCustomer(
                id="cust_live",
                subscription_id="sub_live",
                user_id="u_live",
                customer_name="酷客",
                stable_contact_id="quukk2026",
                stable_contact_binding_version=2,
                stable_contact_verified=True,
                is_group=False,
            )
            auth = WeChatCsDeviceAuthorization(
                id="wca_live",
                device_code_hash="dch_live",
                user_code="LIV-1234",
                user_id="u_live",
                subscription_id="sub_live",
                status="claimed",
                expires_at=t0 + timedelta(hours=1),
            )
            grant = WeChatCsChannelGrant(
                id="wcg_live",
                subscription_id="sub_live",
                active_subscription_id="sub_live",
                user_id="u_live",
                authorization_id="wca_live",
                token_hash="gth_live",
                binding_version=2,
                bound_device_id="dev_rec",
                wechat_account_name="梅雪峰",
                wechat_id="neomei",
                wechat_clone_slot="primary",
            )
            assign = WeChatCsManagedDeviceAssignment(
                id="asgn_live",
                subscription_id="sub_live",
                user_id="u_live",
                grant_id="wcg_live",
                device_id="dev_rec",
                active_device_id="dev_rec",
                enabled=True,
                confirmed_primary_only=True,
                wechat_id="neomei",
                wechat_account_name="梅雪峰",
                wechat_clone_slot="primary",
                binding_version=2,
            )
            session.add_all([u, d, sub, cust, auth, grant, assign])
            await session.commit()

        ver_record = {
            "device_id": "dev_rec",
            "subscription_id": "sub_live",
            "binding_version": 2,
            "wechat_clone_slot": "primary",
            "verified_wechat_id": "neomei",
            "stable_contact_id": "quukk2026",
            "contact_display_name": "酷客",
            "live_role": "customer",
            "source_proof": "media_projection_contact_profile",
        }
        hub = SimpleNamespace(
            get_session=lambda _did: SimpleNamespace(
                registered=True,
                closed=False,
                capabilities=["wechat_managed_profile_v1", "wechat_scoped_ingress_v1"],
                supported_methods=["wechat.verifiedSendReply"],
                is_simulated=False,
            ),
            is_connected=lambda _did: True,
            get_wechat_contact_verification=lambda _did, ctv_id, allow_superseded=True: ver_record
            if ctv_id == "ctv_cust_1"
            else None,
            refresh_wechat_login_verification=lambda *_a, **_kw: None,
            clear_wechat_verifications=lambda *_a, **_kw: None,
            invalidate_wechat_contact_verification=lambda *_a, **_kw: None,
        )

        # 1. Reconnect-driven scoped clean converges when all permanent verified contacts are visited.
        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, "sub_live")
            epoch = compute_reconcile_epoch(sub, await reconcile_tail_proofs(session, sub))
        assert await channel.record_device_home_patrol_clean(
            db,
            hub,
            device_id="dev_rec",
            payload={
                "subscription_id": "sub_live",
                "verified_wechat_id": "neomei",
                "binding_version": 2,
                "android_user_id": 0,
                "wechat_clone_slot": "primary",
                "top_header_clean": False,
                "verified_contacts_clean": True,
                "reconcile_scope": "managed_contacts_complete",
                "reconcile_epoch": epoch,
                "reconcile_direct_visit": True,
                "reconciled_stable_contact_ids": ["quukk2026", "DianDianMusic"],
            },
        )

        # 2. Deterministic dedupe_key on media live inbound stops repeat ingestion while allowing distinct follow-ups.
        media_digest = hashlib.sha256(b"sub_live|2|quukk2026|media_only#scr_abc").hexdigest()
        base_live = {
            "subscription_id": "sub_live",
            "binding_version": 2,
            "verified_wechat_id": "neomei",
            "wechat_clone_slot": "primary",
            "android_user_id": 0,
            "is_clone": False,
            "direction": "inbound",
            "is_group": False,
            "role": "customer",
            "stable_contact_id": "quukk2026",
            "stable_contact_id_verified": True,
            "identity_confidence": "verified_device",
            "observed_header_title": "酷客",
            "contact_verification_id": "ctv_cust_1",
            "source_proof": "media_projection_verified_live_chat",
            "source_mode": "real_device_ocr",
            "capture_consent_mode": "explicit_one_time_user_consent",
            "content_text": "客户发来消息：[视频号] 测试摘要",
            "occurred_at": "2027-01-02T04:01:00Z",
            "source_msg_id": f"wcin_live_{media_digest}",
            "dedupe_key": f"auto_live:{media_digest}",
        }
        first = await channel.record_device_chat_live_event(
            db, hub, device_id="dev_rec", payload=base_live
        )
        assert first["ok"] is True and first["deduplicated"] is False
        replay = await channel.record_device_chat_live_event(
            db, hub, device_id="dev_rec", payload={**base_live, "occurred_at": "2027-01-02T04:05:00Z"}
        )
        assert replay["ok"] is True and replay["deduplicated"] is True and replay["seq"] == first["seq"]

        next_digest = hashlib.sha256(b"sub_live|2|quukk2026|notif_1700000002").hexdigest()
        second = await channel.record_device_chat_live_event(
            db,
            hub,
            device_id="dev_rec",
            payload={
                **base_live,
                "source_msg_id": f"wcin_live_{next_digest}",
                "dedupe_key": f"auto_live:{next_digest}",
                "occurred_at": "2027-01-02T04:06:00Z",
            },
        )
        assert second["ok"] is True and second["deduplicated"] is False and second["seq"] > first["seq"]

        async with db.session_factory() as session:
            profile = await resolve_device_managed_profile(session, device_id="dev_rec", now=t0)
            assert profile["needs_unread_reconcile"] is False
            assert profile["known_contact_tails"]["quukk2026"] == "客户发来消息：[视频号] 测试摘要"
    finally:
        await db.close()


@pytest.mark.asyncio
async def test_synthetic_media_tail_proofs_bind_verified_card_bubbles_and_fail_closed():
    from app.db.models import WeChatCsInboundEvent

    db = DatabaseManager("sqlite+aiosqlite:///:memory:")
    await db.init_db()
    try:
        async with db.session_factory() as session:
            now = datetime.now(timezone.utc)
            sub = ServiceSubscription(
                id="s_media",
                user_id="u_m",
                service_code="wechat_cs",
                status="active",
                channel_type="device_wechat",
                bound_device_id="dev_rec",
                binding_version=2,
                wechat_id="neomei",
                wechat_clone_slot="primary",
                needs_unread_reconcile=True,
                channel_config_json=_base_perm_config(),
            )
            summary = "客户发来消息：[视频号] 测试博主的视频"
            reply_txt = "您刚发来的消息已收到，稍后为您确认"
            cust = WeChatCsCustomer(
                subscription_id="s_media",
                user_id="u_m",
                id="c_m",
                customer_name="test",
                stable_contact_id="quukk2026",
                stable_contact_binding_version=2,
                stable_contact_verified=True,
                last_message_at=now,
                last_inbound_at=now,
                last_inbound_seq=6,
                takeover_version=9,
                last_incoming_text=summary,
                last_reply_text=reply_txt,
            )
            sent = WeChatCsOutboundMessage(
                id="wcout_prev",
                subscription_id="s_media",
                user_id="u_m",
                client_request_id="req_prev",
                customer_id="c_m",
                customer_name="test",
                device_id="dev_rec",
                wechat_clone_slot="primary",
                channel_type="device_wechat",
                reply_text=reply_txt,
                expected_binding_version=2,
                expected_takeover_version=9,
                expected_last_inbound_seq=1,
                status="ui_displayed",
                delivery_confidence="ui_verified",
                completed_at=now - timedelta(minutes=10),
            )

            def mk_live(seq: int, text: str, delta_sec: int):
                return WeChatCsInboundEvent(
                    subscription_id="s_media",
                    user_id="u_m",
                    customer_id="c_m",
                    device_id="dev_rec",
                    seq=seq,
                    binding_version=2,
                    event_type="inbound_message",
                    content_text=text,
                    created_at=now - timedelta(seconds=delta_sec),
                    meta_json={
                        "role": "customer",
                        "takeover_version": 9,
                        "stable_contact_id": "quukk2026",
                        "stable_contact_id_verified": True,
                        "source_proof": "media_projection_verified_live_chat",
                        "real_device": True,
                        "android_user_id": 0,
                    },
                )

            hint = WeChatCsInboundEvent(
                subscription_id="s_media",
                user_id="u_m",
                customer_id="c_m",
                device_id="dev_rec",
                seq=2,
                binding_version=2,
                event_type="notification_hint",
                raw_summary="[视频号] 测试博主的视频",
                needs_read_confirm=True,
                created_at=now - timedelta(minutes=5),
                meta_json={
                    "source_proof": "notification_listener_user_handle",
                    "real_device": True,
                    "android_user_id": 0,
                },
            )
            card1 = mk_live(3, "视频卡片标题第一行测试", 280)
            card2 = mk_live(4, "视频卡片正文描述第二行测试内容", 279)
            card3 = mk_live(5, "w 测试博主", 278)
            synth = mk_live(6, summary, 0)
            session.add_all([
                User(id="u_m", username="u_m"),
                Device(id="dev_rec", owner_user_id="u_m", token_hash="tok"),
                sub,
                cust,
                sent,
                hint,
                card1,
                card2,
                card3,
                synth,
            ])
            await session.commit()

            def canon(s: str) -> str:
                return s.replace("\n", "").replace("\r", "").replace("\t", "").replace(" ", "").translate(
                    str.maketrans("，。！？：；（）【】、～〜", ",.!?:;()[],~~")
                )

            def seq_digest(items: list[str]) -> str:
                return hashlib.sha256("".join(hashlib.sha256(canon(t).encode()).hexdigest() for t in items).encode()).hexdigest()

            proofs = await reconcile_tail_proofs(session, sub)
            assert proofs["media_summary:quukk2026"] == hashlib.sha256(summary.encode()).hexdigest()
            assert proofs["media_self:quukk2026"] == hashlib.sha256(canon(reply_txt).encode()).hexdigest()
            expected_seq = seq_digest(["视频卡片标题第一行测试", "视频卡片正文描述第二行测试内容", "w 测试博主"])
            expected_clean_footer_seq = seq_digest(["视频卡片标题第一行测试", "视频卡片正文描述第二行测试内容", "测试博主"])
            assert proofs["media_seq:quukk2026:0"] == expected_seq
            assert proofs["media_seq:quukk2026:1"] == expected_clean_footer_seq
            assert "media_seq:quukk2026:2" not in proofs
            # Without a verified preceding self-reply anchor, media proofs must not be emitted.
            sent.status = "failed"
            await session.flush()
            assert "media_summary:quukk2026" not in await reconcile_tail_proofs(session, sub)
            sent.status = "ui_displayed"
            await session.flush()
            # Appended duplicates and reordered sequences must never match the emitted digest.
            assert expected_seq != seq_digest(["视频卡片标题第一行测试", "视频卡片正文描述第二行测试内容", "w 测试博主", "视频卡片标题第一行测试"])
            assert expected_seq != seq_digest(["视频卡片标题第一行测试", "w 测试博主", "视频卡片正文描述第二行测试内容"])
            epoch_good = compute_reconcile_epoch(sub, proofs)

            # A single-line OCR drift re-read of bubble 0 emits the exact substituted sequence variant without allowing unordered sets.
            drift_line = mk_live(7, "视频卡片标题第一行测式", 10)
            synth.seq = 8
            cust.last_inbound_seq = 8
            await session.flush()
            session.add(drift_line)
            await session.flush()
            drift_proofs = await reconcile_tail_proofs(session, sub)
            emitted_drift = {drift_proofs[f"media_seq:quukk2026:{i}"] for i in range(4) if f"media_seq:quukk2026:{i}" in drift_proofs}
            assert emitted_drift == {
                seq_digest(["视频卡片标题第一行测式", "视频卡片正文描述第二行测试内容", "w 测试博主"]),
                seq_digest(["视频卡片标题第一行测式", "视频卡片正文描述第二行测试内容", "测试博主"]),
                expected_seq,
                expected_clean_footer_seq,
            }
            def edges_digest(head: str, count: int, creator: str) -> str:
                hd = hashlib.sha256(canon(head).encode()).hexdigest()
                fd = hashlib.sha256(canon(creator).encode()).hexdigest()
                return hashlib.sha256(f"{hd}:{count}:{fd}".encode()).hexdigest()

            emitted_edges = {
                drift_proofs[f"media_channels_edges:quukk2026:{i}"]
                for i in range(2)
                if f"media_channels_edges:quukk2026:{i}" in drift_proofs
            }
            assert emitted_edges == {
                edges_digest("视频卡片标题第一行测式", 3, "测试博主"),
                edges_digest("视频卡片标题第一行测试", 3, "测试博主"),
            }
            await session.delete(drift_line)
            await session.flush()

            # Already-clean creator footer still emits media_channels_edges for single-card interior OCR drift.
            card3.content_text = "测试博主"
            await session.flush()
            clean_footer_proofs = await reconcile_tail_proofs(session, sub)
            assert clean_footer_proofs.get("media_channels_edges:quukk2026:0") == edges_digest(
                "视频卡片标题第一行测试", 3, "测试博主"
            )
            card3.content_text = "w 测试博主"
            await session.flush()

            # A verified post-reply text bubble >5s before the card burst (even with an accounted-for notification hint between them) must stay in the ordered proof sequence.
            earlier_text = mk_live(1, "先发一条文字再发视频", 400)
            earlier_hint = WeChatCsInboundEvent(
                subscription_id="s_media",
                user_id="u_m",
                customer_id="c_m",
                device_id="dev_rec",
                seq=2,
                binding_version=2,
                event_type="notification_hint",
                raw_summary="先发一条文字再发视频",
                needs_read_confirm=True,
                created_at=now - timedelta(seconds=390),
                meta_json={
                    "source_proof": "notification_listener_user_handle",
                    "real_device": True,
                    "android_user_id": 0,
                },
            )
            hint.seq = 10
            card1.seq = 11
            card2.seq = 12
            card3.seq = 13
            synth.seq = 14
            cust.last_inbound_seq = 14
            await session.flush()
            session.add_all([earlier_text, earlier_hint])
            earlier_text.seq = 3
            await session.flush()
            multi_burst_proofs = await reconcile_tail_proofs(session, sub)
            assert multi_burst_proofs["media_seq:quukk2026:0"] == seq_digest(
                ["先发一条文字再发视频", "视频卡片标题第一行测试", "视频卡片正文描述第二行测试内容", "w 测试博主"]
            )
            assert "media_channels_edges:quukk2026:0" not in multi_burst_proofs
            await session.delete(earlier_text)
            await session.delete(earlier_hint)
            await session.flush()
            hint.seq = 2
            card1.seq = 3
            card2.seq = 4
            card3.seq = 5
            synth.seq = 6
            cust.last_inbound_seq = 6
            await session.flush()

            # An unresolved notification_hint arriving before the selected reply boundary (after expected_last_inbound_seq) must fail closed.
            pre_reply_hint = WeChatCsInboundEvent(
                subscription_id="s_media",
                user_id="u_m",
                customer_id="c_m",
                device_id="dev_rec",
                seq=20,
                binding_version=2,
                event_type="notification_hint",
                raw_summary="回复前漏收的客户消息",
                needs_read_confirm=True,
                created_at=sent.completed_at - timedelta(seconds=1),
                meta_json={
                    "source_proof": "notification_listener_user_handle",
                    "real_device": True,
                    "android_user_id": 0,
                },
            )
            # Keep seq ordering realistic: expected_last_inbound_seq=1, pre_reply_hint at seq=2 before card seqs 10..14.
            hint.seq = 10
            card1.seq = 11
            card2.seq = 12
            card3.seq = 13
            synth.seq = 14
            cust.last_inbound_seq = 14
            await session.flush()
            pre_reply_hint.seq = 2
            session.add(pre_reply_hint)
            await session.flush()
            assert "media_summary:quukk2026" not in await reconcile_tail_proofs(session, sub)
            await session.delete(pre_reply_hint)
            await session.flush()
            hint.seq = 2
            card1.seq = 3
            card2.seq = 4
            card3.seq = 5
            synth.seq = 6
            cust.last_inbound_seq = 6
            await session.flush()

            # A newer unconfirmed notification_hint must revoke media proofs and rotate epoch.
            newer_hint = WeChatCsInboundEvent(
                subscription_id="s_media",
                user_id="u_m",
                customer_id="c_m",
                device_id="dev_rec",
                seq=7,
                binding_version=2,
                event_type="notification_hint",
                raw_summary="有新文字消息",
                needs_read_confirm=True,
                created_at=now + timedelta(seconds=1),
                meta_json={
                    "source_proof": "notification_listener_user_handle",
                    "real_device": True,
                    "android_user_id": 0,
                },
            )
            session.add(newer_hint)
            await session.flush()
            revoked = await reconcile_tail_proofs(session, sub)
            assert "media_summary:quukk2026" not in revoked
            assert "media_seq:quukk2026:0" not in revoked
            assert compute_reconcile_epoch(sub, revoked) != epoch_good
            await session.delete(newer_hint)
            await session.flush()

            # A non-matching notification_hint between the card bubbles and the synthetic summary must also fail closed.
            mid_hint = WeChatCsInboundEvent(
                subscription_id="s_media",
                user_id="u_m",
                customer_id="c_m",
                device_id="dev_rec",
                seq=6,
                binding_version=2,
                event_type="notification_hint",
                raw_summary="另一条文字消息",
                needs_read_confirm=True,
                created_at=now - timedelta(seconds=5),
                meta_json={
                    "source_proof": "notification_listener_user_handle",
                    "real_device": True,
                    "android_user_id": 0,
                },
            )
            synth.seq = 7
            cust.last_inbound_seq = 7
            await session.flush()
            session.add(mid_hint)
            await session.flush()
            assert "media_summary:quukk2026" not in await reconcile_tail_proofs(session, sub)
            await session.delete(mid_hint)
            await session.flush()
            synth.seq = 6
            cust.last_inbound_seq = 6
            await session.flush()

            # Human takeover or history flag must fail closed.
            cust.human_takeover = True
            await session.flush()
            assert "media_summary:quukk2026" not in await reconcile_tail_proofs(session, sub)
            cust.human_takeover = False
            synth.meta_json = dict(synth.meta_json, is_history=True)
            await session.flush()
            assert "media_summary:quukk2026" not in await reconcile_tail_proofs(session, sub)
    finally:
        await db.close()
