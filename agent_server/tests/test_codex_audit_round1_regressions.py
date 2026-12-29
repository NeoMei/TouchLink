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

        cleared_true = await channel.record_device_home_patrol_clean(
            db,
            hub,
            device_id="dev_aud",
            payload={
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

        # P1-08 & P0-03: Expire active takeover handle, then release with Traditional `交還 003` -> releases cleanly!
        async with db.session_factory() as s:
            h_row = await s.get(WeChatCsRelaySession, "rlh_aud_1")
            h_row.expires_at = now - timedelta(seconds=10)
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

        for mode in ["cancel", "pre_tap_abort", "inflight_takeover"]:
            async def mock_call(_device, method, _params, **_kw):
                assert method == "wechat.verifiedSendReply"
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
                return {"ok": True, "tap_send_ok": True, "post_send_ui_verdict": "ui_displayed"}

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
                elif mode == "pre_tap_abort":
                    assert out_row.status == "failed"
                    assert out_row.error_code == "PRE_SEND_INPUT_TEXT_MISMATCH"
                else:
                    assert out_row.status == "ui_displayed"
    finally:
        await db.close()
