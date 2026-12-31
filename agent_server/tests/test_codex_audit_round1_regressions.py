import asyncio
from datetime import datetime, timedelta, timezone
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest
from sqlalchemy import select

from app.config import settings
from app.db.models import (
    Device,
    ServiceSubscription,
    User,
    WeChatCsCustomer,
    WeChatCsInboundEvent,
    WeChatCsOutboundMessage,
    WeChatCsRelaySession,
)
from app.db.session import DatabaseManager
from app.services import wechat_cs_channel as channel
from app.services.wechat_operator_relay import handle_operator_message_event, parse_operator_command


def test_p0_03_operator_command_normalization_blocks_traditional_leaks_and_allows_reply_sentences():
    assert parse_operator_command("交還 003")["kind"] == "release"
    assert parse_operator_command("交還 003")["handle_code"] == "003"
    assert parse_operator_command("記錄 ０３７ 第２頁") == {
        "kind": "history",
        "handle_code": "037",
        "body": "",
        "page": 2,
        "error_code": "",
    }
    assert parse_operator_command("回 ００３：請確認訂單") == {
        "kind": "reply",
        "handle_code": "003",
        "body": "請確認訂單",
        "error_code": "",
    }
    # Malformed commands (including Traditional) must NEVER become bare_text_blocked (sticky reply candidate)
    assert parse_operator_command("交還")["kind"] == "unknown_command"
    assert parse_operator_command("交還 abc")["error_code"] == "INVALID_COMMAND_FORMAT"
    # Normal conversational sentences starting with "回复..." without handle digits remain bare_text_blocked
    assert parse_operator_command("回复稍后发出")["kind"] == "bare_text_blocked"


@pytest.mark.asyncio
async def test_codex_audit_round1_operator_relay_patrol_clean_and_cancel_races(monkeypatch):
    monkeypatch.setattr(settings, "wechat_cs_sticky_operator_relay", True)
    db = DatabaseManager("sqlite+aiosqlite:///:memory:")
    await db.init_db()
    now = datetime.now(timezone.utc)
    try:
        async with db.session_factory() as s:
            u = User(id="u_aud", username="aud", role="user")
            d = Device(id="dev_aud", token_hash="tok", status="online")
            sub = ServiceSubscription(
                id="sub_aud",
                user_id="u_aud",
                service_code="wechat_cs",
                status="active",
                channel_type="device_wechat",
                bound_device_id="dev_aud",
                wechat_id="neomei",
                wechat_clone_slot="primary",
                binding_version=2,
                needs_unread_reconcile=True,
                channel_config_json={
                    "operator_relay": {
                        "enabled": True,
                        "binding_state": "bound",
                        "operator_id": "op_mgr",
                        "operator_display_name": "点点",
                        "operator_wechat_id": "mgr_wx",
                        "identity_confidence": "verified_device",
                        "stable_contact_id_verified": True,
                        "relay_binding_version": 3,
                    }
                },
            )
            c1 = WeChatCsCustomer(
                id="c_aud_1",
                subscription_id="sub_aud",
                user_id="u_aud",
                customer_name="酷客",
                stable_contact_id="quukk2026",
                stable_contact_verified=True,
                stable_contact_binding_version=2,
                human_takeover=True,
                takeover_version=5,
                assigned_owner="human:op_mgr",
            )
            h1 = WeChatCsRelaySession(
                id="rlh_aud_1",
                subscription_id="sub_aud",
                user_id="u_aud",
                round_seq=1,
                handle_code="003",
                client_request_id="req_aud_1",
                customer_id="c_aud_1",
                customer_name="酷客",
                operator_id="op_mgr",
                binding_version=2,
                relay_binding_version=3,
                takeover_version=5,
                status="active_takeover",
                identity_confidence="verified_device",
                expires_at=now + timedelta(hours=4),
            )
            s.add_all([u, d, sub, c1, h1])
            await s.commit()

        # P1-03: top_header_clean=False MUST NOT clear needs_unread_reconcile even if verified_contacts_clean=True
        hub = SimpleNamespace(
            get_session=lambda _did: SimpleNamespace(
                registered=True,
                capabilities=[],
                supported_methods=["wechat.verifiedSendReply"],
            ),
            is_connected=lambda _did: True,
        )
        cleared_false = await channel.record_device_home_patrol_clean(
            db,
            hub,
            device_id="dev_aud",
            payload={
                "verified_contacts_clean": True,
                "top_header_clean": False,
                "subscription_id": "sub_aud",
                "verified_wechat_id": "neomei",
                "binding_version": 2,
                "android_user_id": 0,
                "wechat_clone_slot": "primary",
            },
        )
        assert cleared_false is False
        async with db.session_factory() as s:
            assert (await s.get(ServiceSubscription, "sub_aud")).needs_unread_reconcile is True

        not_clean = await channel.record_device_home_patrol_clean(
            db,
            hub,
            device_id="dev_aud",
            payload={
                "verified_contacts_clean": False,
                "top_header_clean": True,
                "subscription_id": "sub_aud",
                "verified_wechat_id": "neomei",
                "binding_version": 2,
                "android_user_id": 0,
                "wechat_clone_slot": "primary",
            },
        )
        assert not not_clean
        for invalid in ({"android_user_id": False}, {"is_clone": True}, {"user_id": 999}):
            assert not await channel.record_device_home_patrol_clean(
                db, hub, device_id="dev_aud", payload={
                    "verified_contacts_clean": True, "top_header_clean": True,
                    "subscription_id": "sub_aud", "verified_wechat_id": "neomei",
                    "binding_version": 2, "android_user_id": 0,
                    "wechat_clone_slot": "primary", **invalid,
                },
            )
        from app.services.wechat_cs_device_assignment import compute_reconcile_epoch
        cleared_true = await channel.record_device_home_patrol_clean(
            db,
            hub,
            device_id="dev_aud",
            payload={
                "reconcile_epoch": compute_reconcile_epoch(sub),
                "verified_contacts_clean": True,
                "top_header_clean": True,
                "subscription_id": "sub_aud",
                "verified_wechat_id": "neomei",
                "binding_version": 2,
                "android_user_id": 0,
                "wechat_clone_slot": "primary",
            },
        )
        assert cleared_true is True
        async with db.session_factory() as s:
            assert (await s.get(ServiceSubscription, "sub_aud")).needs_unread_reconcile is False

        # P0-03: Sticky handle mismatch blocks cross-ticket bleed, and Traditional `交還 003` never leaks to customer
        sent_to_customer: list[tuple[str, str]] = []

        async def fake_send(*_a, **kwargs):
            sent_to_customer.append((kwargs["customer_id"], kwargs["reply_text"]))
            return {
                "ok": True,
                "outbound": {"status": "ui_displayed", "delivery_confidence": "ui_verified", "id": "out_1"},
            }

        monkeypatch.setattr(channel, "execute_idempotent_outbound_send", fake_send)
        fake_offline_hub = SimpleNamespace(get_session=lambda _did: None, is_connected=lambda _did: False)

        mismatch_res = await handle_operator_message_event(
            db,
            fake_offline_hub,
            sub_id="sub_aud",
            text="回复稍后发出",
            sender_display_name="点点",
            sender_wechat_id="mgr_wx",
            device_id="dev_aud",
            clone_slot="primary",
            source_msg_id="stk_mismatch",
            dedupe_key="op:stk_mismatch",
            stable_contact_id="mgr_wx",
            stable_contact_id_verified=True,
            identity_confidence="verified_device",
            from_authenticated_device_ws=True,
            expected_sticky_handle_code="009",
        )
        assert mismatch_res["ok"] is False
        assert mismatch_res["error_code"] == "STICKY_HANDLE_MISMATCH"
        assert sent_to_customer == []

        mismatch_res = await handle_operator_message_event(
            db,
            fake_offline_hub,
            sub_id="sub_aud",
            text="回复稍后发出",
            sender_display_name="点点",
            sender_wechat_id="mgr_wx",
            device_id="dev_aud",
            clone_slot="primary",
            source_msg_id="stk_missing",
            dedupe_key="op:stk_missing",
            stable_contact_id="mgr_wx",
            stable_contact_id_verified=True,
            identity_confidence="verified_device",
            from_authenticated_device_ws=True,

        )
        assert mismatch_res["ok"] is False
        assert mismatch_res["error_code"] == "STICKY_HANDLE_MISMATCH"
        assert sent_to_customer == []

        match_res = await handle_operator_message_event(
            db,
            fake_offline_hub,
            sub_id="sub_aud",
            text="回复稍后发出",
            sender_display_name="点点",
            sender_wechat_id="mgr_wx",
            device_id="dev_aud",
            clone_slot="primary",
            source_msg_id="stk_match",
            dedupe_key="op:stk_match",
            stable_contact_id="mgr_wx",
            stable_contact_id_verified=True,
            identity_confidence="verified_device",
            from_authenticated_device_ws=True,
            expected_sticky_handle_code="003",
        )
        assert match_res["ok"] is True
        assert sent_to_customer == [("c_aud_1", "回复稍后发出")]

        from app.services import wechat_operator_relay as relay
        payload = dict(
            subscription_id="sub_aud", verified_wechat_id="neomei", binding_version=2,
            wechat_clone_slot="primary", android_user_id=0, observed_header_title="酷客",
            stable_contact_id="quukk2026", stable_contact_id_verified=True, role="customer",
            direction="inbound", is_group=False, identity_confidence="verified_device",
            source_proof="a11y_verified_live_chat", source_mode="real_device_a11y",
            occurred_at=now.isoformat(), contact_verification_id="cv", content_text="追问",
            source_msg_id="live-q", dedupe_key="live-q",
        )
        hub.get_wechat_contact_verification = lambda *a, **kw: {
            **payload, "device_id": "dev_aud", "source_proof": "a11y_contact_profile",
            "contact_display_name": "酷客", "live_role": "customer",
        }
        hub.refresh_wechat_login_verification = lambda *a: None
        calls = []
        async def send_notice(*a, **kw):
            calls.append(kw["receipt_source_msg_id"])
            if len(calls) == 1:
                raise RuntimeError("interrupted")
            return {"delivery_status": "unknown" if len(calls) == 2 else "failed"}

        with monkeypatch.context() as patch:
            patch.setattr(relay, "send_operator_receipt", send_notice)
            patch.setattr(channel, "is_simulated_device", lambda *a: False)
            for duplicate in (False, True, True):
                ack = await channel.record_device_chat_live_event(db, hub, device_id="dev_aud", payload=payload)
                assert ack.get("accepted"), ack
                assert ack["deduplicated"] == duplicate
            assert calls == [f"fwd:sub_aud:003:{ack['seq']}"] * 2
            payload.update(source_msg_id="q2", dedupe_key="q2")
            ack = await channel.record_device_chat_live_event(db, hub, device_id="dev_aud", payload=payload)
            assert len(calls) == 3
            async with db.session_factory() as s:
                forward = await s.scalar(select(WeChatCsInboundEvent).where(WeChatCsInboundEvent.seq == ack["seq"]))
                assert forward.meta_json["forward_status"] == "pending"
                forward.meta_json = {**forward.meta_json, "forward_retry_at": 0}
                await s.commit()
            await relay.retry_pending_customer_forwards(db, hub)
            assert calls[3] == calls[2]
            async with db.session_factory() as s:
                await relay.invalidate_relay_handles_for_binding(s, subscription_id="sub_aud")
                assert (await s.get(WeChatCsInboundEvent, forward.id)).meta_json["forward_status"] == "cancelled"
                await s.rollback()  # The same pending item must also be cancelled by release.

        # P1-08 & P0-03: Expire active takeover handle, then release with Traditional `交還 003` -> releases cleanly!
        async with db.session_factory() as s:
            h_row = await s.get(WeChatCsRelaySession, "rlh_aud_1")
            h_row.expires_at = now - timedelta(seconds=10)
            await s.commit()

        for state, owner in [("pending_takeover", "human:op_mgr"), ("expired", "human:op_mgr"),
                             ("active_takeover", "human:other")]:
            async with db.session_factory() as s:
                (await s.get(WeChatCsRelaySession, "rlh_aud_1")).status = state
                (await s.get(WeChatCsCustomer, "c_aud_1")).assigned_owner = owner
                await s.commit()
            rel_res = await handle_operator_message_event(
                db,
                fake_offline_hub,
                sub_id="sub_aud",
                text="交還 003",
                sender_display_name="点点",
                sender_wechat_id="mgr_wx",
                device_id="dev_aud",
                clone_slot="primary",
                source_msg_id=state,
                dedupe_key=f"op:{state}",
                stable_contact_id="mgr_wx",
                stable_contact_id_verified=True,
                identity_confidence="verified_device",
                from_authenticated_device_ws=True,
            )
            assert not rel_res["ok"]
            if state != "active_takeover":
                assert rel_res["error_code"] == "STALE_HANDLE"
        async with db.session_factory() as s:
            (await s.get(WeChatCsRelaySession, "rlh_aud_1")).status = "active_takeover"
            (await s.get(WeChatCsCustomer, "c_aud_1")).assigned_owner = "human:op_mgr"
            await s.commit()
        rel_res = await handle_operator_message_event(
            db,
            fake_offline_hub,
            sub_id="sub_aud",
            text="交還 003",
            sender_display_name="点点",
            sender_wechat_id="mgr_wx",
            device_id="dev_aud",
            clone_slot="primary",
            source_msg_id="stk_trad_rel",
            dedupe_key="op:stk_trad_rel",
            stable_contact_id="mgr_wx",
            stable_contact_id_verified=True,
            identity_confidence="verified_device",
            from_authenticated_device_ws=True,
        )
        assert rel_res["ok"] is True
        assert rel_res["command_kind"] == "release"
        assert len(sent_to_customer) == 1  # `交還 003` was NEVER sent to customer!
        async with db.session_factory() as s:
            h_after = await s.get(WeChatCsRelaySession, "rlh_aud_1")
            c_after = await s.get(WeChatCsCustomer, "c_aud_1")
            assert (await s.get(WeChatCsInboundEvent, forward.id)).meta_json["forward_status"] == "cancelled"
            assert h_after.status == "released"
            assert c_after.human_takeover is False
            assert c_after.assigned_owner == "ai"
            rel_events = (
                await s.execute(
                    select(WeChatCsInboundEvent)
                    .where(WeChatCsInboundEvent.event_type == "operator_relay_status")
                    .order_by(WeChatCsInboundEvent.seq.desc())
                )
            ).scalars().all()
            rel_ev = next(e for e in rel_events if (e.meta_json or {}).get("action") == "release")
            assert (rel_ev.meta_json or {}).get("expired_active_release") is True

        # Wrapped receipt tail `(非客戶已读回执)` is loop-suppressed while real commands quoted in receipts never are
        from app.db.models import WeChatCsOperatorMessage
        async with db.session_factory() as s:
            s.add(
                WeChatCsOperatorMessage(
                    subscription_id="sub_aud",
                    user_id="u_aud",
                    direction="outbound",
                    operator_id="op_mgr",
                    handle_code="003",
                    source_msg_id="rcpt_out_1",
                    message_digest="d_rcpt_1",
                    content_text="[003] 正文已在客服微信界面显示（非客户已读回执）",
                    delivery_status="ui_displayed",
                )
            )
            await s.commit()
        echo_res = await handle_operator_message_event(
            db,
            fake_offline_hub,
            sub_id="sub_aud",
            text="(非客戶已读回执)",
            sender_display_name="点点",
            sender_wechat_id="mgr_wx",
            device_id="dev_aud",
            clone_slot="primary",
            source_msg_id="stk_echo_tail",
            dedupe_key="op:stk_echo_tail",
            stable_contact_id="mgr_wx",
            stable_contact_id_verified=True,
            identity_confidence="verified_device",
            from_authenticated_device_ws=True,
        )
        assert echo_res["status"] == "loop_suppressed"

        # Restore real execute_idempotent_outbound_send to test P0-04 CancelledError + Section 5 in-flight takeover count
        monkeypatch.undo()
        monkeypatch.setattr(channel, "validate_bound_device_for_sub", AsyncMock(return_value=(True, "", "")))
        monkeypatch.setattr(channel, "resolve_customer_prepare_plan", AsyncMock(return_value=(True, {})))
        monkeypatch.setattr(channel, "prepare_verified_private_chat", AsyncMock(return_value=(True, "", "", {})))
        monkeypatch.setattr(
            channel,
            "inspect_chat_input_state",
            lambda _: {"has_draft": False, "input_count": 1, "input_pos": (300, 945)},
        )

        async with db.session_factory() as s:
            sub_live = await s.get(ServiceSubscription, "sub_aud")

        for mode in ["cancel", "pre_tap_abort", "confirmed", "wrong_version", "input_ok", "pre_tap_target_verified", "pre_tap_text_verified",
                     "post_send_ui_visible", "missing_input", "missing_version", "malformed_flag",
                     "contradictory_abort", "inflight_takeover"]:
            async def mock_call(_device, method, _params, **_kw):
                assert method == "wechat.verifiedSendReply"
                assert _params["expected_takeover_version"] == 6
                proof = {"ok": True, "tap_send_ok": True, "post_send_ui_verdict": "ui_displayed",
                         "post_send_ui_visible": True, "takeover_version": 6, "input_ok": True,
                         "pre_tap_target_verified": True, "pre_tap_text_verified": True}
                if mode == "wrong_version":
                    proof["takeover_version"] = 7
                elif mode == "missing_input":
                    del proof["input_ok"]
                elif mode == "missing_version":
                    del proof["takeover_version"]
                elif mode == "malformed_flag":
                    proof["pre_tap_text_verified"] = "false"
                elif mode == "contradictory_abort":
                    proof.update(ok=False, tap_send_ok=False)
                elif mode in proof:
                    proof[mode] = False
                if mode not in ("cancel", "pre_tap_abort", "inflight_takeover"):
                    return proof
                if mode == "cancel":
                    raise asyncio.CancelledError()
                if mode == "pre_tap_abort":
                    return {"ok": False, "tap_send_ok": False, "error_code": "PRE_SEND_INPUT_TEXT_MISMATCH"}
                async with db.session_factory() as s2:
                    cur_sub = await s2.get(ServiceSubscription, "sub_aud")
                    _, _, tk_ev = await channel.apply_customer_takeover_or_release(
                        s2,
                        sub=cur_sub,
                        customer_id="c_aud_1",
                        customer_name="酷客",
                        enabled=True,
                        operator="op_mgr",
                    )
                    assert (tk_ev.meta_json or {}).get("in_flight_accepted_count") == 1
                    await s2.commit()
                return proof

            hub.call_rpc = mock_call
            if mode == "cancel":
                with pytest.raises(asyncio.CancelledError):
                    await channel.execute_idempotent_outbound_send(
                        db,
                        hub,
                        sub=sub_live,
                        stable_contact_id="quukk2026",
                        customer_id="c_aud_1",
                        customer_name="酷客",
                        reply_text="取消竞态测试",
                        client_request_id=f"req_{mode}",
                    )
            else:
                await channel.execute_idempotent_outbound_send(
                    db,
                    hub,
                    sub=sub_live,
                    stable_contact_id="quukk2026",
                    customer_id="c_aud_1",
                    customer_name="酷客",
                    reply_text="发送状态测试",
                    client_request_id=f"req_{mode}",
                )

            async with db.session_factory() as s:
                out_row = (
                    await s.execute(
                        select(WeChatCsOutboundMessage).where(
                            WeChatCsOutboundMessage.client_request_id == f"req_{mode}"
                        )
                    )
                ).scalar_one()
                if mode == "cancel":
                    assert out_row.status == "unknown"
                    assert out_row.error_code == "SEND_RESULT_UNKNOWN"
                elif mode == "confirmed":
                    assert out_row.status == "ui_displayed"
                elif mode == "pre_tap_abort":
                    assert out_row.status == "failed"
                    assert out_row.error_code == "PRE_SEND_INPUT_TEXT_MISMATCH"
                else:
                    assert out_row.status == "unknown"
                    assert out_row.error_code == "SEND_RESULT_UNKNOWN"

        # Round-2.5 real-DB regression (NO monkeypatch on send_operator_receipt!):
        # When device is offline on attempt #1, send_operator_receipt persists a real `WeChatCsOperatorMessage`
        # with `delivery_status == "failed"`; retry_customer_forward with `allow_retry_failed=True` MUST upgrade
        # that exact row in-place rather than caching `"failed"` forever or duplicating rows!
        monkeypatch.undo()
        monkeypatch.setattr(settings, "wechat_cs_sticky_operator_relay", True)
        async with db.session_factory() as s:
            c_fk = await s.get(WeChatCsCustomer, "c_aud_1")
            c_fk.human_takeover = True
            c_fk.takeover_version = 9
            c_fk.assigned_owner = "human:op_mgr"
            h_fk = WeChatCsRelaySession(
                id="rlh_aud_real_fwd",
                subscription_id="sub_aud",
                user_id="u_aud",
                round_seq=2,
                handle_code="009",
                client_request_id="req_aud_real_fwd",
                customer_id="c_aud_1",
                customer_name="酷客",
                operator_id="op_mgr",
                binding_version=2,
                relay_binding_version=3,
                takeover_version=9,
                status="active_takeover",
                identity_confidence="verified_device",
                expires_at=now + timedelta(hours=4),
            )
            ev_fk = WeChatCsInboundEvent(
                id="ev_real_fwd_1",
                subscription_id="sub_aud",
                user_id="u_aud",
                seq=999,
                event_type="inbound_message",
                binding_version=2,
                customer_id="c_aud_1",
                customer_name="酷客",
                direction="inbound",
                content_text="真实离线后恢复补投追问",
                meta_json={
                    "forward_status": "pending",
                    "forward_handle": "009",
                    "takeover_version": 9,
                    "forward_relay_version": 3,
                },
            )
            s.add_all([h_fk, ev_fk])
            await s.commit()

        from app.db.models import WeChatCsOperatorMessage
        from app.services import wechat_operator_relay as real_relay

        offline_hub = SimpleNamespace(get_session=lambda _did: None, is_connected=lambda _did: False)
        await real_relay.retry_customer_forward(db, offline_hub, "ev_real_fwd_1")
        await real_relay.retry_customer_forward(db, offline_hub, "ev_real_fwd_1")
        async with db.session_factory() as s:
            ev_after_1 = await s.get(WeChatCsInboundEvent, "ev_real_fwd_1")
            assert ev_after_1.meta_json["forward_status"] == "pending"
            assert ev_after_1.meta_json["forward_attempts"] == 2
            op_rows_1 = list(
                (
                    await s.execute(
                        select(WeChatCsOperatorMessage).where(
                            WeChatCsOperatorMessage.source_msg_id == "fwd:sub_aud:009:999"
                        )
                    )
                ).scalars().all()
            )
            assert len(op_rows_1) == 1
            assert op_rows_1[0].delivery_status == "failed"
            failed_row_id = op_rows_1[0].id

        # Now device comes online and step-by-step operator receipt send succeeds -> MUST upgrade the same row to ui_displayed!
        typed_holder = {"text": ""}

        async def _sim_receipt_rpc(_did, method, params, **_kw):
            if method == "action.exec" and params.get("action", {}).get("type") == "set_text":
                typed_holder["text"] = params["action"]["text"]
                return {"ok": True}
            if method == "observe.snapshot":
                return {
                    "ok": True,
                    "observation": {
                        "pkg": "com.tencent.mm",
                        "screen_w": 1080,
                        "screen_h": 2400,
                        "nodes": [
                            {"cls": "android.widget.TextView", "text": "点点", "bounds": [300, 40, 700, 110]},
                            {"cls": "android.widget.EditText", "hint": "输入消息", "text": typed_holder["text"], "bounds": [120, 880, 760, 960]},
                            {"cls": "android.widget.Button", "text": "发送", "bounds": [800, 880, 960, 960]},
                        ],
                    },
                }
            if method == "action.exec" and params.get("action", {}).get("type") == "tap":
                return {
                    "ok": True,
                    "observation": {
                        "pkg": "com.tencent.mm",
                        "screen_w": 1080,
                        "screen_h": 2400,
                        "nodes": [
                            {"cls": "android.widget.TextView", "text": "点点", "bounds": [300, 40, 700, 110]},
                            {"cls": "android.widget.EditText", "hint": "输入消息", "text": "", "bounds": [120, 880, 760, 960]},
                            {"cls": "android.widget.TextView", "text": typed_holder["text"], "bounds": [400, 600, 950, 700]},
                        ],
                    },
                }
            return {"ok": True}

        online_hub = SimpleNamespace(
            get_session=lambda _did: SimpleNamespace(
                registered=True,
                ws_session_id="ws_sess_online",
                capabilities=["wechat_contact_profile_verify", "wechat_verified_chat_prepare"],
                supported_methods=[],
            ),
            is_connected=lambda _did: True,
            get_wechat_login_verification=lambda *_a, **_kw: {"verified_wechat_id": "neomei", "clone_slot": "primary"},
            call_rpc=_sim_receipt_rpc,
        )
        with monkeypatch.context() as mp2:
            mp2.setattr(channel, "validate_bound_device_for_sub", AsyncMock(return_value=(True, "", "")))
            mp2.setattr(real_relay, "should_prepare_operator_chat", AsyncMock(return_value=True))
            mp2.setattr(
                real_relay,
                "prepare_verified_private_chat",
                AsyncMock(
                    return_value=(
                        True,
                        "",
                        "",
                        {
                            "pkg": "com.tencent.mm",
                            "screen_w": 1080,
                            "screen_h": 2400,
                            "nodes": [
                                {"cls": "android.widget.EditText", "hint": "输入消息", "text": "", "bounds": [120, 880, 760, 960]},
                                {"cls": "android.widget.Button", "text": "发送", "bounds": [800, 880, 960, 960]},
                            ],
                        },
                    )
                ),
            )
            mp2.setattr(real_relay, "_verify_operator_pre_tap_snapshot", lambda *_a, **_kw: "")
            await real_relay.retry_customer_forward(db, online_hub, "ev_real_fwd_1")

        async with db.session_factory() as s:
            ev_after_2 = await s.get(WeChatCsInboundEvent, "ev_real_fwd_1")
            assert ev_after_2.meta_json["forward_status"] == "ui_displayed"
            op_rows_2 = list(
                (
                    await s.execute(
                        select(WeChatCsOperatorMessage).where(
                            WeChatCsOperatorMessage.source_msg_id == "fwd:sub_aud:009:999"
                        )
                    )
                ).scalars().all()
            )
            assert len(op_rows_2) == 1
            assert op_rows_2[0].id == failed_row_id
            assert op_rows_2[0].delivery_status == "ui_displayed"
    finally:
        await db.close()


def test_post_send_requires_full_right_bubble_not_prefix_or_unlocated_diff():
    from app.services.wechat_ui_locator import verify_message_displayed_in_chat

    target = "您好，您的订单已收到，本次退款金额为100元"
    node = {"cls": "android.widget.TextView", "text": target.replace("100", "900"), "bounds": [500, 600, 900, 680]}
    obs = {"nodes": [node], "ui_diff": {"added": [target]}}
    assert verify_message_displayed_in_chat(obs, target)[0] == "unknown"
    node.update(text=target, bounds=[50, 600, 450, 680])
    assert verify_message_displayed_in_chat(obs, target)[0] == "unknown"
    node.update(bounds=[500, 600, 900, 680])
    assert verify_message_displayed_in_chat(obs, target)[0] == "ui_displayed"
