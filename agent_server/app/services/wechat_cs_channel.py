from __future__ import annotations

import asyncio
import hashlib
import logging
import re
from datetime import datetime, timezone
from typing import Any

from sqlalchemy import func, inspect, select, text, update
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import AsyncSession
from sqlalchemy.orm import attributes as orm_attributes

from app.db.models import (
    Device,
    DispatchReceipt,
    ServiceSubscription,
    WeChatCsCustomer,
    WeChatCsInboundEvent,
    WeChatCsOutboundMessage,
    utcnow,
)
from app.gateway.ws_hub import RpcCallError
from app.services.wechat_cs_engine import (
    AmbiguousCustomerError,
    CustomerIdentityConflictError,
    compute_message_hash,
    dispatch_escalation_notifications,
    get_or_create_customer,
    is_valid_wechat_id,
    parse_customer_ref,
    record_audit_log,
    set_customer_takeover,
)
from app.services.wechat_ui_locator import (
    device_exec_lock,
    find_dual_app_choice,
    find_search_button,
    find_search_input,
    find_search_result_by_wechat_id,
    find_search_result_matches,
    find_unread_candidates_from_a11y,
    inspect_chat_input_state,
    is_system_dual_app_chooser,
    is_wechat_home_list,
    unwrap_observation,
    verify_chat_title,
    verify_message_displayed_in_chat,
)
from app.services.wechat_verified_chat_prepare import (
    prepare_verified_private_chat,
    resolve_customer_prepare_plan,
)

logger = logging.getLogger("agent_server.wechat_cs_channel")

_LIVE_CHAT_LOCKS: dict[tuple[int, str], asyncio.Lock] = {}


def _live_chat_lock(sub_id: str, target_key: str) -> asyncio.Lock:
    loop_id = id(asyncio.get_running_loop())
    key = (loop_id, f"{sub_id}:{target_key}")
    lock = _LIVE_CHAT_LOCKS.get(key)
    if lock is None:
        lock = asyncio.Lock()
        _LIVE_CHAT_LOCKS[key] = lock
    return lock

WECHAT_PACKAGE = "com.tencent.mm"
SCOPED_INGRESS_CAPABILITY = "wechat_scoped_ingress_v1"
_UI_TREE_MAX_UTF16_UNITS = 240


def _utf16_unit_len(text: str) -> int:
    return len((text or "").encode("utf-16-le", "surrogatepass")) // 2

CONTACT_PROFILE_PROOF_TO_LIVE_PROOF: dict[str, str] = {
    "a11y_contact_profile": "a11y_verified_live_chat",
    "media_projection_contact_profile": "media_projection_verified_live_chat",
}
LIVE_PROOF_TO_CONTACT_PROFILE_PROOF: dict[str, str] = {
    "a11y_verified_live_chat": "a11y_contact_profile",
    "media_projection_verified_live_chat": "media_projection_contact_profile",
}
LIVE_PROOF_TO_SOURCE_MODE: dict[str, str] = {
    "a11y_verified_live_chat": "real_device_a11y",
    "media_projection_verified_live_chat": "real_device_ocr",
}
EXPLICIT_SCREEN_CONSENT_MODES: set[str] = {
    "explicit_one_time_user_consent",
    "user_consented_one_shot",
    "a11y_window_screenshot_consent",
}
DENIED_SCREEN_CONSENT_VALUES: set[str] = {
    "false",
    "0",
    "no",
    "denied",
    "cancel",
    "cancelled",
    "canceled",
    "none",
    "unknown",
    "unverified",
    "inactive",
    "revoked",
}
GRANTED_SCREEN_CONSENT_VALUES: set[str] = {
    "true",
    "1",
    "yes",
    "granted",
    "consented",
    "explicit_one_time_user_consent",
    "user_consented_one_shot",
    "a11y_window_screenshot_consent",
}


def validate_screen_consent_and_source_mode(
    payload: dict[str, Any],
    *,
    expected_ocr: bool,
    expected_source_mode: str = "",
    require_capture_consent_mode: bool = False,
) -> tuple[bool, str, str]:
    if require_capture_consent_mode and "capture_consent_mode" not in payload:
        return (
            False,
            "SCREEN_CONSENT_REQUIRED",
            "本机屏幕识字必须携带用户单次明确授权标识 capture_consent_mode，已拒绝",
        )
    if "capture_consent_mode" in payload:
        raw_consent = payload.get("capture_consent_mode")
        consent_str = str(raw_consent).strip() if raw_consent is not None else ""
        if expected_ocr:
            if consent_str not in EXPLICIT_SCREEN_CONSENT_MODES:
                return (
                    False,
                    "SCREEN_CONSENT_REQUIRED",
                    "本机屏幕识字必须经过用户单次明确授权，未获授权或授权模式不明已拒绝",
                )
        else:
            if not consent_str or consent_str != "a11y_visible":
                return (
                    False,
                    "INVALID_SOURCE_PROOF",
                    "无障碍实证与授权模式字段冲突，已拒绝",
                )

    for flag_key in (
        "screen_capture_consent",
        "media_projection_consent",
        "media_projection_consented",
        "screen_consent",
        "consent_granted",
    ):
        if flag_key in payload:
            raw_val = payload.get(flag_key)
            if isinstance(raw_val, bool):
                if not raw_val:
                    return (
                        False,
                        "SCREEN_CONSENT_REQUIRED",
                        "用户未授予或已取消屏幕采集授权，已拒绝",
                    )
            else:
                norm_val = str(raw_val).strip().lower() if raw_val is not None else ""
                if expected_ocr:
                    if norm_val not in GRANTED_SCREEN_CONSENT_VALUES:
                        return (
                            False,
                            "SCREEN_CONSENT_REQUIRED",
                            "本机屏幕识字缺少明确屏幕授权标志，已拒绝",
                        )
                elif norm_val in DENIED_SCREEN_CONSENT_VALUES or not norm_val:
                    return (
                        False,
                        "SCREEN_CONSENT_REQUIRED",
                        "屏幕采集授权状态异常或被拒绝，已拒绝",
                    )

    if "source_mode" in payload:
        raw_sm = payload.get("source_mode")
        sm = str(raw_sm).strip() if raw_sm is not None else ""
        if not sm or (expected_source_mode and sm != expected_source_mode):
            return (
                False,
                "INVALID_SOURCE_PROOF",
                "采集模式与实证证据类型不匹配或来源不明，已拒绝",
            )

    return True, "", ""

RESERVED_CHANNEL_CAPABILITIES: dict[str, dict[str, Any]] = {
    "device_wechat": {
        "enabled": True,
        "label": "TouchLink 真机微信通道 (L1/L2 + ESP32 HID)",
        "supports_receive": True,
        "supports_send": True,
        "supports_ui_verify": True,
        "supports_delivery_receipt": False,
    },
    "wecom_kf": {
        "enabled": False,
        "status": "reserved_boundary",
        "label": "企业微信官方「微信客服」通道（预留边界，尚未启用）",
        "supports_receive": False,
        "supports_send": False,
    },
}


def is_simulated_device(dev: Device | None, ws_hub, device_id: str) -> bool:
    sess = ws_hub.get_session(device_id) if (ws_hub is not None and device_id) else None
    raw_caps = list(sess.capabilities or []) if (sess is not None and sess.capabilities) else (
        list(dev.capabilities or []) if (dev is not None and dev.capabilities) else []
    )
    return "simulated_test_device" in {str(c) for c in raw_caps}


def device_has_contact_profile_capability(dev: Device | None, ws_hub, device_id: str) -> bool:
    sess = ws_hub.get_session(device_id) if (ws_hub is not None and device_id) else None
    raw_caps = list(sess.capabilities or []) if (sess is not None and sess.capabilities) else (
        list(dev.capabilities or []) if (dev is not None and dev.capabilities) else []
    )
    return "wechat_contact_profile_verify" in {str(c) for c in raw_caps}


def _as_utc(dt: datetime | None) -> datetime | None:
    if dt is None:
        return None
    if dt.tzinfo is None:
        return dt.replace(tzinfo=timezone.utc)
    return dt


# Internal receipt for the write to WeChatCsCustomer, never supplied by a producer.
CHANNEL_INBOUND_SEQ = "_channel_inbound_seq"


def serialize_inbound_event(ev: WeChatCsInboundEvent) -> dict[str, Any]:
    return {
        "id": ev.id,
        "subscription_id": ev.subscription_id,
        "seq": int(ev.seq),
        "event_type": ev.event_type,
        "channel_type": ev.channel_type,
        "device_id": ev.device_id,
        "wechat_clone_slot": ev.wechat_clone_slot,
        "binding_version": int(ev.binding_version or 1),
        "customer_id": ev.customer_id or "",
        "customer_name": ev.customer_name or "",
        "is_group": bool(ev.is_group),
        "source_msg_id": ev.source_msg_id or "",
        "dedupe_key": ev.dedupe_key or "",
        "direction": ev.direction,
        "msg_type": ev.msg_type,
        "content_text": ev.content_text or "",
        "raw_summary": ev.raw_summary or "",
        "needs_read_confirm": bool(ev.needs_read_confirm),
        "reconcile_warning": ev.reconcile_warning or "",
        "meta": {k: v for k, v in (ev.meta_json or {}).items() if k != CHANNEL_INBOUND_SEQ},
        "occurred_at": ev.occurred_at.isoformat() if ev.occurred_at else None,
        "created_at": ev.created_at.isoformat() if ev.created_at else None,
    }


def serialize_outbound_message(msg: WeChatCsOutboundMessage) -> dict[str, Any]:
    return {
        "id": msg.id,
        "subscription_id": msg.subscription_id,
        "client_request_id": msg.client_request_id,
        "customer_id": msg.customer_id or "",
        "customer_name": msg.customer_name,
        "channel_type": msg.channel_type,
        "device_id": msg.device_id,
        "wechat_clone_slot": msg.wechat_clone_slot,
        "expected_binding_version": int(msg.expected_binding_version or 1),
        "expected_takeover_version": int(msg.expected_takeover_version or 0),
        "expected_last_inbound_seq": msg.expected_last_inbound_seq,
        "reply_text": msg.reply_text,
        "matched_rule_name": msg.matched_rule_name or "",
        "actor": msg.actor,
        "status": msg.status,
        "delivery_confidence": msg.delivery_confidence,
        "receipt_scope": "sender_ui_only",
        "recipient_delivery_status": "unknown",
        "retry_allowed": not {"attachment", "dispatch"}.intersection(msg.verification_json or {})
        and msg.status == "failed" and msg.error_code not in ("TITLE_MISSING", "AMBIGUOUS_CUSTOMER", "IDENTITY_UNKNOWN"),
        "error_code": msg.error_code or "",
        "error_detail": msg.error_detail or "",
        "verification": msg.verification_json or {},
        "created_at": msg.created_at.isoformat() if msg.created_at else None,
        "updated_at": msg.updated_at.isoformat() if msg.updated_at else None,
        "completed_at": msg.completed_at.isoformat() if msg.completed_at else None,
    }


async def append_channel_event(
    session: AsyncSession,
    *,
    sub: ServiceSubscription,
    event_type: str,
    customer_name: str = "",
    customer_id: str = "",
    stable_contact_id: str = "",
    customer_ref: str = "",
    verified_stable_contact: bool = False,
    is_group: bool = False,
    source_msg_id: str = "",
    dedupe_key: str = "",
    direction: str = "inbound",
    msg_type: str = "text",
    content_text: str = "",
    raw_summary: str = "",
    needs_read_confirm: bool = False,
    reconcile_warning: str = "",
    meta_json: dict[str, Any] | None = None,
    occurred_at: datetime | None = None,
    update_customer_recency: bool = True,
) -> tuple[WeChatCsInboundEvent, bool]:
    """
    Persists a per-account channel event with monotonic `seq` and optional `dedupe_key` idempotency.
    Returns (event_row, created_bool).
    """
    clean_dedupe = (dedupe_key or "").strip()
    bind = session.get_bind()
    dialect = bind.dialect.name if bind is not None else ""
    with session.no_autoflush:
        if dialect == "sqlite":
            await session.execute(
                text("UPDATE service_subscriptions SET event_seq=event_seq WHERE id=:sid"),
                {"sid": sub.id},
            )
        lock_stmt = select(ServiceSubscription.event_seq).where(
            ServiceSubscription.id == sub.id
        )
        if dialect != "sqlite":
            lock_stmt = lock_stmt.with_for_update(key_share=True)
        lock_row = (await session.execute(lock_stmt)).one_or_none()

    base_seq = int(sub.event_seq or 0) if lock_row is None else int(lock_row[0] or 0)
    if lock_row is not None and not inspect(sub).attrs.event_seq.history.has_changes():
        orm_attributes.set_committed_value(sub, "event_seq", base_seq)

    if clean_dedupe:
        with session.no_autoflush:
            existing = (
                await session.execute(
                    select(WeChatCsInboundEvent).where(
                        WeChatCsInboundEvent.subscription_id == sub.id,
                        WeChatCsInboundEvent.dedupe_key == clean_dedupe,
                    ).limit(1)
                )
            ).scalar_one_or_none()
        if existing is not None:
            return existing, False

    cname = (customer_name or "").strip()
    eff_cust_id = customer_id.strip()
    cust: WeChatCsCustomer | None = None
    eff_needs_confirm = bool(needs_read_confirm)
    eff_warning = reconcile_warning
    if eff_cust_id:
        cust = await session.get(WeChatCsCustomer, eff_cust_id)
        if cust is not None and cust.subscription_id == sub.id:
            if not cname:
                cname = cust.customer_name
        else:
            cust = None
    elif cname or stable_contact_id.strip() or customer_ref.strip():
        try:
            cust = await get_or_create_customer(
                session,
                sub=sub,
                customer_name=cname,
                stable_contact_id=stable_contact_id,
                customer_ref=customer_ref,
                is_group=is_group,
                verified_stable_contact=verified_stable_contact,
            )
            eff_cust_id = cust.id
            if not cname:
                cname = cust.customer_name
        except AmbiguousCustomerError:
            if event_type in ("notification_hint", "unread_detected"):
                eff_cust_id = ""
                eff_needs_confirm = True
                if not eff_warning:
                    eff_warning = "存在重名联系人，请核验微信号以区分目标客户"
            else:
                raise

    next_seq = base_seq + 1
    sub.event_seq = next_seq
    occ = _as_utc(occurred_at) or utcnow()
    eff_meta = dict(meta_json or {})
    eff_meta.pop(CHANNEL_INBOUND_SEQ, None)
    is_history_event = bool(eff_meta.get("is_history")) or bool(eff_meta.get("history_backfill"))
    if cust is not None and cust.human_takeover and direction == "inbound" and event_type == "inbound_message":
        eff_meta["collect_only"] = True
        eff_meta["auto_reply_allowed"] = False
        eff_meta["draft_allowed"] = False
        eff_meta["reply_allowed"] = False
        eff_meta["human_takeover"] = True
        eff_meta["takeover_version"] = int(cust.takeover_version or 0)
    ev = WeChatCsInboundEvent(
        subscription_id=sub.id,
        user_id=sub.user_id,
        tenant_id=sub.tenant_id or "",
        seq=next_seq,
        event_type=event_type,
        channel_type=sub.channel_type or "device_wechat",
        device_id=sub.bound_device_id or "",
        wechat_clone_slot=sub.wechat_clone_slot or "primary",
        binding_version=int(sub.binding_version or 1),
        customer_id=eff_cust_id,
        customer_name=cname,
        is_group=bool(is_group),
        source_msg_id=source_msg_id.strip(),
        dedupe_key=clean_dedupe,
        direction=direction,
        msg_type=msg_type,
        content_text=content_text,
        raw_summary=raw_summary,
        needs_read_confirm=eff_needs_confirm,
        reconcile_warning=eff_warning,
        meta_json=eff_meta,
        occurred_at=occ,
    )
    session.add(ev)

    if (
        cust is not None
        and direction == "inbound"
        and event_type in ("inbound_message", "unread_detected")
        and update_customer_recency
        and not is_history_event
    ):
        cust.last_inbound_seq = next_seq
        if (event_type == "inbound_message" and not is_group and ev.source_msg_id
                and eff_meta.get("capture_kind") == "verified_live_chat"):
            ev.meta_json = {**eff_meta, CHANNEL_INBOUND_SEQ: next_seq}
        cust.last_inbound_at = occ
        if content_text.strip():
            cust.last_incoming_text = content_text.strip()
        cust.last_message_at = occ
        cust.updated_at = utcnow()

    await session.flush()
    return ev, True


async def cancel_pending_outbound_for_customer(
    session: AsyncSession,
    *,
    subscription_id: str,
    customer_name: str = "",
    customer_id: str = "",
    new_status: str = "cancelled_takeover",
    error_code: str = "HUMAN_TAKEOVER",
    error_detail: str = "人工接管已取消待发 AI 回复",
) -> int:
    from sqlalchemy import and_, or_
    from app.services.wechat_operator_relay import check_duplicate_customer_name

    stmt = select(WeChatCsOutboundMessage).where(
        WeChatCsOutboundMessage.subscription_id == subscription_id,
        WeChatCsOutboundMessage.status == "queued",
    )
    cid = (customer_id or "").strip()
    cname = (customer_name or "").strip()
    with session.no_autoflush:
        if cid:
            dup_cust = False
            if cname:
                dup_cust, _ = await check_duplicate_customer_name(
                    session, subscription_id=subscription_id, customer_name=cname
                )
            if dup_cust or not cname:
                stmt = stmt.where(WeChatCsOutboundMessage.customer_id == cid)
            else:
                stmt = stmt.where(
                    or_(
                        WeChatCsOutboundMessage.customer_id == cid,
                        and_(
                            WeChatCsOutboundMessage.customer_id == "",
                            WeChatCsOutboundMessage.customer_name == cname,
                        ),
                    )
                )
        else:
            stmt = stmt.where(WeChatCsOutboundMessage.customer_name == cname)
        res = await session.execute(stmt)
        rows = list(res.scalars().all())
    now = utcnow()
    for row in rows:
        row.status = new_status
        row.delivery_confidence = "failed"
        row.error_code = error_code
        row.error_detail = error_detail
        row.updated_at = now
        row.completed_at = now
    return len(rows)


async def cancel_stale_outbound_for_binding(
    session: AsyncSession,
    *,
    subscription_id: str,
    new_binding_version: int,
) -> int:
    res = await session.execute(
        select(WeChatCsOutboundMessage).where(
            WeChatCsOutboundMessage.subscription_id == subscription_id,
            WeChatCsOutboundMessage.status == "queued",
            WeChatCsOutboundMessage.expected_binding_version < new_binding_version,
        )
    )
    rows = list(res.scalars().all())
    now = utcnow()
    for row in rows:
        row.status = "cancelled_stale"
        row.delivery_confidence = "failed"
        row.error_code = "BINDING_VERSION_MISMATCH"
        row.error_detail = f"绑定版本已变更为 v{new_binding_version}，旧任务失效"
        row.updated_at = now
        row.completed_at = now
    from app.services.wechat_operator_relay import invalidate_relay_handles_for_binding

    await invalidate_relay_handles_for_binding(
        session,
        subscription_id=subscription_id,
        reason=f"绑定版本已变更为 v{new_binding_version}，旧短号句柄失效",
    )
    return len(rows)


async def count_inflight_accepted_outbound_for_customer(
    session: AsyncSession,
    *,
    subscription_id: str,
    customer_name: str = "",
    customer_id: str = "",
) -> int:
    from sqlalchemy import and_, func, or_
    from app.services.wechat_operator_relay import check_duplicate_customer_name

    stmt = select(func.count()).select_from(WeChatCsOutboundMessage).where(
        WeChatCsOutboundMessage.subscription_id == subscription_id,
        WeChatCsOutboundMessage.status == "accepted",
    )
    cid = (customer_id or "").strip()
    cname = (customer_name or "").strip()
    with session.no_autoflush:
        if cid:
            dup_cust = False
            if cname:
                dup_cust, _ = await check_duplicate_customer_name(
                    session, subscription_id=subscription_id, customer_name=cname
                )
            if dup_cust or not cname:
                stmt = stmt.where(WeChatCsOutboundMessage.customer_id == cid)
            else:
                stmt = stmt.where(
                    or_(
                        WeChatCsOutboundMessage.customer_id == cid,
                        and_(
                            WeChatCsOutboundMessage.customer_id == "",
                            WeChatCsOutboundMessage.customer_name == cname,
                        ),
                    )
                )
        else:
            stmt = stmt.where(WeChatCsOutboundMessage.customer_name == cname)
        res = await session.execute(stmt)
        return int(res.scalar_one() or 0)


async def apply_customer_takeover_or_release(
    session: AsyncSession,
    *,
    sub: ServiceSubscription,
    customer_name: str = "",
    customer_id: str = "",
    stable_contact_id: str = "",
    customer_ref: str = "",
    enabled: bool,
    reason: str = "",
    operator: str = "human",
    actor: str = "human_operator",
    is_group: bool = False,
    extra_meta: dict[str, Any] | None = None,
) -> tuple[WeChatCsCustomer, int, WeChatCsInboundEvent]:
    cust = await get_or_create_customer(
        session,
        sub=sub,
        customer_name=customer_name,
        customer_id=customer_id,
        stable_contact_id=stable_contact_id,
        customer_ref=customer_ref,
        is_group=is_group,
    )
    eff_owner = f"human:{operator}" if enabled else ("external_agent" if sub.mode == "external_mcp" else "ai")
    set_customer_takeover(
        cust,
        enabled=enabled,
        reason=reason or ("人工接管会话" if enabled else ""),
        owner=eff_owner,
    )
    cancelled_cnt = 0
    in_flight_cnt = 0
    if enabled:
        cancelled_cnt = await cancel_pending_outbound_for_customer(
            session,
            subscription_id=sub.id,
            customer_name=cust.customer_name,
            customer_id=cust.id,
        )
        in_flight_cnt = await count_inflight_accepted_outbound_for_customer(
            session,
            subscription_id=sub.id,
            customer_name=cust.customer_name,
            customer_id=cust.id,
        )

    if not enabled:
        from app.services.wechat_operator_relay import cancel_customer_forwards
        await cancel_customer_forwards(session, sub.id, cust.id)

    ev_meta = {
        "human_takeover": bool(enabled),
        "takeover_version": int(cust.takeover_version or 0),
        "assigned_owner": cust.assigned_owner,
        "operator": operator,
        "cancelled_queued_count": cancelled_cnt,
        "in_flight_accepted_count": in_flight_cnt,
    }
    if extra_meta:
        ev_meta.update(extra_meta)
    # Consumers key verified conversations by stable reference, not our customer row ID.
    stable_id = (cust.stable_contact_id or "").strip()
    if (
        not cust.is_group
        and cust.stable_contact_verified
        and int(cust.stable_contact_binding_version or 0) == int(sub.binding_version or 1)
        and is_valid_wechat_id(stable_id)
    ):
        ev_meta["customer_ref"] = f"stable:{stable_id}"
    ev, _ = await append_channel_event(
        session,
        sub=sub,
        event_type="takeover_changed",
        customer_name=cust.customer_name,
        customer_id=cust.id,
        is_group=bool(cust.is_group),
        direction="system",
        content_text=reason if enabled else "已释放人工接管",
        meta_json=ev_meta,
    )
    record_audit_log(
        session,
        sub=sub,
        actor=actor,
        customer_name=cust.customer_name,
        action_taken="takeover_enable" if enabled else "takeover_release",
        action_detail=(
            f"操作人={operator}；takeover_version={cust.takeover_version}"
            + (f"；已取消待发={cancelled_cnt}" if cancelled_cnt else "")
            + (f"；原因={reason}" if reason else "")
        ),
        is_group=bool(cust.is_group),
        status="takeover_enabled" if enabled else "takeover_released",
    )
    await session.flush()
    return cust, cancelled_cnt, ev


def _resolve_notification_source_slot(
    raw_payload: dict[str, Any],
) -> tuple[str, int | None, str]:
    slot_values: list[str] = []
    for key in ("clone_slot", "wechat_clone_slot"):
        if key not in raw_payload or raw_payload[key] is None:
            continue
        raw_val = raw_payload[key]
        if not isinstance(raw_val, str):
            return "", None, "INVALID_SLOT_FORMAT"
        cleaned = raw_val.strip()
        if cleaned not in ("primary", "clone"):
            return "", None, "UNKNOWN_CLONE_SLOT"
        slot_values.append(cleaned)
    if len(set(slot_values)) > 1:
        return "", None, "CONFLICTING_CLONE_SLOTS"

    parsed_uids: list[int] = []
    for uid_key in ("android_user_id", "user_id"):
        if uid_key not in raw_payload or raw_payload[uid_key] is None:
            continue
        raw_uid = raw_payload[uid_key]
        if type(raw_uid) is bool:
            return "", None, "INVALID_ANDROID_USER_ID"
        if type(raw_uid) is int:
            if raw_uid < 0:
                return "", None, "INVALID_ANDROID_USER_ID"
            parsed_uids.append(raw_uid)
        elif isinstance(raw_uid, str) and re.fullmatch(r"[0-9]+", raw_uid.strip()):
            parsed_uids.append(int(raw_uid.strip()))
        else:
            return "", None, "INVALID_ANDROID_USER_ID"
    if len(set(parsed_uids)) > 1:
        return "", None, "CONFLICTING_ANDROID_USER_IDS"
    resolved_uid = parsed_uids[0] if parsed_uids else None

    resolved_is_clone: bool | None = None
    if "is_clone" in raw_payload and raw_payload["is_clone"] is not None:
        raw_is_clone = raw_payload["is_clone"]
        if type(raw_is_clone) is not bool:
            return "", None, "INVALID_IS_CLONE"
        resolved_is_clone = raw_is_clone

    implied_slots: list[str] = []
    if slot_values:
        implied_slots.append(slot_values[0])
    if resolved_uid is not None:
        implied_slots.append("clone" if resolved_uid > 0 else "primary")
    if resolved_is_clone is not None:
        implied_slots.append("clone" if resolved_is_clone else "primary")

    if len(set(implied_slots)) > 1:
        return "", None, "CONFLICTING_SOURCE_SIGNALS"
    return (implied_slots[0] if implied_slots else ""), resolved_uid, ""


async def _serialize_sqlite_reconcile(session: AsyncSession, *, device_id: str = "", sub_id: str = "") -> None:
    # SQLite ignores FOR UPDATE. Start the write transaction before reading the snapshot.
    if session.get_bind().dialect.name == "sqlite":
        scope = "id=:value" if sub_id else "bound_device_id=:value"
        await session.execute(
            text(f"UPDATE service_subscriptions SET event_seq=event_seq WHERE {scope}"),
            {"value": sub_id or device_id},
        )


async def record_device_home_patrol_clean(
    db,
    ws_hub,
    *,
    device_id: str,
    payload: dict[str, Any] | None = None,
) -> bool:
    raw = payload or {}
    # Dual-path fail-closed unread reconciliation:
    # Path A (global): top_header_clean == True (`微信` with zero unread count) && verified_contacts_clean == True.
    # Path B (managed-contact scoped): top_header_clean is False (unrelated groups/chats still unread),
    #   reconcile_scope == "managed_contacts_complete", reconcile_direct_visit == True,
    #   reconcile_epoch matches server-issued epoch, and reconciled_stable_contact_ids covers EVERY
    #   authoritative permanent verified managed contact for this binding (non-empty).
    # Legacy/partial top_header_clean == False payloads remain strictly rejected (P1-03).
    if raw.get("verified_contacts_clean") is not True:
        return False
    raw_top_clean = raw.get("top_header_clean")
    if type(raw_top_clean) is not bool:
        return False
    is_global_clean = raw_top_clean is True
    is_scoped_clean = (
        not is_global_clean
        and raw.get("reconcile_scope") == "managed_contacts_complete"
        and raw.get("reconcile_direct_visit") is True
    )
    if not is_global_clean and not is_scoped_clean:
        return False

    slot, uid, source_error = _resolve_notification_source_slot(raw)
    if source_error or slot != "primary" or uid != 0 or type(raw.get("android_user_id")) is not int:
        return False
    if str(raw.get("wechat_clone_slot") or "").strip().lower() != "primary":
        return False
    sub_id = str(raw.get("subscription_id") or "").strip()
    verified_wxid = str(raw.get("verified_wechat_id") or "").strip()
    raw_bv = raw.get("binding_version")
    if not sub_id or not verified_wxid or type(raw_bv) is not int or raw_bv <= 0:
        return False

    scoped_epoch = raw.get("reconcile_epoch")
    if not isinstance(scoped_epoch, str) or not scoped_epoch:
        return False
    reconciled_ids: set[str] = set()
    if is_scoped_clean:
        raw_ids = raw.get("reconciled_stable_contact_ids")
        if not isinstance(raw_ids, list) or not raw_ids:
            return False
        for item in raw_ids:
            if not isinstance(item, str) or not item.strip():
                return False
            reconciled_ids.add(item.strip())
        if len(reconciled_ids) != len(raw_ids):
            return False

    sess = ws_hub.get_session(device_id) if (ws_hub is not None and device_id) else None
    if sess is None or not getattr(sess, "registered", False):
        return False
    async with db.session_factory() as session:
        await _serialize_sqlite_reconcile(session, sub_id=sub_id)
        sub = await session.get(ServiceSubscription, sub_id, with_for_update=True)
        if (sub is None or sub.status != "active" or sub.service_code != "wechat_cs"
                or sub.channel_type != "device_wechat" or (sub.expires_at and _as_utc(sub.expires_at) <= utcnow())):
            return False
        if (sub.bound_device_id or "").strip() != device_id:
            return False
        if (sub.wechat_clone_slot or "primary") != "primary":
            return False
        if int(sub.binding_version or 1) != raw_bv:
            return False
        if (sub.wechat_id or "").strip() != verified_wxid:
            return False
        from app.services.wechat_cs_device_assignment import (
            compute_reconcile_epoch,
            extract_authoritative_permanent_contacts,
            reconcile_tail_proofs,
        )

        if scoped_epoch != compute_reconcile_epoch(sub, await reconcile_tail_proofs(session, sub)):
            return False
        if is_scoped_clean:
            expected_contacts = extract_authoritative_permanent_contacts(
                sub,
                device_id=device_id,
                binding_version=raw_bv,
                verified_wechat_id=verified_wxid,
            )
            expected_ids = {c["stable_contact_id"] for c in expected_contacts if c.get("stable_contact_id")}
            customer_ids = {c["stable_contact_id"] for c in expected_contacts if c["live_role"] == "customer"}
            verified = (await session.scalars(select(WeChatCsCustomer.stable_contact_id).where(
                WeChatCsCustomer.subscription_id == sub_id,
                WeChatCsCustomer.stable_contact_binding_version == raw_bv,
                WeChatCsCustomer.stable_contact_verified.is_(True),
                WeChatCsCustomer.is_group.is_(False),
            ))).all()
            if not expected_ids or expected_ids != reconciled_ids or not set(verified).issubset(customer_ids):
                return False
        if getattr(sess, "closed", False) or (getattr(sess, "ws_session_id", None) and ws_hub.get_session(device_id) is not sess):
            return False
        if sub.needs_unread_reconcile:
            sub.needs_unread_reconcile = False
            await session.commit()
            return True
    return False


async def record_device_notification_event(
    db,
    *,
    device_id: str,
    pkg: str,
    title: str,
    text: str,
    ts_ms: int = 0,
    payload: dict[str, Any] | None = None,
    ws_hub=None,
) -> list[str]:
    """
    Handles Android `NOTIFICATION_RECEIVED` events for WeChat.
    Persists per-account `notification_hint` events (with deduplication) and returns
    subscription IDs that should wake up official auto-patrol (never auto-replying in external_mcp mode).
    """
    clean_pkg = (pkg or "").strip()
    if clean_pkg and clean_pkg != WECHAT_PACKAGE and not clean_pkg.startswith(WECHAT_PACKAGE):
        return []

    raw_payload = payload or {}
    hint_slot, resolved_uid, source_err = _resolve_notification_source_slot(raw_payload)
    if source_err:
        logger.warning(
            "WECHAT_NOTIFICATION rejected device=%s reason=%s",
            device_id,
            source_err,
        )
        return []
    wake_sub_ids: list[str] = []

    async with db.session_factory() as session:
        await _serialize_sqlite_reconcile(session, device_id=device_id)
        subs = list(
            (
                await session.execute(
                    select(ServiceSubscription).where(
                        ServiceSubscription.service_code == "wechat_cs",
                        ServiceSubscription.status == "active",
                        ServiceSubscription.bound_device_id == device_id,
                    ).order_by(ServiceSubscription.id).with_for_update()
                )
            ).scalars().all()
        )
        if not subs:
            return []

        now = utcnow()
        valid_subs = [
            s
            for s in subs
            if _as_utc(s.expires_at) is None or _as_utc(s.expires_at) >= now
        ]
        if not valid_subs:
            return []

        dev_row = await session.get(Device, device_id)
        dev_caps = {str(x) for x in (dev_row.capabilities or [])} if dev_row is not None else set()
        ws_sess = ws_hub.get_session(device_id) if (ws_hub is not None and device_id) else None
        sess_caps = (
            {str(x) for x in (getattr(ws_sess, "capabilities", None) or [])}
            if (ws_sess is not None and getattr(ws_sess, "registered", False))
            else set()
        )
        dual_on_device = "dual_wechat_present" in (dev_caps | sess_caps) or len(subs) > 1

        if hint_slot:
            slot_subs = [s for s in valid_subs if (s.wechat_clone_slot or "primary") == hint_slot]
            if len(slot_subs) > 1:
                for s in slot_subs:
                    s.require_unread_reconcile()
                await session.commit()
                return []
            matched_subs = slot_subs
            ambiguous_multi = False
        elif dual_on_device:
            matched_subs = []
            ambiguous_multi = True
        else:
            matched_subs = valid_subs
            ambiguous_multi = False

        if not matched_subs:
            if ambiguous_multi:
                for s in valid_subs:
                    s.require_unread_reconcile()
                await session.commit()
            return []

        occ = datetime.fromtimestamp(ts_ms / 1000.0, tz=timezone.utc) if ts_ms and ts_ms > 1_000_000_000_000 else now
        digest = hashlib.sha256(f"{title.strip()}|{text.strip()}".encode("utf-8")).hexdigest()[:16]
        operator_diverts: list[dict[str, Any]] = []

        from app.core.security import constant_time_equals, hash_secret
        from app.db.models import WeChatCsOperatorPairing
        from app.services.wechat_operator_relay import (
            get_operator_relay_config,
            is_operator_private_chat,
            parse_pairing_code,
        )

        for sub in matched_subs:
            sender_wxid = str(raw_payload.get("sender_wechat_id") or "").strip()
            clean_title = title.strip()
            raw_text = str(raw_payload.get("full_text") or text or "").strip()
            pairing_code = parse_pairing_code(raw_text)
            raw_conf = str(raw_payload.get("identity_confidence") or "unverified").strip()
            safe_notif_conf = "simulated" if raw_conf == "simulated" else "unverified"
            is_group_notif = bool(raw_payload.get("is_group", False))
            cfg = get_operator_relay_config(sub)
            is_bound_operator = bool(
                not is_group_notif
                and cfg["binding_state"] == "bound"
                and (
                    (cfg["operator_wechat_id"] and sender_wxid and sender_wxid == cfg["operator_wechat_id"])
                    or (cfg["operator_display_name"] and clean_title and clean_title == cfg["operator_display_name"])
                )
            )
            known_operator_chat = bool(
                not is_group_notif
                and (
                    is_operator_private_chat(sub, sender_name=clean_title, sender_wechat_id=sender_wxid)
                    or is_bound_operator
                )
            )
            has_valid_pairing = False
            if cfg["enabled"] and pairing_code is not None and not is_group_notif and not known_operator_chat:
                code_digest = hash_secret(pairing_code)
                cand_rows = list(
                    (
                        await session.execute(
                            select(WeChatCsOperatorPairing).where(
                                WeChatCsOperatorPairing.subscription_id == sub.id,
                                WeChatCsOperatorPairing.status == "pending",
                            )
                        )
                    ).scalars().all()
                )
                for cand in cand_rows:
                    exp_at = _as_utc(cand.expires_at)
                    if exp_at is not None and exp_at < now:
                        continue
                    if int(cand.binding_version or 1) != int(sub.binding_version or 1):
                        continue
                    if int(getattr(cand, "relay_binding_version", 1) or 1) != int(cfg["relay_binding_version"]):
                        continue
                    if constant_time_equals(cand.code_hash, code_digest):
                        has_valid_pairing = True
                        break
            if known_operator_chat or has_valid_pairing:
                if cfg["enabled"] and not ambiguous_multi:
                    can_deliver_receipt = bool(
                        (sub.channel_type or "device_wechat") == "device_wechat"
                        and sub.status == "active"
                        and (sub.bound_device_id or "").strip() == device_id
                    )
                    operator_diverts.append(
                        {
                            "sub_id": sub.id,
                            "text": raw_text,
                            "sender_display_name": clean_title,
                            "sender_wechat_id": sender_wxid if safe_notif_conf == "simulated" else "",
                            "device_id": device_id,
                            "clone_slot": hint_slot,
                            "source_msg_id": str(raw_payload.get("source_msg_id") or ""),
                            "stable_contact_id": str(raw_payload.get("stable_contact_id") or "") if safe_notif_conf == "simulated" else "",
                            "stable_contact_id_verified": False,
                            "identity_confidence": safe_notif_conf,
                            "from_authenticated_device_ws": True,
                            "is_self_echo": bool(raw_payload.get("is_self_echo", False)),
                            "is_quote_reply": bool(raw_payload.get("is_quote_reply", False)),
                            "quoted_msg_id": str(raw_payload.get("quoted_msg_id") or ""),
                            "quoted_sender_account": str(raw_payload.get("quoted_sender_account") or ""),
                            "deliver_receipt_to_device": can_deliver_receipt,
                        }
                    )
                continue

            sub.last_notification_at = now
            if ambiguous_multi:
                sub.require_unread_reconcile()
            dedupe_key = f"notif:{device_id}:{sub.wechat_clone_slot}:{ts_ms or int(now.timestamp())}:{digest}"
            cname = clean_title if clean_title and clean_title not in ("微信", "WeChat") else ""
            _, created = await append_channel_event(
                session,
                sub=sub,
                event_type="notification_hint",
                customer_name=cname,
                source_msg_id=str(raw_payload.get("source_msg_id") or ""),
                dedupe_key=dedupe_key,
                direction="inbound",
                msg_type="text",
                content_text="",
                raw_summary=text.strip()[:300],
                needs_read_confirm=True,
                reconcile_warning=(
                    "同一物理设备绑定了多个微信账号槽位，通知未携带分身标识，请按槽位分别核对未读会话"
                    if ambiguous_multi
                    else ""
                ),
                meta_json={
                    "pkg": clean_pkg or WECHAT_PACKAGE,
                    "title": clean_title,
                    "ts_ms": ts_ms,
                    "clone_slot": hint_slot or sub.wechat_clone_slot or "primary",
                    "wechat_clone_slot": hint_slot or sub.wechat_clone_slot or "primary",
                    "binding_version": int(sub.binding_version or 1),
                    "android_user_id": resolved_uid if resolved_uid is not None else 0,
                    "is_group": bool(raw_payload.get("is_group", False)),
                    "source_proof": str(raw_payload.get("source_proof") or ""),
                    "stable_contact_id": "",
                    "stable_contact_id_verified": False,
                    "identity_confidence": "unverified",
                    "real_device": str(raw_payload.get("source_proof") or "") == "notification_listener_user_handle",
                },
                occurred_at=occ,
            )
            if (
                created
                and not ambiguous_multi
                and sub.auto_reply_enabled
                and sub.mode in ("official_agent", "hybrid")
                and not sub.external_reply_only
            ):
                wake_sub_ids.append(sub.id)

        await session.commit()

    if operator_diverts:
        from app.services.wechat_operator_relay import handle_operator_message_event

        for divert in operator_diverts:
            try:
                await handle_operator_message_event(db, ws_hub, **divert)
            except Exception:
                logger.warning("Failed to handle diverted operator relay notification for sub %s", divert["sub_id"])
    if ws_hub is not None:
        from app.services.wechat_verified_chat_prepare import maybe_schedule_verified_chat_follow_wake

        try:
            await maybe_schedule_verified_chat_follow_wake(
                db,
                ws_hub,
                device_id=device_id,
                payload=raw_payload,
            )
        except Exception as exc:
            logger.warning(
                "Verified chat follow wake failed device=%s error_code=FOLLOW_WAKE_ERROR exc_type=%s",
                device_id,
                type(exc).__name__,
            )
    return wake_sub_ids


async def record_device_connection_change(
    db,
    *,
    device_id: str,
    connected: bool,
) -> None:
    """Persists device offline / reconnect events and marks subscriptions for unread reconciliation."""
    async with db.session_factory() as session:
        await _serialize_sqlite_reconcile(session, device_id=device_id)
        subs = list(
            (
                await session.execute(
                    select(ServiceSubscription).where(
                        ServiceSubscription.service_code == "wechat_cs",
                        ServiceSubscription.status == "active",
                        ServiceSubscription.bound_device_id == device_id,
                    ).order_by(ServiceSubscription.id).with_for_update()
                )
            ).scalars().all()
        )
        if not subs:
            return

        now = utcnow()
        for sub in subs:
            sub.require_unread_reconcile()
            if connected:
                sub.last_device_reconnect_at = now
                warning = "设备已重连，离线期间可能存在未捕获通知，请重新核对未读消息列表；无法补回的历史消息需人工确认"
                await append_channel_event(
                    session,
                    sub=sub,
                    event_type="device_online",
                    direction="system",
                    content_text="绑定真机已上线",
                    needs_read_confirm=True,
                    reconcile_warning=warning,
                    meta_json={"device_id": device_id},
                    occurred_at=now,
                )
                await append_channel_event(
                    session,
                    sub=sub,
                    event_type="resync_required",
                    direction="system",
                    content_text="设备断线恢复后需重拉未读列表",
                    needs_read_confirm=True,
                    reconcile_warning=warning,
                    meta_json={"device_id": device_id, "reason": "device_reconnected"},
                    occurred_at=now,
                )
                record_audit_log(
                    session,
                    sub=sub,
                    actor="system",
                    device_id=device_id,
                    action_taken="device_reconnect",
                    action_detail=warning,
                    status="device_online",
                )
            else:
                sub.last_device_disconnect_at = now
                await append_channel_event(
                    session,
                    sub=sub,
                    event_type="device_offline",
                    direction="system",
                    content_text="绑定真机已离线，该账号已暂停收发",
                    needs_read_confirm=True,
                    reconcile_warning="绑定设备已离线，禁止改用其他在线手机，恢复连接后需重核未读",
                    meta_json={"device_id": device_id},
                    occurred_at=now,
                )
                record_audit_log(
                    session,
                    sub=sub,
                    actor="system",
                    device_id=device_id,
                    action_taken="device_disconnect",
                    action_detail="绑定设备离线，已暂停该客服账号通道",
                    status="device_offline",
                )
        await session.commit()


def evaluate_subscription_wechat_login_state(
    dev: Device | None,
    ws_hub,
    sub: ServiceSubscription,
) -> dict[str, Any]:
    now = utcnow()
    exp = _as_utc(sub.expires_at)
    active_sub = sub.status == "active" and (exp is None or exp > now)
    channel_ok = (sub.channel_type or "device_wechat").strip() == "device_wechat"
    slot_ok = (sub.wechat_clone_slot or "primary").strip() == "primary"
    dev_id = (sub.bound_device_id or "").strip()
    wxid = (sub.wechat_id or "").strip()
    bv = int(getattr(sub, "binding_version", 1) or 1)
    ws_online = bool(ws_hub is not None and dev_id and ws_hub.is_connected(dev_id))
    simulated = is_simulated_device(dev, ws_hub, dev_id) if dev_id else False

    login_rec = None
    active_cnt = 0
    if active_sub and channel_ok and slot_ok and dev_id and wxid and ws_online and not simulated:
        login_rec = ws_hub.get_wechat_login_verification(
            dev_id,
            sub.id,
            binding_version=bv,
            wechat_id=wxid,
            clone_slot="primary",
        )
        active_cnt = ws_hub.count_active_contact_verifications(
            dev_id,
            sub.id,
            binding_version=bv,
            wechat_id=wxid,
        )

    is_logged_in = login_rec is not None
    return {
        "wechat_login_state": "logged_in" if is_logged_in else "unknown",
        "verified_wechat_id": login_rec["verified_wechat_id"] if is_logged_in else "",
        "device_id": dev_id if is_logged_in else "",
        "ws_session_id": login_rec["ws_session_id"] if is_logged_in else "",
        "verified_at": login_rec["verified_at"].isoformat() if (is_logged_in and login_rec.get("verified_at")) else None,
        "expires_at": login_rec["expires_at"].isoformat() if (is_logged_in and login_rec.get("expires_at")) else None,
        "active_contact_verification_count": active_cnt,
    }


def _persist_permanent_verification_on_sub(
    sub: ServiceSubscription,
    *,
    device_id: str,
    binding_version: int,
    verified_wechat_id: str,
    wechat_clone_slot: str,
    ctv_rec: dict[str, Any] | None,
) -> None:
    if ctv_rec is None:
        return
    ctv_id = str(ctv_rec.get("contact_verification_id") or "").strip()
    stable_id = str(ctv_rec.get("stable_contact_id") or "").strip()
    display_name = str(ctv_rec.get("contact_display_name") or "").strip()
    live_role = str(ctv_rec.get("live_role") or "").strip()
    source_proof = str(ctv_rec.get("source_proof") or "").strip()
    if not ctv_id or not stable_id or not display_name or live_role not in ("customer", "operator"):
        return
    verified_at = ctv_rec.get("verified_at")
    verified_iso = verified_at.isoformat() if isinstance(verified_at, datetime) else utcnow().isoformat()

    channel_cfg = dict(sub.channel_config_json or {})
    prev = channel_cfg.get("permanent_verifications")
    if (
        isinstance(prev, dict)
        and int(prev.get("binding_version") or 0) == int(binding_version)
        and str(prev.get("device_id") or "").strip() == device_id
        and str(prev.get("verified_wechat_id") or "").strip() == verified_wechat_id
        and str(prev.get("wechat_clone_slot") or "primary").strip() == wechat_clone_slot
    ):
        contacts_map = dict(prev.get("contacts") or {})
    else:
        contacts_map = {}

    if sub.needs_unread_reconcile and f"{live_role}:{stable_id}" not in contacts_map:
        sub.require_unread_reconcile()
    contacts_map[f"{live_role}:{stable_id}"] = {
        "contact_verification_id": ctv_id,
        "stable_contact_id": stable_id,
        "contact_display_name": display_name,
        "live_role": live_role,
        "source_proof": source_proof,
        "dedupe_key": str(ctv_rec.get("dedupe_key") or ""),
        "verified_at": verified_iso,
    }
    channel_cfg["permanent_verifications"] = {
        "binding_version": int(binding_version),
        "device_id": device_id,
        "verified_wechat_id": verified_wechat_id,
        "wechat_clone_slot": wechat_clone_slot,
        "login_source_proof": source_proof,
        "login_verified_at": verified_iso,
        "contacts": contacts_map,
    }
    sub.channel_config_json = channel_cfg


def clear_persisted_permanent_verifications_on_sub(
    sub: ServiceSubscription,
    *,
    live_role: str | None = None,
    contact_verification_id: str | None = None,
) -> bool:
    channel_cfg = dict(sub.channel_config_json or {})
    prev = channel_cfg.get("permanent_verifications")
    if not isinstance(prev, dict):
        return False
    if live_role is None and not contact_verification_id:
        channel_cfg.pop("permanent_verifications", None)
        sub.channel_config_json = channel_cfg
        return True
    contacts_map = dict(prev.get("contacts") or {})
    removed = False
    for key in list(contacts_map.keys()):
        item = contacts_map.get(key)
        if not isinstance(item, dict):
            contacts_map.pop(key, None)
            removed = True
            continue
        if live_role is not None and item.get("live_role") == live_role:
            contacts_map.pop(key, None)
            removed = True
        elif contact_verification_id and item.get("contact_verification_id") == contact_verification_id:
            contacts_map.pop(key, None)
            removed = True
    if not removed:
        return False
    updated_perm = dict(prev)
    updated_perm["contacts"] = contacts_map
    channel_cfg["permanent_verifications"] = updated_perm
    sub.channel_config_json = channel_cfg
    return True


async def rehydrate_device_permanent_verifications(
    db,
    ws_hub,
    *,
    device_id: str,
) -> int:
    clean_dev = (device_id or "").strip()
    if not clean_dev or ws_hub is None:
        return 0
    restored = 0
    now = utcnow()
    async with db.session_factory() as session:
        dev_row = await session.get(Device, clean_dev)
        if is_simulated_device(dev_row, ws_hub, clean_dev):
            return 0
        subs = list(
            (
                await session.execute(
                    select(ServiceSubscription).where(
                        ServiceSubscription.service_code == "wechat_cs",
                        ServiceSubscription.status == "active",
                        ServiceSubscription.bound_device_id == clean_dev,
                    )
                )
            ).scalars().all()
        )
        for sub in subs:
            exp = _as_utc(sub.expires_at)
            if exp is not None and exp <= now:
                continue
            if (sub.channel_type or "device_wechat").strip() != "device_wechat":
                continue
            if (sub.wechat_clone_slot or "primary").strip() != "primary":
                continue
            wxid = (sub.wechat_id or "").strip()
            cur_bv = int(sub.binding_version or 1)
            if not wxid or cur_bv <= 0:
                continue
            perm = (sub.channel_config_json or {}).get("permanent_verifications")
            if not isinstance(perm, dict):
                continue
            if (
                int(perm.get("binding_version") or 0) != cur_bv
                or str(perm.get("device_id") or "").strip() != clean_dev
                or str(perm.get("verified_wechat_id") or "").strip() != wxid
                or str(perm.get("wechat_clone_slot") or "primary").strip() != "primary"
            ):
                continue
            login_at = _parse_utc_iso8601(perm.get("login_verified_at")) or now
            raw_contacts = perm.get("contacts")
            contact_items: list[dict[str, Any]] = []
            if isinstance(raw_contacts, dict):
                for raw_item in raw_contacts.values():
                    if not isinstance(raw_item, dict):
                        continue
                    item_copy = dict(raw_item)
                    item_copy["verified_at"] = _parse_utc_iso8601(raw_item.get("verified_at")) or login_at
                    contact_items.append(item_copy)
            ws_hub.restore_permanent_wechat_verifications(
                clean_dev,
                subscription_id=sub.id,
                binding_version=cur_bv,
                verified_wechat_id=wxid,
                wechat_clone_slot="primary",
                login_source_proof=str(perm.get("login_source_proof") or "media_projection_contact_profile"),
                login_verified_at=login_at,
                contacts=contact_items,
            )
            restored += 1
    return restored


def evaluate_device_verification_capability(
    dev: Device | None,
    ws_hub,
    sub: ServiceSubscription,
) -> dict[str, Any]:
    """
    Computes what verification capabilities the bound device actually provides.
    Never infers real-device trust from self-reported HTTP fields or pairing codes alone.
    """
    dev_id = (sub.bound_device_id or "").strip()
    sess = ws_hub.get_session(dev_id) if (ws_hub is not None and dev_id) else None
    online = bool(sess is not None and sess.registered)
    raw_caps = list(sess.capabilities or []) if (sess is not None and sess.capabilities) else (
        list(dev.capabilities or []) if (dev is not None and dev.capabilities) else []
    )
    cap_set = set(str(c) for c in raw_caps)

    supports_clone_slot_isolation = "wechat_clone_isolation" in cap_set
    supports_in_app_account_check = "wechat_in_app_account_check" in cap_set
    supports_stable_contact_id = "wechat_stable_contact_id" in cap_set
    supports_contact_profile_verify = "wechat_contact_profile_verify" in cap_set
    dual_wechat_detected = "dual_wechat_present" in cap_set
    is_simulated_device = "simulated_test_device" in cap_set

    gaps: list[str] = []
    if not dev_id:
        gaps.append("未绑定专属手机设备")
    elif not online:
        gaps.append("绑定手机当前离线，无法获取设备侧实时核验能力")
    if not supports_clone_slot_isolation:
        gaps.append("设备未上报主微信/系统分身槽位隔离能力（wechat_clone_isolation）")
    if not supports_in_app_account_check:
        gaps.append("设备未上报应用内切换微信账号识别能力（wechat_in_app_account_check）")
    if not supports_stable_contact_id:
        gaps.append("设备仅支持显示名/昵称，缺少可持续核验联系人真实 ID 的能力（wechat_stable_contact_id）")

    from app.config import settings

    if is_simulated_device and settings.is_prod:
        gaps.append("生产环境严禁模拟测试设备伪装真机核验")

    return {
        "device_id": dev_id,
        "device_online": online,
        "bound_clone_slot": (sub.wechat_clone_slot or "primary").strip(),
        "bound_wechat_id": (sub.wechat_id or "").strip(),
        "supports_clone_slot_isolation": supports_clone_slot_isolation,
        "supports_in_app_account_check": supports_in_app_account_check,
        "supports_stable_contact_id": supports_stable_contact_id,
        "supports_contact_profile_verify": supports_contact_profile_verify,
        "dual_wechat_detected": dual_wechat_detected,
        "is_simulated_device": is_simulated_device,
        "ready_for_operator_binding_verification": online and supports_clone_slot_isolation and supports_stable_contact_id and not (is_simulated_device and settings.is_prod),
        "gaps": gaps,
    }


async def validate_bound_device_for_sub(
    session: AsyncSession,
    ws_hub,
    sub: ServiceSubscription,
    *,
    require_identity: bool = False,
) -> tuple[bool, str, str]:
    """
    Deterministic channel/device/account validation.
    Never falls back to `connected_device_ids()[0]` or another online device!
    """
    channel_type = (sub.channel_type or "device_wechat").strip()
    if channel_type != "device_wechat":
        return False, "CHANNEL_NOT_ENABLED", f"通道 {channel_type} 当前仅预留边界，尚未启用"

    exp = _as_utc(sub.expires_at)
    if sub.status != "active" or (exp is not None and exp < utcnow()):
        return False, "SUBSCRIPTION_INACTIVE", "当前客服订阅已暂停或过期"

    if require_identity and not (sub.wechat_account_name or "").strip() and not (sub.wechat_id or "").strip():
        return False, "IDENTITY_UNKNOWN", "当前客服账号未绑定微信昵称或微信号，身份不明，已暂停并转人工确认"

    dev_id = (sub.bound_device_id or "").strip()
    if not dev_id:
        return False, "DEVICE_UNBOUND", "当前客服实例尚未绑定专属手机设备，禁止改用其他在线手机"

    dev = await session.get(Device, dev_id)
    if dev is not None:
        owner_ok = dev.owner_user_id in (None, sub.user_id)
        tenant_ok = bool(sub.tenant_id and dev.tenant_id == sub.tenant_id)
        if not (owner_ok or tenant_ok):
            return False, "DEVICE_OWNERSHIP_MISMATCH", f"设备 {dev_id} 归属校验失败，已拒绝操作"

    if ws_hub is None or not ws_hub.is_connected(dev_id):
        return False, "DEVICE_OFFLINE", f"绑定客服手机 {dev_id} 当前离线，已暂停该账号收发（禁止改用其他在线手机）"

    return True, "", ""


def _assert_action_ok(rpc_res: dict[str, Any] | None, step_label: str) -> dict[str, Any]:
    if not isinstance(rpc_res, dict):
        raise RuntimeError(f"ACTION_INVALID_RESPONSE: {step_label} 返回格式无效")
    if rpc_res.get("ok") is False:
        err_code = str(rpc_res.get("error_code") or "ACTION_FAILED")
        detail = str(rpc_res.get("detail") or rpc_res.get("error") or f"{step_label} 执行失败")
        raise RuntimeError(f"{err_code}: {detail}")
    return rpc_res


def _assert_obs_matches_bound_wechat(
    obs_dict: dict[str, Any],
    *,
    expected_clone_slot: str,
    expected_wechat_id: str = "",
    expected_wechat_account_name: str = "",
) -> None:
    """Distinguishes OS clone slots from in-app account switches and blocks any mismatch or self-contradiction."""
    win_source = str(obs_dict.get("wechat_window_source") or "").strip().lower()
    block_code = str(obs_dict.get("block_error_code") or "").strip()
    raw_iso = obs_dict.get("isolation_blocked")
    isolation_blocked = raw_iso is True or (isinstance(raw_iso, str) and raw_iso.strip().lower() == "true")
    if win_source == "clone_b" or block_code in {"CLONE_SLOT_MISMATCH", "CLONE_WECHAT_BLOCKED", "WECHAT_CLONE_BLOCKED"}:
        raise RuntimeError(
            "CLONE_SLOT_MISMATCH: 当前处于微信分身槽位，与客服绑定槽位不符，禁止跨分身操控"
        )
    if block_code == "WECHAT_SOURCE_UNKNOWN" or win_source == "unknown":
        raise RuntimeError(
            "WECHAT_SOURCE_UNKNOWN: 检测到微信窗口来源不明，无法确认绑定主微信，已阻断操控"
        )
    if block_code == "IN_APP_ACCOUNT_SWITCHED":
        raise RuntimeError(
            "IN_APP_ACCOUNT_SWITCHED: 检测到应用内微信账号与绑定客服不符，已阻断操控"
        )
    if isolation_blocked:
        raise RuntimeError(
            "WECHAT_ISOLATION_BLOCKED: 当前设备处于微信隔离阻断状态，无法确认绑定主微信，已阻断操控"
        )

    explicit_slots = {
        val
        for val in (
            str(obs_dict.get("active_clone_slot") or "").strip(),
            str(obs_dict.get("clone_slot") or "").strip(),
            str(obs_dict.get("wechat_clone_slot") or "").strip(),
        )
        if val
    }
    if len(explicit_slots) > 1:
        raise RuntimeError(
            "CLONE_SLOT_MISMATCH: 检测到设备上报的分身槽位字段自相矛盾，禁止跨分身操控"
        )
    raw_slot = next(iter(explicit_slots), "")

    uid_slots: set[str] = set()
    for uid_key in ("android_user_id", "user_id"):
        if uid_key in obs_dict and obs_dict[uid_key] is not None:
            raw_uid = obs_dict[uid_key]
            if isinstance(raw_uid, bool):
                raise RuntimeError("CLONE_SLOT_MISMATCH: 设备上报的 Android 用户槽位格式无效，禁止操控")
            try:
                uid_val = int(raw_uid)
            except Exception as exc:
                raise RuntimeError("CLONE_SLOT_MISMATCH: 设备上报的 Android 用户槽位无法解析，禁止操控") from exc
            if uid_val < 0:
                raise RuntimeError("CLONE_SLOT_MISMATCH: 设备上报的 Android 用户槽位非法，禁止操控")
            uid_slots.add("clone" if uid_val > 0 else "primary")
    if len(uid_slots) > 1:
        raise RuntimeError("CLONE_SLOT_MISMATCH: 检测到 Android 用户槽位字段自相矛盾，禁止跨分身操控")
    uid_slot = next(iter(uid_slots), "")
    if uid_slot and raw_slot and uid_slot != raw_slot:
        raise RuntimeError(
            "CLONE_SLOT_MISMATCH: 检测到活跃分身槽位与 Android 用户槽位自相矛盾，禁止跨分身操控"
        )
    if not raw_slot and uid_slot:
        raw_slot = uid_slot

    if "is_clone" in obs_dict and obs_dict["is_clone"] is not None:
        raw_is_clone = obs_dict["is_clone"]
        if not isinstance(raw_is_clone, bool):
            raise RuntimeError("CLONE_SLOT_MISMATCH: 设备上报的 is_clone 字段无效，禁止操控")
        clone_flag_slot = "clone" if raw_is_clone else "primary"
        if raw_slot and clone_flag_slot != raw_slot:
            raise RuntimeError(
                "CLONE_SLOT_MISMATCH: 检测到分身标记与活跃槽位自相矛盾，禁止跨分身操控"
            )
        if not raw_slot:
            raw_slot = clone_flag_slot

    if raw_slot and raw_slot != expected_clone_slot:
        raise RuntimeError(
            f"CLONE_SLOT_MISMATCH: 当前处于「{raw_slot}」分身槽位，与客服绑定槽位「{expected_clone_slot}」不符，禁止跨分身操控"
        )

    obs_wxid = str(obs_dict.get("logged_in_wechat_id") or "").strip()
    obs_wxname = str(obs_dict.get("logged_in_wechat_account_name") or "").strip()
    exp_wxid = (expected_wechat_id or "").strip()
    exp_name = (expected_wechat_account_name or "").strip()
    if obs_wxid and exp_wxid and obs_wxid != exp_wxid:
        raise RuntimeError(
            f"IN_APP_ACCOUNT_SWITCHED: 检测到应用内已切换微信账号（当前={obs_wxid}，绑定={exp_wxid}），已阻断发信"
        )
    if obs_wxname and exp_name and obs_wxname != exp_name:
        raise RuntimeError(
            f"IN_APP_ACCOUNT_SWITCHED: 检测到应用内当前登录微信号昵称（{obs_wxname}）与绑定客服（{exp_name}）不符，已阻断发信"
        )


async def open_wechat_and_handle_clone(
    ws_hub,
    dev_id: str,
    clone_slot: str,
    *,
    expected_wechat_id: str = "",
    expected_wechat_account_name: str = "",
    session: Any = None,
    allow_chooser_tap: bool = True,
) -> dict[str, Any]:
    """Opens WeChat on the bound device via `call_rpc`, verifies slot & in-app account isolation, and unwraps `observation`."""
    async def _call_dev_rpc(method: str, params: dict[str, Any]) -> dict[str, Any]:
        if session is not None:
            return await ws_hub.call_rpc(dev_id, method, params, session=session)
        return await ws_hub.call_rpc(dev_id, method, params)

    open_res = await _call_dev_rpc(
        "action.exec",
        {"action": {"type": "open_app", "package": WECHAT_PACKAGE, "clone_slot": clone_slot}, "executor": "auto", "fallback": "esp32", "humanize": "stealth"},
    )
    _assert_action_ok(open_res, "open_app")
    await asyncio.sleep(0.9)
    snap_raw = await _call_dev_rpc(
        "observe.snapshot",
        {"include_tree": True, "include_screenshot": False, "som_overlay": False, "max_nodes": 100},
    )
    obs = unwrap_observation(snap_raw)
    obs_dict = obs if isinstance(obs, dict) else {}
    win_source = str(obs_dict.get("wechat_window_source") or "").strip().lower()
    block_code = str(obs_dict.get("block_error_code") or "").strip()
    chooser_visible = (
        win_source == "dual_app_chooser"
        or block_code in {"DUAL_APP_CHOOSER_ACTIVE", "DUAL_APP_CHOOSER_VISIBLE", "DUAL_WECHAT_CHOOSER_BLOCKED"}
        or is_system_dual_app_chooser(obs_dict, clone_slot=clone_slot)
    )
    if chooser_visible and not allow_chooser_tap:
        raise RuntimeError(
            "DUAL_APP_CHOOSER_VISIBLE: 检测到系统分身选择器，禁止推断或自动点击分身选项，已中止发送"
        )
    dual_tap = find_dual_app_choice(obs_dict, clone_slot=clone_slot) if allow_chooser_tap else None
    if dual_tap is not None:
        tap_res = await _call_dev_rpc(
            "action.exec",
            {"action": {"type": "tap", "x": dual_tap[0], "y": dual_tap[1]}, "executor": "auto", "fallback": "esp32", "humanize": "stealth"},
        )
        _assert_action_ok(tap_res, "select_dual_app")
        await asyncio.sleep(1.0)
        snap_raw = await _call_dev_rpc(
            "observe.snapshot",
            {"include_tree": True, "include_screenshot": False, "som_overlay": False, "max_nodes": 100},
        )
        obs = unwrap_observation(snap_raw)
        obs_dict = obs if isinstance(obs, dict) else {}
    try:
        _assert_obs_matches_bound_wechat(
            obs_dict,
            expected_clone_slot=clone_slot or "primary",
            expected_wechat_id=expected_wechat_id,
            expected_wechat_account_name=expected_wechat_account_name,
        )
    except RuntimeError as exc:
        if ws_hub is not None and (str(exc).startswith("IN_APP_ACCOUNT_SWITCHED:") or str(exc).startswith("CLONE_SLOT_MISMATCH:")):
            ws_hub.clear_wechat_verifications(dev_id)
        raise
    return obs_dict


async def smart_open_customer_chat(
    ws_hub,
    dev_id: str,
    clone_slot: str,
    customer_name: str,
    *,
    expected_wechat_id: str = "",
    expected_wechat_account_name: str = "",
    expected_stable_contact_id: str = "",
    require_verified_stable_contact: bool = False,
) -> tuple[bool, str, str, dict[str, Any]]:
    clean_stable = (expected_stable_contact_id or "").strip()
    if require_verified_stable_contact and not clean_stable:
        return (
            False,
            "STABLE_CONTACT_ID_UNKNOWN",
            f"目标「{customer_name}」缺少已核验微信号，未知状态已阻止打开聊天并发送",
            {},
        )

    probe_params: dict[str, Any] = {
        "include_tree": True,
        "include_screenshot": False,
        "som_overlay": False,
        "max_nodes": 120,
    }
    if require_verified_stable_contact:
        probe_params["purpose"] = "verified_send_chat"
    probe_raw = await ws_hub.call_rpc(dev_id, "observe.snapshot", probe_params)
    probe_unwrapped = unwrap_observation(probe_raw)
    probe_obs = probe_unwrapped if isinstance(probe_unwrapped, dict) else {}
    probe_win_source = str(probe_obs.get("wechat_window_source") or "").strip().lower()
    probe_block_code = str(probe_obs.get("block_error_code") or "").strip()
    if (
        probe_win_source == "dual_app_chooser"
        or probe_block_code in {"DUAL_APP_CHOOSER_ACTIVE", "DUAL_APP_CHOOSER_VISIBLE", "DUAL_WECHAT_CHOOSER_BLOCKED"}
        or is_system_dual_app_chooser(probe_obs, clone_slot=clone_slot)
    ):
        return (
            False,
            "DUAL_APP_CHOOSER_VISIBLE",
            "检测到系统分身应用选择器，禁止推断分身身份，已中止发送",
            probe_obs,
        )

    probe_pkg = str(probe_obs.get("pkg") or probe_obs.get("package") or "").strip()
    home_obs: dict[str, Any] | None = None
    if probe_pkg == WECHAT_PACKAGE:
        try:
            _assert_obs_matches_bound_wechat(
                probe_obs,
                expected_clone_slot=clone_slot or "primary",
                expected_wechat_id=expected_wechat_id,
                expected_wechat_account_name=expected_wechat_account_name,
            )
        except RuntimeError as exc:
            if ws_hub is not None and (
                str(exc).startswith("IN_APP_ACCOUNT_SWITCHED:") or str(exc).startswith("CLONE_SLOT_MISMATCH:")
            ):
                ws_hub.clear_wechat_verifications(dev_id)
            raise
        if probe_obs.get("is_group") is not True:
            probe_in_chat = inspect_chat_input_state(probe_obs)["input_count"] == 1
            title_ok, det_title = verify_chat_title(probe_obs, customer_name, exact_only=True)
            no_group_suffix = not re.search(r"[\(（]\d+[\)）]$", det_title or "")
            if require_verified_stable_contact:
                probe_verified = probe_obs.get("stable_contact_id_verified") is True
                probe_stable_id = str(probe_obs.get("verified_stable_contact_id") or "").strip()
                probe_has_live_session_proof = (
                    bool(str(probe_obs.get("contact_verification_id") or "").strip())
                    or probe_obs.get("wechat_ocr_corroborated") is True
                )
                if (
                    probe_in_chat
                    and probe_verified
                    and probe_stable_id == clean_stable
                    and probe_has_live_session_proof
                    and title_ok
                    and no_group_suffix
                ):
                    return True, "", "", probe_obs
        if is_wechat_home_list(probe_obs):
            home_obs = probe_obs

    if home_obs is None:
        try:
            home_obs = await open_wechat_and_handle_clone(
                ws_hub,
                dev_id,
                clone_slot,
                expected_wechat_id=expected_wechat_id,
                expected_wechat_account_name=expected_wechat_account_name,
                allow_chooser_tap=False,
            )
        except RuntimeError as open_exc:
            open_msg = str(open_exc)
            if open_msg.startswith("DUAL_APP_CHOOSER_VISIBLE:") or open_msg.startswith("DUAL_WECHAT_LAUNCH_BLOCKED:"):
                return (
                    False,
                    "DUAL_APP_CHOOSER_VISIBLE",
                    "检测到系统分身应用选择器或双开启动拦截，禁止推断分身身份，已中止发送",
                    {},
                )
            raise
    if require_verified_stable_contact:
        home_pkg = str(home_obs.get("pkg") or home_obs.get("package") or "").strip()
        home_verified = home_obs.get("stable_contact_id_verified") is True
        home_stable_id = str(home_obs.get("verified_stable_contact_id") or "").strip()
        title_ok, _ = verify_chat_title(home_obs, customer_name, exact_only=True)
        if home_pkg == WECHAT_PACKAGE and home_verified and home_stable_id == clean_stable and title_ok:
            return True, "", "", home_obs

    sx, sy = find_search_button(home_obs)
    tap_search = await ws_hub.call_rpc(
        dev_id,
        "action.exec",
        {"action": {"type": "tap", "x": sx, "y": sy}, "executor": "auto", "fallback": "esp32", "humanize": "stealth"},
    )
    _assert_action_ok(tap_search, "tap_search")
    await asyncio.sleep(0.6)

    search_raw = await ws_hub.call_rpc(
        dev_id,
        "observe.snapshot",
        {"include_tree": True, "include_screenshot": False, "som_overlay": False, "max_nodes": 80},
    )
    search_obs = unwrap_observation(search_raw)
    ix, iy = find_search_input(search_obs if isinstance(search_obs, dict) else {})
    search_query = clean_stable if require_verified_stable_contact else customer_name
    set_res = await ws_hub.call_rpc(
        dev_id,
        "action.exec",
        {
            "action": {"type": "set_text", "x": ix, "y": iy, "text": search_query, "clear_first": True, "submit": False},
            "executor": "auto",
            "fallback": "esp32",
            "humanize": "stealth",
        },
    )
    _assert_action_ok(set_res, "search_set_text")
    await asyncio.sleep(0.8)

    res_raw = await ws_hub.call_rpc(
        dev_id,
        "observe.snapshot",
        {"include_tree": True, "include_screenshot": False, "som_overlay": False, "max_nodes": 120},
    )
    res_obs = unwrap_observation(res_raw)
    res_obs_dict = res_obs if isinstance(res_obs, dict) else {}
    if require_verified_stable_contact:
        match_info = find_search_result_by_wechat_id(res_obs_dict, clean_stable, customer_name)
        if match_info.get("ambiguous"):
            return (
                False,
                "AMBIGUOUS_CUSTOMER",
                f"按微信号 {clean_stable} 搜索存在多条候选结果，已阻断发送",
                res_obs_dict,
            )
        if match_info.get("title_mismatch"):
            return (
                False,
                "TITLE_MISMATCH",
                f"微信号 {clean_stable} 对应联系人标题为「{match_info['title_mismatch']}」，与目标「{customer_name}」不符",
                res_obs_dict,
            )
        row = match_info.get("match")
        if row is None:
            return (
                False,
                "STABLE_CONTACT_SEARCH_UNVERIFIED",
                f"按微信号 {clean_stable} 未匹配到唯一联系人且当前未停留在已核验私聊，严禁仅按昵称搜索发出",
                res_obs_dict,
            )
    else:
        match_info = find_search_result_matches(res_obs_dict, customer_name)
        if match_info["ambiguous"]:
            cands = "、".join(match_info["candidates"][:4])
            return (
                False,
                "AMBIGUOUS_CUSTOMER",
                f"搜索客户「{customer_name}」存在重名/多候选结果（{cands}），已暂停并转人工核实以防误发",
                res_obs_dict,
            )
        row = match_info["match"]
        if row is None:
            return (
                False,
                "CUSTOMER_NOT_FOUND",
                f"搜索结果中未精准匹配到客户「{customer_name}」，已中止并暂停以防误发",
                res_obs_dict,
            )

    tap_action: dict[str, Any] = {"type": "tap", "x": row[0], "y": row[1]}
    if clean_stable:
        tap_action["expected_stable_contact_id"] = clean_stable
    if require_verified_stable_contact:
        tap_action["require_verified_stable_contact"] = True
    tap_row = await ws_hub.call_rpc(
        dev_id,
        "action.exec",
        {"action": tap_action, "executor": "auto", "fallback": "esp32", "humanize": "stealth"},
    )
    _assert_action_ok(tap_row, "tap_search_result")
    await asyncio.sleep(0.8)

    chat_raw = await ws_hub.call_rpc(
        dev_id,
        "observe.snapshot",
        {"include_tree": True, "include_screenshot": False, "som_overlay": False, "max_nodes": 120},
    )
    chat_obs = unwrap_observation(chat_raw)
    chat_obs_dict = chat_obs if isinstance(chat_obs, dict) else {}
    chat_pkg = str(chat_obs_dict.get("pkg") or chat_obs_dict.get("package") or "").strip()
    if chat_pkg != WECHAT_PACKAGE:
        return (
            False,
            "PRE_SEND_TARGET_MISMATCH",
            "打开聊天后未能确认当前前台应用为微信，已中止防误发",
            chat_obs_dict,
        )
    verified, detected_title = verify_chat_title(chat_obs_dict, customer_name, exact_only=require_verified_stable_contact)
    if not verified:
        if not detected_title:
            return (
                False,
                "TITLE_MISSING",
                f"打开聊天窗口后未读取到顶部标题，无法确认是否为「{customer_name}」，已暂停转人工以防误发",
                chat_obs_dict,
            )
        return (
            False,
            "TITLE_MISMATCH",
            f"打开的聊天窗口标题为「{detected_title}」，与目标客户「{customer_name}」不符，已中止防误发",
            chat_obs_dict,
        )
    if require_verified_stable_contact:
        obs_verified = chat_obs_dict.get("stable_contact_id_verified") is True
        obs_stable = str(chat_obs_dict.get("verified_stable_contact_id") or "").strip()
        if not obs_verified or not obs_stable:
            return (
                False,
                "STABLE_CONTACT_UNVERIFIED",
                f"打开「{customer_name}」私聊后未取得设备侧已核验微信号凭证，未知状态阻止发出",
                chat_obs_dict,
            )
        if obs_stable != clean_stable:
            return (
                False,
                "STABLE_CONTACT_MISMATCH",
                f"当前聊天窗口核验微信号({obs_stable})与目标({clean_stable})不一致，已阻断发送",
                chat_obs_dict,
            )
    return True, "", "", chat_obs_dict


async def _escalate_safety_pause(
    db,
    *,
    sub_id: str,
    customer_name: str,
    customer_id: str = "",
    incoming_text: str,
    error_code: str,
    reason: str,
    actor: str,
    webhooks=None,
) -> None:
    async with db.session_factory() as session:
        sub = await session.get(ServiceSubscription, sub_id)
        if sub is None:
            return
        try:
            cust = await get_or_create_customer(
                session,
                sub=sub,
                customer_name=customer_name,
                customer_id=customer_id,
                allow_create=not bool(customer_id),
            )
        except (AmbiguousCustomerError, CustomerIdentityConflictError, LookupError):
            cust = None
        if cust is not None:
            set_customer_takeover(cust, enabled=True, reason=reason, owner="human:safety_pause")
        await dispatch_escalation_notifications(
            sub=sub,
            customer_name=customer_name,
            incoming_text=incoming_text,
            reason=reason,
            webhooks=webhooks,
        )
        await append_channel_event(
            session,
            sub=sub,
            event_type="escalation",
            customer_name=cust.customer_name if cust is not None else customer_name,
            customer_id=cust.id if cust is not None else "",
            direction="system",
            content_text=reason,
            meta_json={
                "error_code": error_code,
                "human_takeover": True if cust is not None else False,
                "takeover_version": int(cust.takeover_version or 0) if cust is not None else 0,
            },
        )
        record_audit_log(
            session,
            sub=sub,
            actor=actor,
            customer_name=cust.customer_name if cust is not None else customer_name,
            incoming_text=incoming_text,
            matched_rule_name=error_code,
            action_taken="safety_pause_escalate",
            action_detail=reason,
            status="escalated",
        )
        await session.commit()


async def dispatch_held(session, sub_id, customer_id, *, other_than=None) -> bool:
    """Caller holds the subscription lock. A partial batch still owns its conversation."""
    stmt = select(DispatchReceipt.id).join(
        WeChatCsOutboundMessage, WeChatCsOutboundMessage.id == DispatchReceipt.outbound_id,
    ).where(
        DispatchReceipt.subscription_id == sub_id, WeChatCsOutboundMessage.customer_id == customer_id,
        (WeChatCsOutboundMessage.status == "unknown") | DispatchReceipt.conflict |
        (DispatchReceipt.hold_until > utcnow()),
    )
    if other_than is not None:
        stmt = stmt.where(DispatchReceipt.operation_id != other_than)
    return bool(await session.scalar(stmt.limit(1)))


async def execute_idempotent_outbound_send(
    db,
    ws_hub,
    *,
    sub: ServiceSubscription,
    customer_name: str = "",
    customer_ref: str = "",
    stable_contact_id: str = "",
    customer_id: str = "",
    reply_text: str,
    client_request_id: str,
    incoming_text: str = "",
    matched_rule_name: str = "",
    actor: str = "external_agent",
    expected_binding_version: int | None = None,
    expected_takeover_version: int | None = None,
    expected_last_inbound_seq: int | None = None,
    verify_ui: bool = True,
    relay_authorization: dict[str, Any] | None = None,
    attachment=None,
    dispatcher=None,
    webhooks=None,
) -> dict[str, Any]:
    """
    Executes an idempotent outbound WeChat CS reply with strict pre-send checks,
    serialized device locking, and post-send UI verification.
    Never treats HTTP acceptance or a tap click as confirmed delivery, and never
    blindly retries when status is `unknown`.
    """
    cname = (customer_name or "").strip()
    clean_ref = (customer_ref or "").strip()
    clean_stable_arg = (stable_contact_id or "").strip()
    clean_cid_arg = (customer_id or "").strip()
    reply = (reply_text or "").strip()
    req_id = (client_request_id or "").strip()
    if (not cname and not clean_ref and not clean_stable_arg and not clean_cid_arg) or not reply or not req_id:
        return {
            "ok": False,
            "idempotent_replay": False,
            "error_code": "INVALID_PARAMS",
            "error_detail": "customer_name or customer_ref, reply_text and client_request_id are required",
            "outbound": None,
        }

    media_proof = {"attachment": attachment.evidence(clean_ref), "send_driver": "wechat_attachment"} if attachment else {}
    # 1. Idempotency check + pre-send DB validation
    sub_id = sub.id
    async with db.session_factory() as session:
        async def _existing_reply() -> dict[str, Any] | None:
            existing = await session.scalar(
                select(WeChatCsOutboundMessage).where(
                    WeChatCsOutboundMessage.subscription_id == sub_id,
                    WeChatCsOutboundMessage.client_request_id == req_id,
                )
            )
            if existing is None:
                return None
            if (existing.verification_json or {}).get("dispatch"):
                return {"ok": False, "error_code": "DISPATCH_LOOKUP_ONLY", "outbound": None,
                        "idempotent_replay": True, "error_detail": "已由工作台提交，请查询原单"}
            if (existing.verification_json or {}).get("attachment") != media_proof.get("attachment"):
                return {"ok": False, "error_code": "IDEMPOTENCY_CONFLICT", "outbound": None,
                        "idempotent_replay": False, "error_detail": "发送编号对应的客户或附件已变化"}
            return {
                "ok": existing.status in ("accepted", "ui_displayed"),
                "idempotent_replay": True,
                "error_code": existing.error_code or "",
                "error_detail": existing.error_detail or "",
                "outbound": serialize_outbound_message(existing),
            }

        async def _commit_or_replay() -> dict[str, Any] | None:
            try:
                await session.commit()
            except IntegrityError:
                # Rollback expires ORM state. Only replay a persisted winner for this exact key.
                await session.rollback()
                winner = await _existing_reply()
                if winner is None:
                    raise
                return winner
            return None

        from app.services.cutover import legacy_blocked
        # Both v14 and signed deliveries reserve under this same cross-process lock.
        from app.config import settings
        if settings.superbots_dispatch_enabled and session.get_bind().dialect.name == "sqlite":
            await session.execute(text("BEGIN IMMEDIATE"))
        db_sub = await session.get(ServiceSubscription, sub_id, with_for_update=True)
        replay = await _existing_reply()
        if replay is not None:
            return replay

        if await legacy_blocked(session, sub_id):
            return {"ok": False, "idempotent_replay": False, "error_code": "CUTOVER_BLOCKED",
                    "outbound": None, "error_detail": "账号已切换或排空，旧端仅可查单"}
        if db_sub is None:
            return {
                "ok": False,
                "idempotent_replay": False,
                "error_code": "SUBSCRIPTION_NOT_FOUND",
                "error_detail": "客服订阅不存在",
                "outbound": None,
            }

        from app.services.wechat_cs_superbots import has_active_superbots_grant, has_pending_superbots_approval
        from app.services.wechat_operator_relay import get_operator_relay_config

        dev_id_str = (db_sub.bound_device_id or "").strip()
        dev_row = await session.get(Device, dev_id_str) if dev_id_str else None
        cfg_strict = bool((db_sub.channel_config_json or {}).get("strict_stable_contact_outbound"))
        relay_cfg = get_operator_relay_config(db_sub)
        relay_verified = bool(
            relay_authorization is not None and str(relay_authorization.get("identity_confidence") or "") == "verified_device"
        )
        dev_contact_cap = device_has_contact_profile_capability(dev_row, ws_hub, dev_id_str)
        dev_cap_eval = evaluate_device_verification_capability(dev_row, ws_hub, db_sub)
        dev_any_verify_cap = bool(
            dev_contact_cap
            or dev_cap_eval.get("supports_stable_contact_id")
            or dev_cap_eval.get("supports_contact_profile_verify")
        )
        relay_involved = bool(
            relay_authorization is not None
            or actor == "human_operator_relay"
            or relay_cfg["enabled"]
            or relay_cfg["binding_state"] == "bound"
        )
        has_superbots = bool(
            await has_active_superbots_grant(session, db_sub.id)
            or await has_pending_superbots_approval(session, db_sub.id)
        )
        strict_in_prod = settings.is_prod and (dev_any_verify_cap or relay_involved or has_superbots)
        strict_without_cust = cfg_strict or relay_verified or dev_contact_cap or strict_in_prod

        cur_binding_ver = int(db_sub.binding_version or 1)
        cust: WeChatCsCustomer | None = None
        resolve_err_code = ""
        resolve_err_detail = ""
        eff_target_stable = ""
        try:
            ref_stable = parse_customer_ref(clean_ref)
            if ref_stable and clean_stable_arg and ref_stable != clean_stable_arg:
                raise CustomerIdentityConflictError("CUSTOMER_REF_MISMATCH: customer_ref 与 stable_contact_id 不一致")
            eff_target_stable = ref_stable or clean_stable_arg
            allow_unverified_create = not (eff_target_stable or clean_cid_arg or strict_without_cust)
            cust = await get_or_create_customer(
                session,
                sub=db_sub,
                customer_name=cname,
                customer_id=clean_cid_arg,
                stable_contact_id=eff_target_stable,
                customer_ref=clean_ref,
                allow_create=allow_unverified_create,
            )
        except AmbiguousCustomerError as exc:
            resolve_err_code = "AMBIGUOUS_CUSTOMER"
            resolve_err_detail = str(exc)
        except CustomerIdentityConflictError as exc:
            raw_msg = str(exc)
            if ":" in raw_msg:
                resolve_err_code, resolve_err_detail = raw_msg.split(":", 1)
                resolve_err_detail = resolve_err_detail.strip()
            else:
                resolve_err_code = "CUSTOMER_TARGET_MISMATCH"
                resolve_err_detail = raw_msg
        except LookupError:
            resolve_err_code = "STABLE_CONTACT_UNVERIFIED"
            resolve_err_detail = f"目标客户「{cname or clean_ref or clean_stable_arg}」尚未完成当前绑定的主微信联系人微信号核验，未知状态阻止发出"
        except ValueError as exc:
            resolve_err_code = "INVALID_PARAMS"
            resolve_err_detail = str(exc)

        if cust is not None:
            cname = cust.customer_name
        cur_takeover_ver = int(cust.takeover_version or 0) if cust is not None else 0
        cur_inbound_seq = int(cust.last_inbound_seq or 0) if cust is not None else 0

        async def _reject(status: str, err_code: str, err_detail: str) -> dict[str, Any]:
            now = utcnow()
            disp_name = cname or clean_ref or clean_stable_arg or clean_cid_arg
            row = WeChatCsOutboundMessage(
                subscription_id=db_sub.id,
                user_id=db_sub.user_id,
                client_request_id=req_id,
                customer_id=cust.id if cust is not None else "",
                customer_name=disp_name,
                channel_type=db_sub.channel_type or "device_wechat",
                device_id=db_sub.bound_device_id or "",
                wechat_clone_slot=db_sub.wechat_clone_slot or "primary",
                expected_binding_version=expected_binding_version if expected_binding_version is not None else cur_binding_ver,
                expected_takeover_version=expected_takeover_version if expected_takeover_version is not None else cur_takeover_ver,
                expected_last_inbound_seq=expected_last_inbound_seq,
                reply_text=reply,
                matched_rule_name=matched_rule_name,
                actor=actor,
                status=status,
                delivery_confidence="failed",
                error_code=err_code,
                error_detail=err_detail,
                verification_json={
                    **media_proof,
                    "pre_send_ok": False,
                    "reason": err_code,
                    **({"customer_ref": clean_ref} if clean_ref else {}),
                },
                completed_at=now,
            )
            session.add(row)
            record_audit_log(
                session,
                sub=db_sub,
                actor=actor,
                customer_name=disp_name,
                incoming_text=incoming_text,
                reply_text=reply,
                matched_rule_name=matched_rule_name,
                action_taken="send_rejected",
                action_detail=err_detail,
                status="skipped_takeover" if status == "cancelled_takeover" else ("cancelled_stale" if status == "cancelled_stale" else "failed"),
                client_request_id=req_id,
            )
            replay = await _commit_or_replay()
            if replay is not None:
                return replay
            return {
                "ok": False,
                "idempotent_replay": False,
                "error_code": err_code,
                "error_detail": err_detail,
                "outbound": serialize_outbound_message(row),
            }

        # Pre-send Guard 1: Account & Device validation
        valid_dev, dev_err_code, dev_err_msg = await validate_bound_device_for_sub(
            session, ws_hub, db_sub, require_identity=True
        )
        if not valid_dev:
            return await _reject("failed", dev_err_code, dev_err_msg)

        if settings.is_prod and (
            is_simulated_device(dev_row, ws_hub, dev_id_str)
            or (
                relay_authorization is not None
                and str(relay_authorization.get("identity_confidence") or "").strip() == "simulated"
            )
        ):
            msg = "生产环境严禁使用模拟设备或模拟身份发送消息"
            return await _reject("failed", "SIMULATED_IDENTITY_FORBIDDEN", msg)

        if cust is None or resolve_err_code:
            return await _reject("failed", resolve_err_code or "STABLE_CONTACT_UNVERIFIED", resolve_err_detail or "目标客户未核实")

        if await dispatch_held(session, sub_id, cust.id):
            return {"ok": False, "error_code": "UNVERIFIED_SEND_PENDING", "outbound": None,
                    "idempotent_replay": False, "error_detail": "工作台发送结果待核对，请查询原单"}

        # Pre-send Guard 2: Binding version check
        if expected_binding_version is not None and int(expected_binding_version) != cur_binding_ver:
            msg = f"绑定版本已变化（请求 v{expected_binding_version} != 当前 v{cur_binding_ver}），发送任务已失效"
            return await _reject("cancelled_stale", "BINDING_VERSION_MISMATCH", msg)

        # Pre-send Guard 3: Human takeover & version check
        # Ordinary AI / external agents are ALWAYS blocked during human takeover!
        # Only explicit, verified `human_operator_relay` calls may send body-only replies
        # without ever temporarily releasing `cust.human_takeover`.
        if relay_authorization is not None:
            if actor != "human_operator_relay":
                msg = "仅受授权的人工微信中继路径可携带接管中继凭据发送"
                return await _reject("cancelled_takeover", "RELAY_ACTOR_FORBIDDEN", msg)
            from app.services.wechat_operator_relay import verify_operator_relay_send_guard

            r_ok, r_code, r_msg, _ = await verify_operator_relay_send_guard(
                session, sub=db_sub, cust=cust, relay_auth=relay_authorization
            )
            if not r_ok:
                rej_status = "cancelled_stale" if r_code in ("STALE_HANDLE", "BINDING_VERSION_MISMATCH", "RELAY_BINDING_MISMATCH", "TAKEOVER_VERSION_MISMATCH", "NOT_IN_TAKEOVER") else "cancelled_takeover"
                return await _reject(rej_status, r_code, r_msg)
        elif cust.human_takeover:
            msg = f"客户「{cname}」处于人工接管静默期（{cust.takeover_reason or '人工跟进中'}），已取消发送"
            return await _reject("cancelled_takeover", "HUMAN_TAKEOVER", msg)
        if expected_takeover_version is not None and int(expected_takeover_version) != cur_takeover_ver:
            msg = f"会话接管版本已变更（请求 v{expected_takeover_version} != 当前 v{cur_takeover_ver}），请刷新后重试"
            return await _reject("cancelled_takeover", "TAKEOVER_VERSION_MISMATCH", msg)

        # Pre-send Guard 4: Stale draft check against newer inbound message
        if expected_last_inbound_seq is not None and cur_inbound_seq > int(expected_last_inbound_seq):
            msg = f"客户发来了更新的消息（最新 seq={cur_inbound_seq} > 预期 {expected_last_inbound_seq}），原回复草稿已失效"
            return await _reject("cancelled_stale", "STALE_DRAFT_NEW_INBOUND", msg)

        cust_has_verified = bool(cust.stable_contact_verified and (cust.stable_contact_id or "").strip())
        user_requested_stable = bool(eff_target_stable or clean_ref)
        require_verified_contact = strict_without_cust or cust_has_verified or user_requested_stable
        expected_cust_stable_id = (cust.stable_contact_id or "").strip()
        if require_verified_contact:
            if (
                not cust.stable_contact_verified
                or not expected_cust_stable_id
                or int(cust.stable_contact_binding_version or 0) != cur_binding_ver
            ):
                msg = f"客户「{cname}」尚未完成当前绑定的主微信联系人微信号核验，未知状态阻止发出"
                return await _reject("failed", "STABLE_CONTACT_UNVERIFIED", msg)

        if attachment and (not eff_target_stable or eff_target_stable != expected_cust_stable_id or cust.is_group
                           or (db_sub.wechat_clone_slot or "primary") != "primary" or not require_verified_contact):
            return await _reject("failed", "ATTACHMENT_TARGET_UNVERIFIED", "仅允许主微信已核验单聊发送附件")
        if attachment:
            if expected_last_inbound_seq != cur_inbound_seq:
                return await _reject("cancelled_stale", "ATTACHMENT_ROUND_MISMATCH", "客户来信轮次已变化，附件未发出")
            linked = ws_hub.get_session((db_sub.bound_device_id or '').strip())
            if linked is None or "wechat.attachment" not in (linked.supported_methods or ()):
                return await _reject("failed", "ATTACHMENT_UNSUPPORTED", "接待手机未启用附件发送")
        reply_utf16_len = _utf16_unit_len(reply)
        if reply_utf16_len >= _UI_TREE_MAX_UTF16_UNITS:
            msg = "回复过长，手机无法核对全文。请缩短到 239 个汉字以内，部分表情占两个字。未输入或发送。"
            return await _reject("failed", "REPLY_TOO_LONG_UNVERIFIABLE", msg)

        cust_id = cust.id
        dev_id = db_sub.bound_device_id
        clone_slot = db_sub.wechat_clone_slot or "primary"
        eff_customer_ref = f"stable:{expected_cust_stable_id}" if (require_verified_contact and expected_cust_stable_id) else ""
        eff_expected_inbound_seq = (
            expected_last_inbound_seq
            if expected_last_inbound_seq is not None
            else cur_inbound_seq
        )
        outbound = WeChatCsOutboundMessage(
            subscription_id=db_sub.id,
            user_id=db_sub.user_id,
            client_request_id=req_id,
            customer_id=cust.id,
            customer_name=cname,
            channel_type=db_sub.channel_type or "device_wechat",
            device_id=dev_id,
            wechat_clone_slot=clone_slot,
            expected_binding_version=cur_binding_ver,
            expected_takeover_version=cur_takeover_ver,
            expected_last_inbound_seq=eff_expected_inbound_seq,
            reply_text=reply,
            matched_rule_name=matched_rule_name,
            actor=actor,
            status="accepted",
            delivery_confidence="accepted_only",
            verification_json={
                **media_proof,
                "pre_send_checks": {
                    "binding_version": cur_binding_ver,
                    "takeover_version": cur_takeover_ver,
                    "device_id": dev_id,
                    "clone_slot": clone_slot,
                    "require_verified_stable_contact": require_verified_contact,
                    "expected_stable_contact_id": expected_cust_stable_id if require_verified_contact else "",
                    "customer_ref": eff_customer_ref,
                }
            },
        )
        session.add(outbound)
        replay = await _commit_or_replay()
        if replay is not None:
            return replay
        outbound_id = outbound.id

    # 2. Prevent colliding with an active official patrol task on the same physical phone
    if dispatcher is not None and dev_id in getattr(dispatcher, "_device_to_task", {}):
        async with db.session_factory() as session:
            row = await session.get(WeChatCsOutboundMessage, outbound_id)
            if row:
                row.status = "failed"
                row.delivery_confidence = "failed"
                row.error_code = "DEVICE_BUSY"
                row.error_detail = f"设备 {dev_id} 当前正在执行托管巡检任务，请稍后使用新请求重试"
                row.updated_at = utcnow()
                row.completed_at = utcnow()
                await session.commit()
                return {
                    "ok": False,
                    "idempotent_replay": False,
                    "error_code": "DEVICE_BUSY",
                    "error_detail": row.error_detail,
                    "outbound": serialize_outbound_message(row),
                }

    # 3. Serialized full device sequence
    tap_sent = False
    outcome_verified = False
    final_status = "failed"
    final_conf = "failed"
    err_code = ""
    err_detail = ""
    verification: dict[str, Any] = {
        **media_proof,
        "pre_send_checks": {
            "binding_version": cur_binding_ver,
            "takeover_version": cur_takeover_ver,
        }
    }
    if relay_authorization is not None:
        eff_conf = str(relay_authorization.get("identity_confidence") or "unverified")
        verification["operator_relay"] = {
            "operator_id": str(relay_authorization.get("operator_id") or ""),
            "handle_code": str(relay_authorization.get("handle_code") or ""),
            "identity_confidence": eff_conf,
            "real_device_verified": eff_conf == "verified_device",
            "kept_human_takeover_active": True,
        }
    safety_pause_needed = False

    async def _persist_final_outbound() -> dict[str, Any] | None:
        nonlocal final_status, final_conf, err_code, err_detail
        if safety_pause_needed:
            await _escalate_safety_pause(
                db,
                sub_id=sub.id,
                customer_name=cname,
                customer_id=cust_id,
                incoming_text=incoming_text,
                error_code=err_code,
                reason=err_detail,
                actor=actor,
                webhooks=webhooks,
            )

        async with db.session_factory() as session:
            row = await session.get(WeChatCsOutboundMessage, outbound_id)
            # Lock in the same order as relay takeover/release, before changing ownership-sensitive state.
            db_sub = await session.get(ServiceSubscription, sub.id, with_for_update=True)
            if final_status == "ui_displayed":
                # Close the gap between RPC validation and committing its outcome.
                owner = await session.get(WeChatCsCustomer, cust_id, with_for_update=True)
                if (db_sub is None or int(db_sub.binding_version or 1) != cur_binding_ver
                        or db_sub.bound_device_id != dev_id or owner is None or owner.subscription_id != sub.id
                        or int(owner.takeover_version or 0) != cur_takeover_ver
                        or bool(owner.human_takeover) != (relay_authorization is not None)
                        or (relay_authorization is not None and owner.assigned_owner != f"human:{relay_authorization['operator_id']}")
                        or (require_verified_contact and (
                            not owner.stable_contact_verified or owner.stable_contact_id != expected_cust_stable_id
                            or int(owner.stable_contact_binding_version or 0) != cur_binding_ver
                        ))):
                    final_status = final_conf = "unknown"
                    err_code = "SEND_RESULT_UNKNOWN"
                    err_detail = "写入发送结果时账号或接管状态已变化，禁止自动重发"
                    verification.update(post_send_ui_verdict="unknown", post_send_ui_visible=None)
            now = utcnow()
            if row is not None:
                row.status = final_status
                row.delivery_confidence = final_conf
                row.error_code = err_code
                row.error_detail = err_detail
                row.verification_json = verification
                row.updated_at = now
                row.completed_at = now

            if db_sub is not None:
                cust = await session.get(WeChatCsCustomer, cust_id)
                if final_status == "ui_displayed" and cust is not None:
                    if incoming_text:
                        cust.last_incoming_hash = compute_message_hash(cname, incoming_text)
                        cust.last_incoming_text = incoming_text
                    cust.last_reply_text = reply
                    cust.last_message_at = now
                    cust.message_count = int(cust.message_count or 0) + 1
                    st = dict(db_sub.stats_json or {})
                    st["replies_sent"] = int(st.get("replies_sent", 0)) + 1
                    db_sub.stats_json = st

                audit_status = (
                    "ui_displayed"
                    if final_status == "ui_displayed"
                    else ("send_unknown" if final_status == "unknown" else ("cancelled_stale" if final_status == "cancelled_stale" else ("skipped_takeover" if final_status == "cancelled_takeover" else "failed")))
                )
                record_audit_log(
                    session,
                    sub=db_sub,
                    actor=actor,
                    device_id=dev_id,
                    customer_name=cname,
                    incoming_text=incoming_text,
                    reply_text=reply,
                    matched_rule_name=matched_rule_name,
                    action_taken="reply_attachment" if attachment else "reply_text",
                    action_detail=err_detail or verification.get("post_send_ui_detail", ""),
                    status=audit_status,
                    client_request_id=req_id,
                    outbound_id=outbound_id,
                )
                await append_channel_event(
                    session,
                    sub=db_sub,
                    event_type="outbound_status",
                    customer_name=cname,
                    customer_id=cust.id if cust is not None else cust_id,
                    direction="outbound",
                    msg_type=attachment.kind if attachment else "text",
                    content_text=reply if final_status == "ui_displayed" else "",
                    meta_json={
                        **media_proof,
                        "outbound_id": outbound_id,
                        "client_request_id": req_id,
                        "actor": actor,
                        "status": final_status,
                        "delivery_confidence": final_conf,
                        "receipt_scope": "sender_ui_only",
                        "recipient_delivery_status": "unknown",
                        "error_code": err_code,
                        "wechat_clone_slot": db_sub.wechat_clone_slot or "primary",
                        "binding_version": int(db_sub.binding_version or 1),
                        "stable_contact_id": expected_cust_stable_id if require_verified_contact else "",
                        "customer_ref": f"stable:{expected_cust_stable_id}" if (require_verified_contact and expected_cust_stable_id) else "",
                        "stable_contact_id_verified": bool(require_verified_contact and verification.get("stable_contact_verified")),
                        "identity_confidence": "verified_device" if (require_verified_contact and verification.get("stable_contact_verified")) else "unverified",
                        **(
                            {
                                "handle_code": str(relay_authorization.get("handle_code") or ""),
                                "operator_id": str(relay_authorization.get("operator_id") or ""),
                                "binding_version": int(relay_authorization.get("binding_version") or cur_binding_ver),
                                "relay_binding_version": int(relay_authorization.get("relay_binding_version") or 1),
                                "takeover_version": int(relay_authorization.get("takeover_version") or cur_takeover_ver),
                                "identity_confidence": str(relay_authorization.get("identity_confidence") or "unverified"),
                            }
                            if relay_authorization is not None
                            else {}
                        ),
                    },
                )
            await session.commit()
            return serialize_outbound_message(row) if row is not None else None

    async def _check_in_lock_guards() -> tuple[bool, str, str, str]:
        async with db.session_factory() as session:
            if await legacy_blocked(session, sub_id):
                return False, "cancelled_stale", "CUTOVER_BLOCKED", "账号已切换或排空"
            fresh_sub = await session.get(ServiceSubscription, sub.id)
            fresh_cust = await session.get(WeChatCsCustomer, cust_id)
            if fresh_sub is None or fresh_sub.status != "active":
                return False, "cancelled_stale", "SUBSCRIPTION_INACTIVE", "执行发送前检测到客服订阅已暂停或不存在，已中止发送"
            fresh_exp = _as_utc(fresh_sub.expires_at)
            if fresh_exp is not None and fresh_exp < utcnow():
                return False, "cancelled_stale", "SUBSCRIPTION_INACTIVE", "执行发送前检测到客服订阅已过期，已中止发送"
            if (fresh_sub.channel_type or "device_wechat") != "device_wechat":
                return False, "cancelled_stale", "CHANNEL_NOT_ENABLED", "执行发送前检测到通道已关闭，已中止发送"
            if (
                fresh_cust is None
                or (fresh_sub.bound_device_id or "").strip() != dev_id
                or (fresh_sub.wechat_clone_slot or "primary") != clone_slot
                or int(fresh_sub.binding_version or 1) != cur_binding_ver
            ):
                return False, "cancelled_stale", "BINDING_VERSION_MISMATCH", "执行发送前检测到账号绑定版本已变更，已中止发送"
            if require_verified_contact and (
                not fresh_cust.stable_contact_verified
                or (fresh_cust.stable_contact_id or "").strip() != expected_cust_stable_id
                or int(fresh_cust.stable_contact_binding_version or 0) != cur_binding_ver
            ):
                return False, "cancelled_stale", "STABLE_CONTACT_UNVERIFIED", "执行发送前检测到联系人稳定微信号未核验或已变更，已中止发送"
            if relay_authorization is not None:
                from app.services.wechat_operator_relay import verify_operator_relay_send_guard

                r_ok, r_code, r_msg, _ = await verify_operator_relay_send_guard(
                    session, sub=fresh_sub, cust=fresh_cust, relay_auth=relay_authorization
                )
                if not r_ok:
                    if session.dirty:
                        await session.commit()
                    st = (
                        "cancelled_stale"
                        if r_code
                        in (
                            "STALE_HANDLE",
                            "BINDING_VERSION_MISMATCH",
                            "RELAY_BINDING_MISMATCH",
                            "TAKEOVER_VERSION_MISMATCH",
                            "NOT_IN_TAKEOVER",
                            "SUBSCRIPTION_INACTIVE",
                            "CHANNEL_NOT_ENABLED",
                        )
                        else "cancelled_takeover"
                    )
                    return False, st, r_code, r_msg
            elif fresh_cust.human_takeover or int(fresh_cust.takeover_version or 0) != cur_takeover_ver:
                return False, "cancelled_takeover", "HUMAN_TAKEOVER", "执行发送前检测到人工已接管，已中止发送"
            if int(fresh_cust.last_inbound_seq or 0) > int(eff_expected_inbound_seq):
                return False, "cancelled_stale", "STALE_DRAFT_NEW_INBOUND", "执行发送前检测到客户发来新消息，已中止发送"
            return True, "", "", ""

    try:
        async with device_exec_lock.serial_hold(dev_id, f"send:{sub.id}:{req_id}"):
            guard_ok, g_status, g_code, g_detail = await _check_in_lock_guards()
            if not guard_ok:
                final_status = g_status
                err_code = g_code
                err_detail = g_detail
                outcome_verified = True
            else:
                use_prepare, prep_params = await resolve_customer_prepare_plan(
                    db,
                    ws_hub,
                    sub_id=sub.id,
                    cust_id=cust_id,
                    device_id=dev_id,
                    expected_binding_version=cur_binding_ver,
                    require_verified_contact=require_verified_contact,
                )
                if use_prepare:
                    prep_meta: dict[str, Any] = {}
                    ok_open, open_code, open_reason, chat_obs = await prepare_verified_private_chat(
                        ws_hub,
                        **prep_params,
                        meta_out=prep_meta,
                    )
                    verification["prepare_private_chat"] = True
                    if prep_meta.get("contact_verification_id"):
                        verification["contact_verification_id"] = prep_meta["contact_verification_id"]
                else:
                    ok_open, open_code, open_reason, chat_obs = await smart_open_customer_chat(
                        ws_hub,
                        dev_id,
                        clone_slot,
                        cname,
                        expected_wechat_id=db_sub.wechat_id or "",
                        expected_wechat_account_name=db_sub.wechat_account_name or "",
                        expected_stable_contact_id=expected_cust_stable_id,
                        require_verified_stable_contact=require_verified_contact,
                    )
                if not ok_open:
                    err_code = open_code
                    err_detail = open_reason
                    outcome_verified = True
                    verification["chat_title_verified"] = False
                    if (
                        not use_prepare
                        and not require_verified_contact
                        and open_code in ("AMBIGUOUS_CUSTOMER", "TITLE_MISSING", "TITLE_MISMATCH")
                    ):
                        safety_pause_needed = True
                else:
                    verification["chat_title_verified"] = True
                    if require_verified_contact:
                        verification["stable_contact_verified"] = True
                        verification["stable_contact_id"] = expected_cust_stable_id
                    pre_tap_ok, g_status, g_code, g_detail = await _check_in_lock_guards()
                    if not pre_tap_ok:
                        final_status = g_status
                        err_code = g_code
                        err_detail = g_detail
                        outcome_verified = True
                    else:
                        pre_input_state = inspect_chat_input_state(chat_obs)
                        if pre_input_state["has_draft"]:
                            final_status = "failed"
                            final_conf = "failed"
                            err_code = "CUSTOMER_INPUT_DRAFT_PRESENT"
                            err_detail = "当前聊天输入框已有未发送草稿，已中止发送以避免覆盖或误发原草稿"
                            verification["draft_detected"] = True
                            outcome_verified = True
                        elif pre_input_state["input_count"] != 1 or pre_input_state["input_pos"] is None:
                            final_status = "failed"
                            final_conf = "failed"
                            err_code = "CHAT_INPUT_TARGET_UNCONFIRMED"
                            err_detail = "未安全确认唯一聊天输入框目标，已中止输入和发送"
                            verification["input_target_verified"] = False
                            outcome_verified = True
                        elif attachment is not None:
                            from app.services.wechat_attachments import transfer

                            def mark_commit():
                                nonlocal tap_sent
                                tap_sent = True

                            final_status, err_code, err_detail = await transfer(
                                ws_hub, dev_id, attachment, expected_cust_stable_id, sub_id,
                                cur_binding_ver, _check_in_lock_guards, mark_commit, verification,
                            )
                            final_conf = {"ui_displayed": "ui_verified", "unknown": "unknown"}.get(final_status, "failed")
                            outcome_verified = True
                        else:
                            input_pos = pre_input_state["input_pos"]
                            verification["input_target_verified"] = True

                            async def _call_esp32_rpc_with_busy_retry(
                                method_name: str,
                                rpc_params: dict[str, Any],
                                *,
                                timeout: float,
                            ) -> dict[str, Any]:
                                res_obj = await ws_hub.call_rpc(dev_id, method_name, rpc_params, timeout=timeout)
                                if (
                                    isinstance(res_obj, dict)
                                    and res_obj.get("ok") is not True
                                    and str(res_obj.get("error_code") or "") == "BUSY"
                                ):
                                    await asyncio.sleep(0.15)
                                    res_obj = await ws_hub.call_rpc(dev_id, method_name, rpc_params, timeout=timeout)
                                return res_obj if isinstance(res_obj, dict) else {}

                            async def _try_cancel_esp32_draft(cancel_draft_id: str = "") -> bool:
                                await asyncio.sleep(0.08)
                                try:
                                    cancel_res = await _call_esp32_rpc_with_busy_retry(
                                        "wechat.esp32PinyinCancel",
                                        {
                                            "stable_contact_id": expected_cust_stable_id,
                                            "draft_id": cancel_draft_id,
                                            "clear_on_abort": True,
                                        },
                                        timeout=20.0,
                                    )
                                    return bool(cancel_res.get("ok") is True and cancel_res.get("input_cleared") is True)
                                except RpcCallError:
                                    return False

                            sess_now = ws_hub.get_session(dev_id) if ws_hub is not None else None
                            sess_caps = set(getattr(sess_now, "capabilities", None) or [])
                            sess_methods = set(getattr(sess_now, "supported_methods", None) or [])
                            from app.config import settings as _wc_settings

                            esp32_hw_available = (
                                not bool(getattr(_wc_settings, "wechat_cs_disable_esp32_pinyin", False))
                                and sess_now is not None
                                and bool(getattr(sess_now, "registered", False))
                                and clone_slot == "primary"
                                and require_verified_contact
                                and bool(expected_cust_stable_id)
                                and verify_ui
                                and _utf16_unit_len(reply) < _UI_TREE_MAX_UTF16_UNITS
                                and "esp32_hid" in sess_caps
                                and {
                                    "wechat.esp32PinyinDraft",
                                    "wechat.esp32PinyinApproveSend",
                                    "wechat.esp32PinyinCancel",
                                }.issubset(sess_methods)
                            )
                            if bool(getattr(_wc_settings, "wechat_cs_disable_esp32_pinyin", False)):
                                verification["esp32_skipped_reason"] = "DISABLED_BY_CONFIG"
                            planned_esp32_segments: list[dict[str, Any]] | None = None
                            if esp32_hw_available:
                                from app.services.wechat_esp32_pinyin import (
                                    PinyinPlanError,
                                    plan_esp32_pinyin_segments,
                                )

                                try:
                                    planned_esp32_segments = plan_esp32_pinyin_segments(reply)
                                except PinyinPlanError as py_exc:
                                    verification["esp32_skipped_reason"] = py_exc.code
                                    planned_esp32_segments = None

                            run_tier2_ime = planned_esp32_segments is None
                            need_post_tier1_reobserve = False

                            if planned_esp32_segments is not None:
                                try:
                                    draft_res = await _call_esp32_rpc_with_busy_retry(
                                        "wechat.esp32PinyinDraft",
                                        {
                                            "stable_contact_id": expected_cust_stable_id,
                                            "target_text": reply,
                                            "segments": planned_esp32_segments,
                                            "clear_on_abort": True,
                                        },
                                        timeout=75.0,
                                    )
                                except RpcCallError as draft_exc:
                                    if await _try_cancel_esp32_draft():
                                        verification["esp32_fallback_reason"] = "ESP32_DRAFT_RPC_ERROR"
                                        run_tier2_ime = True
                                        need_post_tier1_reobserve = True
                                    else:
                                        final_status = "failed"
                                        final_conf = "failed"
                                        err_code = "ESP32_DRAFT_RESIDUE_UNCLEARED"
                                        err_detail = (
                                            f"硬件拼音填入通信异常({draft_exc})且未能确认输入框已清空，已中止自动回退以避免重复拼接"
                                        )
                                        verification["send_driver"] = "esp32_ble_hid_pinyin"
                                        outcome_verified = True
                                else:
                                    hw_draft_id = str(draft_res.get("draft_id") or "").strip()
                                    if (
                                        draft_res.get("ok") is True
                                        and str(draft_res.get("status") or "") == "ready_for_approval"
                                        and hw_draft_id
                                    ):
                                        verification["esp32_draft_id"] = hw_draft_id
                                        verification["input_ok"] = True
                                        await asyncio.sleep(0.08)
                                        hw_tap_ok, g_status, g_code, g_detail = await _check_in_lock_guards()
                                        if not hw_tap_ok:
                                            await _try_cancel_esp32_draft(hw_draft_id)
                                            final_status = g_status
                                            err_code = g_code
                                            err_detail = g_detail
                                            verification["send_driver"] = "esp32_ble_hid_pinyin"
                                            outcome_verified = True
                                        else:
                                            tap_sent = True
                                            try:
                                                app_res = await _call_esp32_rpc_with_busy_retry(
                                                    "wechat.esp32PinyinApproveSend",
                                                    {
                                                        "draft_id": hw_draft_id,
                                                        "stable_contact_id": expected_cust_stable_id,
                                                        "target_text": reply,
                                                    },
                                                    timeout=45.0,
                                                )
                                            except RpcCallError as app_exc:
                                                final_status = "unknown"
                                                final_conf = "unknown"
                                                err_code = "SEND_RESULT_UNKNOWN"
                                                err_detail = (
                                                    f"硬件拼音点击发送后通信异常({app_exc})，发送结果未知，禁止盲目重发"
                                                )
                                                verification["send_driver"] = "esp32_ble_hid_pinyin"
                                                verification["tap_send_ok"] = None
                                                outcome_verified = True
                                            else:
                                                app_deliv = str(app_res.get("delivery_status") or "").strip()
                                                app_err = str(app_res.get("error_code") or "").strip()
                                                if app_res.get("ok") is True and app_deliv == "ui_displayed":
                                                    final_status = "ui_displayed"
                                                    final_conf = "ui_verified"
                                                    verification["send_driver"] = "esp32_ble_hid_pinyin"
                                                    verification["pre_tap_target_verified"] = True
                                                    verification["pre_tap_text_verified"] = True
                                                    verification["tap_send_ok"] = True
                                                    verification["post_send_ui_verdict"] = "ui_displayed"
                                                    verification["post_send_ui_visible"] = True
                                                    verification["post_send_ui_detail"] = (
                                                        "ESP32 蓝牙硬件拼音键入并确认右侧新气泡上屏且输入框清空"
                                                    )
                                                    outcome_verified = True
                                                elif app_deliv == "rejected" or app_err in ("A11Y_DISABLED", "BUSY"):
                                                    tap_sent = False
                                                    if await _try_cancel_esp32_draft(hw_draft_id):
                                                        verification["esp32_fallback_reason"] = (
                                                            app_err or "ESP32_APPROVE_REJECTED_BEFORE_TAP"
                                                        )
                                                        run_tier2_ime = True
                                                        need_post_tier1_reobserve = True
                                                    else:
                                                        final_status = "failed"
                                                        final_conf = "failed"
                                                        err_code = app_err or "ESP32_DRAFT_RESIDUE_UNCLEARED"
                                                        err_detail = str(
                                                            app_res.get("error_detail")
                                                            or "硬件拼音发送前拦截后未能确认输入框清空，已中止自动回退"
                                                        )
                                                        verification["send_driver"] = "esp32_ble_hid_pinyin"
                                                        outcome_verified = True
                                                else:
                                                    final_status = "unknown"
                                                    final_conf = "unknown"
                                                    err_code = app_err or "SEND_RESULT_UNKNOWN"
                                                    err_detail = str(
                                                        app_res.get("error_detail")
                                                        or "硬件拼音点击发送后未能确认右侧新气泡，结果未知，禁止盲目重发"
                                                    )
                                                    verification["send_driver"] = "esp32_ble_hid_pinyin"
                                                    verification["tap_send_ok"] = None
                                                    verification["post_send_ui_verdict"] = "unknown"
                                                    verification["post_send_ui_visible"] = None
                                                    outcome_verified = True
                                    else:
                                        draft_err_code = str(draft_res.get("error_code") or "ESP32_DRAFT_ABORTED")
                                        partial_typed = bool(draft_res.get("partial_typed"))
                                        input_cleared = draft_res.get("input_cleared") is True
                                        if (partial_typed and not input_cleared) or draft_err_code == "DRAFT_ALREADY_STAGED":
                                            input_cleared = await _try_cancel_esp32_draft()
                                        if (not partial_typed or input_cleared) and (
                                            draft_err_code != "DRAFT_ALREADY_STAGED" or input_cleared
                                        ):
                                            verification["esp32_fallback_reason"] = draft_err_code
                                            run_tier2_ime = True
                                            need_post_tier1_reobserve = True
                                        else:
                                            final_status = "failed"
                                            final_conf = "failed"
                                            err_code = "ESP32_DRAFT_RESIDUE_UNCLEARED"
                                            err_detail = str(
                                                draft_res.get("error_detail")
                                                or "硬件拼音草稿中止后未能确认输入框已清空，已停止自动回退以避免重复拼接"
                                            )
                                            verification["send_driver"] = "esp32_ble_hid_pinyin"
                                            outcome_verified = True

                            if run_tier2_ime and need_post_tier1_reobserve:
                                await asyncio.sleep(0.08)
                                fb_guard_ok, g_status, g_code, g_detail = await _check_in_lock_guards()
                                if not fb_guard_ok:
                                    final_status = g_status
                                    err_code = g_code
                                    err_detail = g_detail
                                    outcome_verified = True
                                    run_tier2_ime = False
                                else:
                                    fb_raw = await ws_hub.call_rpc(
                                        dev_id,
                                        "observe.snapshot",
                                        {
                                            "include_tree": True,
                                            "include_screenshot": False,
                                            "som_overlay": False,
                                            "max_nodes": 120,
                                            "purpose": "verified_send_chat",
                                        },
                                    )
                                    fb_obs = unwrap_observation(fb_raw)
                                    fb_dict = fb_obs if isinstance(fb_obs, dict) else {}
                                    fb_pkg = str(fb_dict.get("pkg") or fb_dict.get("package") or "").strip()
                                    fb_err_code = ""
                                    fb_err_detail = ""
                                    if fb_pkg != WECHAT_PACKAGE:
                                        fb_err_code = "PRE_SEND_TARGET_MISMATCH"
                                        fb_err_detail = "回退受控输入法前检测到当前前台已离开微信，已中止发送"
                                    else:
                                        try:
                                            _assert_obs_matches_bound_wechat(
                                                fb_dict,
                                                expected_clone_slot=clone_slot,
                                                expected_wechat_id=db_sub.wechat_id or "",
                                                expected_wechat_account_name=db_sub.wechat_account_name or "",
                                            )
                                        except RuntimeError as acc_exc:
                                            acc_msg = str(acc_exc)
                                            if ws_hub is not None and (
                                                acc_msg.startswith("IN_APP_ACCOUNT_SWITCHED:")
                                                or acc_msg.startswith("CLONE_SLOT_MISMATCH:")
                                            ):
                                                ws_hub.clear_wechat_verifications(dev_id)
                                            if ":" in acc_msg:
                                                fb_err_code, fb_err_detail = [
                                                    p.strip() for p in acc_msg.split(":", 1)
                                                ]
                                            else:
                                                fb_err_code = "PRE_SEND_TARGET_MISMATCH"
                                                fb_err_detail = "回退受控输入法前账号状态校验失败，已中止发送"
                                    if not fb_err_code:
                                        fb_title_ok, _ = verify_chat_title(
                                            fb_dict, cname, exact_only=require_verified_contact
                                        )
                                        if not fb_title_ok:
                                            fb_err_code = "PRE_SEND_TARGET_MISMATCH"
                                            fb_err_detail = "回退受控输入法前未能确认当前仍在目标客户聊天窗口，已中止发送"
                                        elif require_verified_contact:
                                            fb_verified = fb_dict.get("stable_contact_id_verified") is True
                                            fb_stable = str(fb_dict.get("verified_stable_contact_id") or "").strip()
                                            if not fb_verified or fb_stable != expected_cust_stable_id:
                                                fb_err_code = (
                                                    "STABLE_CONTACT_MISMATCH"
                                                    if fb_stable
                                                    else "STABLE_CONTACT_UNVERIFIED"
                                                )
                                                fb_err_detail = "回退受控输入法前检测到当前聊天对象微信号未核验或不一致，已中止发送"
                                    if fb_err_code:
                                        final_status = "failed"
                                        final_conf = "failed"
                                        err_code = fb_err_code
                                        err_detail = fb_err_detail
                                        outcome_verified = True
                                        run_tier2_ime = False
                                    else:
                                        fb_input_state = inspect_chat_input_state(fb_dict)
                                        if fb_input_state["has_draft"]:
                                            final_status = "failed"
                                            final_conf = "failed"
                                            err_code = "CUSTOMER_INPUT_DRAFT_PRESENT"
                                            err_detail = "硬件拼音回退后检测到输入框仍有残余草稿，已中止发送以避免覆盖或拼接"
                                            verification["draft_detected"] = True
                                            outcome_verified = True
                                            run_tier2_ime = False
                                        elif (
                                            fb_input_state["input_count"] != 1
                                            or fb_input_state["input_pos"] is None
                                        ):
                                            final_status = "failed"
                                            final_conf = "failed"
                                            err_code = "CHAT_INPUT_TARGET_UNCONFIRMED"
                                            err_detail = "硬件拼音回退后未能安全确认唯一聊天输入框目标，已中止发送"
                                            verification["input_target_verified"] = False
                                            outcome_verified = True
                                            run_tier2_ime = False
                                        else:
                                            input_pos = fb_input_state["input_pos"]

                            if run_tier2_ime and "wechat.verifiedSendReply" in sess_methods and require_verified_contact and expected_cust_stable_id and not need_post_tier1_reobserve:
                                verification["send_driver"] = "controlled_a11y_ime"
                                verification["compound_rpc"] = True
                                cmp_guard_ok, g_status, g_code, g_detail = await _check_in_lock_guards()
                                if not cmp_guard_ok:
                                    final_status = g_status
                                    err_code = g_code
                                    err_detail = g_detail
                                    outcome_verified = True
                                    run_tier2_ime = False
                                else:
                                    # Mark may-have-dispatched BEFORE awaiting compound RPC so mid-flight task cancellation
                                    # or WS drop never persists `failed` (which could trigger duplicate auto-resend in SuperBots)!
                                    verification["expected_takeover_version"] = cur_takeover_ver
                                    tap_sent = True
                                    try:
                                        cmp_res = await ws_hub.call_rpc(
                                            dev_id,
                                            "wechat.verifiedSendReply",
                                            {
                                                "expected_stable_contact_id": expected_cust_stable_id,
                                                "target_text": reply,
                                                "expected_takeover_version": cur_takeover_ver,
                                                "expected_binding_version": cur_binding_ver,
                                                "require_verified_stable_contact": True,
                                            },
                                            timeout=35.0,
                                        )
                                    except RpcCallError as cmp_exc:
                                        final_status = "unknown"
                                        final_conf = "unknown"
                                        err_code = "SEND_RESULT_UNKNOWN"
                                        err_detail = f"复合发送通信异常({cmp_exc})，发送结果未知，禁止盲目重发"
                                        verification["post_send_ui_verdict"] = "unknown"
                                        verification["post_send_ui_visible"] = None
                                        outcome_verified = True
                                        run_tier2_ime = False
                                    else:
                                        cmp_dict = cmp_res if isinstance(cmp_res, dict) else {}
                                        raw_tap_ok = cmp_dict.get("tap_send_ok")
                                        verification["input_ok"] = bool(cmp_dict.get("input_ok"))
                                        verification["pre_tap_target_verified"] = bool(cmp_dict.get("pre_tap_target_verified"))
                                        verification["pre_tap_text_verified"] = bool(cmp_dict.get("pre_tap_text_verified"))
                                        verification["tap_send_ok"] = bool(raw_tap_ok) if isinstance(raw_tap_ok, bool) else None
                                        if cmp_dict.get("ok") is True and raw_tap_ok is True:
                                            tap_sent = True
                                            verdict = str(cmp_dict.get("post_send_ui_verdict") or "unknown")
                                            verification["post_send_ui_verdict"] = verdict
                                            verification["post_send_ui_visible"] = cmp_dict.get("post_send_ui_visible")
                                            verification["post_send_ui_detail"] = str(cmp_dict.get("post_send_ui_detail") or "")
                                            guard_valid, _, guard_error, _ = await _check_in_lock_guards()
                                            contradictory = any(cmp_dict.get(field) is not True for field in (
                                                "input_ok", "pre_tap_target_verified", "pre_tap_text_verified", "post_send_ui_visible",
                                            ))
                                            if (not guard_valid or contradictory
                                                    or type(cmp_dict.get("takeover_version")) is not int
                                                    or cmp_dict["takeover_version"] != cur_takeover_ver):
                                                verification["post_send_ui_verdict"] = "unknown"
                                                verification["post_send_ui_visible"] = None
                                                verification["post_guard_error"] = guard_error or "CONFLICTING_RECEIPT"
                                                final_status = final_conf = "unknown"
                                                err_code = "SEND_RESULT_UNKNOWN"
                                                err_detail = "复合回执矛盾或发送期间会话状态变更，禁止自动重发"
                                            elif verdict == "ui_displayed":
                                                final_status = "ui_displayed"
                                                final_conf = "ui_verified"
                                                err_code = ""
                                                err_detail = ""
                                            else:
                                                final_status = "unknown"
                                                final_conf = "unknown"
                                                err_code = str(cmp_dict.get("error_code") or "POST_SEND_VERIFY_INCONCLUSIVE")
                                                err_detail = str(cmp_dict.get("error_detail") or "发送后未能确认新气泡上屏，结果未知（禁止盲目重发）")
                                        elif (raw_tap_ok is False and cmp_dict.get("ok") is False
                                              and cmp_dict.get("post_send_ui_verdict") in (None, "not_sent")
                                              and cmp_dict.get("post_send_ui_visible") in (None, False)):
                                            # Device explicitly confirmed it aborted BEFORE tapping Send
                                            tap_sent = False
                                            final_status = "failed"
                                            final_conf = "failed"
                                            err_code = str(cmp_dict.get("error_code") or "VERIFIED_SEND_FAILED")
                                            err_detail = str(cmp_dict.get("error_detail") or "复合发送前校验未通过，已中止发送")
                                        else:
                                            final_status = "unknown"
                                            final_conf = "unknown"
                                            err_code = str(cmp_dict.get("error_code") or "SEND_RESULT_UNKNOWN")
                                            err_detail = str(cmp_dict.get("error_detail") or "复合发送回执缺少明确点击状态，结果未知（禁止盲目重发）")
                                        outcome_verified = True
                                        run_tier2_ime = False

                            if run_tier2_ime:
                                verification["send_driver"] = "controlled_a11y_ime"
                                set_action: dict[str, Any] = {
                                    "type": "set_text",
                                    "x": input_pos[0],
                                    "y": input_pos[1],
                                    "text": reply,
                                    "clear_first": False,
                                    "submit": False,
                                }
                                if require_verified_contact and expected_cust_stable_id:
                                    set_action["expected_stable_contact_id"] = expected_cust_stable_id
                                    set_action["require_verified_stable_contact"] = True
                                set_res = await ws_hub.call_rpc(
                                    dev_id,
                                    "action.exec",
                                    {
                                        "action": set_action,
                                        "executor": "auto",
                                        "fallback": "esp32",
                                        "humanize": "stealth",
                                    },
                                )
                                _assert_action_ok(set_res, "chat_set_text")
                                verification["input_ok"] = True
                                await asyncio.sleep(0.4)

                                tap_ok, g_status, g_code, g_detail = await _check_in_lock_guards()
                                if not tap_ok:
                                    final_status = g_status
                                    err_code = g_code
                                    err_detail = g_detail
                                    outcome_verified = True
                                else:
                                    pre_tap_raw = await ws_hub.call_rpc(
                                        dev_id,
                                        "observe.snapshot",
                                        {"include_tree": True, "include_screenshot": False, "som_overlay": False, "max_nodes": 120, "purpose": "verified_send_chat"},
                                    )
                                    pre_tap_obs = unwrap_observation(pre_tap_raw)
                                    pre_tap_dict = pre_tap_obs if isinstance(pre_tap_obs, dict) else {}
                                    pre_pkg = str(pre_tap_dict.get("pkg") or pre_tap_dict.get("package") or "").strip()
                                    pre_tap_err_code = ""
                                    pre_tap_err_detail = ""
                                    if pre_pkg != WECHAT_PACKAGE:
                                        pre_tap_err_code = "PRE_SEND_TARGET_MISMATCH"
                                        pre_tap_err_detail = (
                                            "点击发送前检测到当前前台已离开微信，已中止发送"
                                            if pre_pkg
                                            else "点击发送前未能确认当前前台应用为微信，已中止发送"
                                        )
                                    else:
                                        try:
                                            _assert_obs_matches_bound_wechat(
                                                pre_tap_dict,
                                                expected_clone_slot=clone_slot,
                                                expected_wechat_id=db_sub.wechat_id or "",
                                                expected_wechat_account_name=db_sub.wechat_account_name or "",
                                            )
                                        except RuntimeError as acc_exc:
                                            acc_msg = str(acc_exc)
                                            if ws_hub is not None and (
                                                acc_msg.startswith("IN_APP_ACCOUNT_SWITCHED:") or acc_msg.startswith("CLONE_SLOT_MISMATCH:")
                                            ):
                                                ws_hub.clear_wechat_verifications(dev_id)
                                            if ":" in acc_msg:
                                                pre_tap_err_code, pre_tap_err_detail = [p.strip() for p in acc_msg.split(":", 1)]
                                            else:
                                                pre_tap_err_code = "PRE_SEND_TARGET_MISMATCH"
                                                pre_tap_err_detail = "点击发送前账号状态校验失败，已中止发送"

                                    if not pre_tap_err_code:
                                        pre_title_ok, _ = verify_chat_title(
                                            pre_tap_dict, cname, exact_only=require_verified_contact
                                        )
                                        if not pre_title_ok:
                                            pre_tap_err_code = "PRE_SEND_TARGET_MISMATCH"
                                            pre_tap_err_detail = "点击发送前未能确认当前仍在目标客户聊天窗口，已中止发送"
                                        elif require_verified_contact:
                                            pre_obs_verified = pre_tap_dict.get("stable_contact_id_verified") is True
                                            pre_obs_stable = str(pre_tap_dict.get("verified_stable_contact_id") or "").strip()
                                            if not pre_obs_verified or pre_obs_stable != expected_cust_stable_id:
                                                pre_tap_err_code = "STABLE_CONTACT_MISMATCH" if pre_obs_stable else "STABLE_CONTACT_UNVERIFIED"
                                                pre_tap_err_detail = "点击发送前检测到当前聊天对象微信号未核验或与目标客户不一致，已中止发送"

                                    if pre_tap_err_code:
                                        final_status = "failed"
                                        final_conf = "failed"
                                        err_code = pre_tap_err_code
                                        err_detail = pre_tap_err_detail
                                        verification["pre_tap_target_verified"] = False
                                        outcome_verified = True
                                    else:
                                        pre_tap_state = inspect_chat_input_state(pre_tap_dict)
                                        if pre_tap_state["input_count"] != 1 or pre_tap_state["send_count"] != 1 or pre_tap_state["send_pos"] is None:
                                            final_status = "failed"
                                            final_conf = "failed"
                                            err_code = "PRE_SEND_TARGET_UNCONFIRMED"
                                            err_detail = "点击发送前未能安全确认输入框或发送按钮，已中止发送"
                                            verification["pre_tap_target_verified"] = False
                                            outcome_verified = True
                                        else:
                                            actual_input_text = pre_tap_state["input_text"]
                                            text_matches = (
                                                _utf16_unit_len(reply) < _UI_TREE_MAX_UTF16_UNITS
                                                and _utf16_unit_len(actual_input_text) < _UI_TREE_MAX_UTF16_UNITS
                                                and actual_input_text == reply
                                            )
                                            final_guard_ok = True
                                            if text_matches:
                                                final_guard_ok, g_status, g_code, g_detail = await _check_in_lock_guards()
                                            if not text_matches:
                                                final_status = "failed"
                                                final_conf = "failed"
                                                err_code = "PRE_SEND_INPUT_TEXT_MISMATCH"
                                                err_detail = "点击发送前检测到输入框文本与待发送内容不一致，已中止发送以避免误发"
                                                verification["pre_tap_target_verified"] = True
                                                verification["pre_tap_text_verified"] = False
                                                outcome_verified = True
                                            elif not final_guard_ok:
                                                final_status = g_status
                                                err_code = g_code
                                                err_detail = g_detail
                                                outcome_verified = True
                                            else:
                                                send_pos = pre_tap_state["send_pos"]
                                                verification["pre_tap_target_verified"] = True
                                                verification["pre_tap_text_verified"] = True
                                                tap_sent = True
                                                tap_send_action: dict[str, Any] = {"type": "tap", "x": send_pos[0], "y": send_pos[1]}
                                                if require_verified_contact and expected_cust_stable_id:
                                                    tap_send_action["expected_stable_contact_id"] = expected_cust_stable_id
                                                    tap_send_action["require_verified_stable_contact"] = True
                                                try:
                                                    tap_res = await ws_hub.call_rpc(
                                                        dev_id,
                                                        "action.exec",
                                                        {
                                                            "action": tap_send_action,
                                                            "executor": "auto",
                                                            "fallback": "esp32",
                                                            "humanize": "stealth",
                                                            "return_observe": True,
                                                        },
                                                    )
                                                except RpcCallError as tap_exc:
                                                    final_status = "unknown"
                                                    final_conf = "unknown"
                                                    err_code = "SEND_RESULT_UNKNOWN"
                                                    err_detail = f"点击发送后通信异常({tap_exc})，发送结果未知，禁止盲目重发"
                                                    verification["tap_send_ok"] = None
                                                    outcome_verified = True
                                                else:
                                                    if tap_res.get("ok") is not True:
                                                        final_status = "failed"
                                                        final_conf = "failed"
                                                        err_code = str(tap_res.get("error_code") or "SEND_TAP_FAILED")
                                                        err_detail = str(tap_res.get("detail") or "点击发送按钮失败")
                                                        verification["tap_send_ok"] = False
                                                        outcome_verified = True
                                                    else:
                                                        verification["tap_send_ok"] = True
                                                        post_obs = unwrap_observation(tap_res)
                                                        if not isinstance(post_obs, dict) or not (post_obs.get("nodes") or []):
                                                            try:
                                                                snap_after = await ws_hub.call_rpc(
                                                                    dev_id,
                                                                    "observe.snapshot",
                                                                    {"include_tree": True, "include_screenshot": False, "som_overlay": False, "max_nodes": 120, "purpose": "verified_send_chat"},
                                                                )
                                                                post_obs = unwrap_observation(snap_after)
                                                            except RpcCallError:
                                                                post_obs = {}

                                                        if verify_ui:
                                                            verdict, v_detail = verify_message_displayed_in_chat(
                                                                post_obs if isinstance(post_obs, dict) else {},
                                                                reply,
                                                            )
                                                            verification["post_send_ui_verdict"] = verdict
                                                            verification["post_send_ui_detail"] = v_detail
                                                            if verdict == "ui_displayed":
                                                                final_status = "ui_displayed"
                                                                final_conf = "ui_verified"
                                                                verification["post_send_ui_visible"] = True
                                                            elif verdict == "failed":
                                                                final_status = "failed"
                                                                final_conf = "failed"
                                                                err_code = "TEXT_STILL_IN_INPUT"
                                                                err_detail = v_detail
                                                                verification["post_send_ui_visible"] = False
                                                            else:
                                                                final_status = "unknown"
                                                                final_conf = "unknown"
                                                                err_code = "POST_SEND_VERIFY_INCONCLUSIVE"
                                                                err_detail = v_detail
                                                                verification["post_send_ui_visible"] = None
                                                            outcome_verified = True
                                                        else:
                                                            final_status = "accepted"
                                                            final_conf = "accepted_only"
                                                            outcome_verified = True
    except asyncio.CancelledError:
        if not outcome_verified:
            if tap_sent:
                final_status = "unknown"
                final_conf = "unknown"
                err_code = "SEND_RESULT_UNKNOWN"
                err_detail = "发送过程中连接中断，结果未知，禁止盲目重发"
                verification["tap_send_ok"] = None
            else:
                final_status = "failed"
                final_conf = "failed"
                err_code = err_code or "WS_DISCONNECTED"
                err_detail = err_detail or "设备连接中断，发送未发出已取消"
        persist_task = asyncio.ensure_future(_persist_final_outbound())
        try:
            await asyncio.shield(persist_task)
        except asyncio.CancelledError:
            await persist_task
        raise
    except RuntimeError as exc:
        msg = str(exc)
        if msg.startswith("DEVICE_BUSY:"):
            err_code = "DEVICE_BUSY"
            err_detail = f"设备 {dev_id} 当前正被占用，请稍后重试"
        elif ":" in msg:
            cand_code, cand_detail = msg.split(":", 1)
            cand_code = cand_code.strip()
            if re.fullmatch(r"[A-Z][A-Z0-9_]{2,48}", cand_code):
                err_code = cand_code
                err_detail = cand_detail.strip()
            else:
                err_code = "DEVICE_EXEC_ERROR"
                err_detail = "设备执行阶段异常，请稍后重试"
        else:
            err_code = "DEVICE_EXEC_ERROR"
            err_detail = "设备执行阶段异常，请稍后重试"
        logger.warning(
            "Outbound send runtime error sub=%s error_code=%s exc_type=%s",
            sub.id,
            err_code,
            type(exc).__name__,
        )
        if tap_sent and not outcome_verified:
            final_status = "unknown"
            final_conf = "unknown"
            err_code = "SEND_RESULT_UNKNOWN"
    except RpcCallError as exc:
        logger.warning(
            "Outbound send RPC error sub=%s error_code=%s exc_type=%s",
            sub.id,
            "SEND_RESULT_UNKNOWN" if tap_sent else "DEVICE_RPC_ERROR",
            type(exc).__name__,
        )
        if tap_sent:
            final_status = "unknown"
            final_conf = "unknown"
            err_code = "SEND_RESULT_UNKNOWN"
            err_detail = "发送阶段连接异常，结果未知，禁止盲目重发"
        else:
            final_status = "failed"
            final_conf = "failed"
            err_code = "DEVICE_RPC_ERROR"
            err_detail = "设备通信异常，未能完成发送"
    except Exception as exc:
        logger.warning(
            "Outbound send unexpected error sub=%s error_code=%s exc_type=%s",
            sub.id,
            "SEND_RESULT_UNKNOWN" if tap_sent else "INTERNAL_SEND_ERROR",
            type(exc).__name__,
        )
        if tap_sent:
            final_status = "unknown"
            final_conf = "unknown"
            err_code = "SEND_RESULT_UNKNOWN"
            err_detail = "发送阶段异常，结果未知，禁止盲目重发"
        else:
            final_status = "failed"
            final_conf = "failed"
            err_code = "INTERNAL_SEND_ERROR"
            err_detail = "服务端发送处理异常，请稍后重试"

    persist_task = asyncio.create_task(_persist_final_outbound())
    try:
        serialized = await asyncio.shield(persist_task)
    except asyncio.CancelledError:
        await persist_task
        raise

    return {
        "ok": final_status in ("ui_displayed", "accepted"),
        "idempotent_replay": False,
        "error_code": err_code,
        "error_detail": err_detail,
        "outbound": serialized,
    }


def assert_reconcile_obs_source_and_isolation(
    obs: dict[str, Any] | None,
    *,
    sub: ServiceSubscription,
    ws_hub=None,
) -> dict[str, Any]:
    """Validates chooser/isolation/source consistency BEFORE empty-tree or open-app routing."""
    obs_dict = obs if isinstance(obs, dict) else {}
    expected_slot = (sub.wechat_clone_slot or "primary").strip() or "primary"
    expected_wxid = (sub.wechat_id or "").strip()
    expected_wxname = (sub.wechat_account_name or "").strip()
    dev_id = (sub.bound_device_id or "").strip()

    win_source = str(obs_dict.get("wechat_window_source") or "").strip().lower()
    block_code = str(obs_dict.get("block_error_code") or "").strip()
    raw_iso = obs_dict.get("isolation_blocked")
    isolation_blocked = raw_iso is True or (isinstance(raw_iso, str) and raw_iso.strip().lower() == "true")
    obs_pkg = str(obs_dict.get("pkg") or obs_dict.get("package") or "").strip()

    if (
        win_source == "dual_app_chooser"
        or block_code in {"DUAL_APP_CHOOSER_VISIBLE", "DUAL_WECHAT_CHOOSER_BLOCKED"}
        or is_system_dual_app_chooser(obs_dict, clone_slot=expected_slot)
    ):
        raise ValueError("DUAL_APP_CHOOSER_VISIBLE: 检测到系统分身选择器，无法确认当前已打开的可信主微信，保留待核对状态")

    if win_source == "clone_b" or block_code in {"CLONE_SLOT_MISMATCH", "CLONE_WECHAT_BLOCKED", "WECHAT_CLONE_BLOCKED"}:
        if ws_hub is not None and dev_id:
            ws_hub.clear_wechat_verifications(dev_id)
        raise ValueError("CLONE_SLOT_MISMATCH: 当前微信分身槽位与绑定槽位不符，禁止跨分身核对")

    if block_code == "WECHAT_SOURCE_UNKNOWN" or win_source == "unknown":
        raise ValueError("WECHAT_SOURCE_UNKNOWN: 检测到微信窗口来源不明，无法确认绑定主微信，保留待核对状态")

    if block_code == "IN_APP_ACCOUNT_SWITCHED":
        if ws_hub is not None and dev_id:
            ws_hub.clear_wechat_verifications(dev_id)
        raise ValueError("IN_APP_ACCOUNT_SWITCHED: 检测到应用内微信账号与绑定客服不符，已阻断未读核对")

    if isolation_blocked:
        raise ValueError("WECHAT_ISOLATION_BLOCKED: 当前设备处于微信隔离阻断状态，无法确认绑定主微信，保留待核对状态")

    if win_source:
        if win_source not in {"non_wechat", "dual_app_chooser", "primary_verified", "clone_b", "unknown"}:
            raise ValueError("WECHAT_SOURCE_UNKNOWN: 检测到未知微信窗口来源标识，无法确认绑定主微信，保留待核对状态")
        if win_source == "non_wechat" and obs_pkg == WECHAT_PACKAGE:
            raise ValueError("WECHAT_SOURCE_UNKNOWN: 检测到微信窗口来源标识自相矛盾，保留待核对状态")
        if win_source == "primary_verified" and obs_pkg != WECHAT_PACKAGE:
            raise ValueError("WECHAT_SOURCE_UNKNOWN: 检测到微信窗口来源标识与前台应用不符，保留待核对状态")

    try:
        _assert_obs_matches_bound_wechat(
            obs_dict,
            expected_clone_slot=expected_slot,
            expected_wechat_id=expected_wxid,
            expected_wechat_account_name=expected_wxname,
        )
    except RuntimeError as exc:
        if ws_hub is not None and dev_id and (
            str(exc).startswith("IN_APP_ACCOUNT_SWITCHED:") or str(exc).startswith("CLONE_SLOT_MISMATCH:")
        ):
            ws_hub.clear_wechat_verifications(dev_id)
        raise ValueError(str(exc)) from exc

    obs_v_wxid = str(obs_dict.get("verified_wechat_id") or "").strip()
    if expected_wxid and obs_v_wxid and obs_v_wxid != expected_wxid:
        if ws_hub is not None and dev_id:
            ws_hub.clear_wechat_verifications(dev_id)
        raise ValueError("IN_APP_ACCOUNT_SWITCHED: 检测到设备核验微信号与绑定客服不符，已阻断复核")

    return obs_dict


def validate_reconcile_home_observation(
    obs: dict[str, Any] | None,
    *,
    sub: ServiceSubscription,
    ws_hub=None,
    dev: Device | None = None,
    expected_binding_version: int | None = None,
    require_account_proof: bool = False,
) -> dict[str, Any]:
    obs_dict = assert_reconcile_obs_source_and_isolation(obs, sub=sub, ws_hub=ws_hub)
    nodes = obs_dict.get("nodes")
    if not isinstance(nodes, list) or len(nodes) == 0:
        raise ValueError("RECONCILE_EMPTY_UI_TREE: 未采集到有效界面节点，无法确认微信主会话列表，保留待核对状态")

    expected_slot = (sub.wechat_clone_slot or "primary").strip() or "primary"
    obs_pkg = str(obs_dict.get("pkg") or obs_dict.get("package") or "").strip()
    if obs_pkg != WECHAT_PACKAGE:
        raise ValueError("RECONCILE_WRONG_APP: 当前前台应用不是微信主程序，无法确认未读状态")

    if not is_wechat_home_list(obs_dict):
        raise ValueError("RECONCILE_WRONG_SCREEN: 当前界面不是微信主会话列表页，无法确认未读状态")

    expected_wxid = (sub.wechat_id or "").strip()
    expected_wxname = (sub.wechat_account_name or "").strip()
    dev_id = (sub.bound_device_id or "").strip()

    sess = ws_hub.get_session(dev_id) if (ws_hub is not None and dev_id) else None
    raw_caps = list(sess.capabilities or []) if (sess is not None and sess.capabilities) else (
        list(dev.capabilities or []) if (dev is not None and dev.capabilities) else []
    )
    cap_set = {str(c) for c in raw_caps}

    raw_slot = str(obs_dict.get("active_clone_slot") or obs_dict.get("clone_slot") or obs_dict.get("wechat_clone_slot") or "").strip()
    if not raw_slot and "android_user_id" in obs_dict and obs_dict["android_user_id"] is not None:
        try:
            raw_slot = "clone" if int(obs_dict["android_user_id"]) > 0 else "primary"
        except Exception:
            raw_slot = ""
    if ("wechat_clone_isolation" in cap_set or "dual_wechat_present" in cap_set) and not raw_slot:
        raise ValueError("ACCOUNT_SLOT_MISSING: 设备开启分身隔离但快照缺少微信槽位标识，禁止假报复核成功")

    obs_v_wxid = str(obs_dict.get("verified_wechat_id") or "").strip()
    obs_wxid = str(obs_dict.get("logged_in_wechat_id") or "").strip()
    if require_account_proof and expected_wxid:
        has_obs_wxid = (obs_wxid == expected_wxid) or (obs_v_wxid == expected_wxid)
        bv = int(expected_binding_version if expected_binding_version is not None else (sub.binding_version or 1))
        has_ws_login = bool(
            ws_hub is not None
            and dev_id
            and ws_hub.get_wechat_login_verification(
                dev_id,
                sub.id,
                binding_version=bv,
                wechat_id=expected_wxid,
                clone_slot=expected_slot,
            )
            is not None
        )
        if not has_obs_wxid and not has_ws_login:
            raise ValueError("WECHAT_PRIMARY_UNVERIFIED: 缺少与当前绑定主号一致的微信账号实证，禁止假报复核成功")

    return obs_dict


async def ingest_unread_candidates_from_obs(
    session: AsyncSession,
    *,
    sub: ServiceSubscription,
    obs: dict[str, Any],
    ws_hub=None,
    dev: Device | None = None,
    expected_binding_version: int | None = None,
    expected_generation: str | None = None,
    require_account_proof: bool = False,
) -> list[dict[str, Any]]:
    """Extracts unread candidates from observation and persists deduplicated `unread_detected` events."""
    from app.services.wechat_operator_relay import get_operator_relay_config, is_operator_private_chat

    await session.flush()
    original_generation = sub.reconcile_generation if expected_generation is None else expected_generation
    await _serialize_sqlite_reconcile(session, sub_id=sub.id)
    await session.refresh(sub, with_for_update=True)
    if original_generation != sub.reconcile_generation:
        raise ValueError("RECONCILE_GENERATION_CHANGED: 未读状态已更新，请重新核对")
    obs_dict = validate_reconcile_home_observation(
        obs,
        sub=sub,
        ws_hub=ws_hub,
        dev=dev,
        expected_binding_version=expected_binding_version,
        require_account_proof=require_account_proof,
    )
    cands = find_unread_candidates_from_a11y(obs_dict)
    cfg = get_operator_relay_config(sub)
    op_name = (cfg.get("operator_display_name") or "").strip()
    op_wxid = (cfg.get("operator_wechat_id") or "").strip()
    has_operator_identity = bool(
        (cfg["enabled"] and cfg["binding_state"] != "unbound")
        or cfg["binding_state"] == "bound"
    )
    needs_reconcile_review = False
    recorded: list[dict[str, Any]] = []
    for item in cands:
        cname = str(item.get("customer") or "").strip()
        preview = str(item.get("preview") or "").strip()
        is_group = bool(item.get("is_group", False))
        if not cname:
            continue
        item_wxid = str(item.get("stable_contact_id") or item.get("sender_wechat_id") or "").strip()
        matches_operator = bool(
            not is_group
            and has_operator_identity
            and (
                is_operator_private_chat(sub, sender_name=cname, sender_wechat_id=item_wxid)
                or (op_wxid and item_wxid and item_wxid == op_wxid)
                or (op_wxid and cname == op_wxid)
                or (op_name and cname.lower() == op_name.lower() and not (item_wxid and op_wxid and item_wxid != op_wxid))
            )
        )
        if matches_operator:
            same_name_cust = (
                await session.execute(
                    select(WeChatCsCustomer.id)
                    .where(
                        WeChatCsCustomer.subscription_id == sub.id,
                        func.lower(WeChatCsCustomer.customer_name) == cname.lower(),
                    )
                    .limit(1)
                )
            ).scalar_one_or_none()
            if same_name_cust is not None:
                needs_reconcile_review = True
                await append_channel_event(
                    session,
                    sub=sub,
                    event_type="resync_required",
                    customer_name="",
                    customer_id="",
                    direction="system",
                    content_text="检测到客户与经理同名，未读核对已保守跳过并标记需人工复核",
                    needs_read_confirm=True,
                    reconcile_warning="检测到客户与经理同名，无法仅凭未读列表昵称区分，已保守跳过并标记需复核",
                    meta_json={
                        "reason": "operator_customer_name_collision",
                        "needs_review": True,
                        "display_name": cname,
                    },
                )
                record_audit_log(
                    session,
                    sub=sub,
                    actor="system",
                    device_id=sub.bound_device_id or "",
                    customer_name=cname,
                    action_taken="unread_reconcile_review",
                    action_detail="检测到客户与经理同名，未读核对已保守跳过并标记需人工复核",
                    status="needs_review",
                )
            continue
        digest = hashlib.sha256(f"{cname}|{preview}".encode("utf-8")).hexdigest()[:16]
        dedupe_key = f"unread:{sub.id}:{cname}:{digest}"
        ev, created = await append_channel_event(
            session,
            sub=sub,
            event_type="unread_detected",
            customer_name=cname,
            is_group=is_group,
            dedupe_key=dedupe_key,
            direction="inbound",
            content_text=preview,
            raw_summary=preview,
            needs_read_confirm=True,
            meta_json={"x": item.get("x"), "y": item.get("y")},
        )
        recorded.append({"customer_name": cname, "preview": preview, "seq": ev.seq, "created": created})
    if needs_reconcile_review:
        sub.require_unread_reconcile()
    else:
        sub.needs_unread_reconcile = False
    await session.flush()
    return recorded


def _extract_scoped_ingress_claims(
    ws_hub,
    device_id: str,
    payload: dict[str, Any],
) -> tuple[bool, str, int, str, str]:
    sess = ws_hub.get_session(device_id) if (ws_hub is not None and device_id) else None
    sess_registered = bool(sess is not None and getattr(sess, "registered", False))
    sess_caps = (
        {str(c).strip() for c in (getattr(sess, "capabilities", None) or []) if str(c).strip()}
        if sess_registered
        else set()
    )
    declared_scoped = SCOPED_INGRESS_CAPABILITY in sess_caps

    has_sub_key = "subscription_id" in payload
    has_bv_key = "binding_version" in payload
    scoped_required = declared_scoped or has_sub_key or has_bv_key
    if not scoped_required:
        return False, "", 0, "", ""

    raw_sub = payload.get("subscription_id")
    if not isinstance(raw_sub, str) or not raw_sub.strip():
        return (
            True,
            "",
            0,
            "SUBSCRIPTION_ID_REQUIRED",
            "缺少有效的 subscription_id，拒绝受理当前微信入站事件",
        )
    req_sub_id = raw_sub.strip()

    raw_bv = payload.get("binding_version")
    if type(raw_bv) is not int or raw_bv <= 0:
        return (
            True,
            req_sub_id,
            0,
            "BINDING_VERSION_REQUIRED",
            "缺少有效的正整数 binding_version，拒绝受理当前微信入站事件",
        )

    return True, req_sub_id, raw_bv, "", ""


async def _resolve_device_primary_ingress_subscription(
    session: AsyncSession,
    *,
    ws_hub,
    device_id: str,
    payload: dict[str, Any],
    verified_wxid: str,
    require_wechat_id_configured: bool,
    now: datetime | None = None,
) -> tuple[ServiceSubscription | None, str, str, bool]:
    scoped_required, req_sub_id, req_bv, claim_err_code, claim_err_detail = _extract_scoped_ingress_claims(
        ws_hub,
        device_id,
        payload,
    )
    if claim_err_code:
        return None, claim_err_code, claim_err_detail, False

    cur_now = _as_utc(now) or utcnow()
    await _serialize_sqlite_reconcile(session, device_id=device_id)
    subs = list(
        (
            await session.execute(
                select(ServiceSubscription).where(
                    ServiceSubscription.service_code == "wechat_cs",
                    ServiceSubscription.status == "active",
                    ServiceSubscription.channel_type == "device_wechat",
                    ServiceSubscription.bound_device_id == device_id,
                ).order_by(ServiceSubscription.id).with_for_update()
            )
        ).scalars().all()
    )
    primary_candidates = [
        s for s in subs if (s.wechat_clone_slot or "primary") == "primary"
    ]
    active_primary = [
        s
        for s in primary_candidates
        if _as_utc(s.expires_at) is None or _as_utc(s.expires_at) >= cur_now
    ]

    if len(active_primary) > 1:
        return (
            None,
            "AMBIGUOUS_DEVICE_SUBSCRIPTION",
            f"设备 {device_id} 主微信槽位存在 {len(active_primary)} 个有效客服订阅，存在绑定歧义，已拒绝处理",
            False,
        )

    if not active_primary:
        if scoped_required:
            if any(s.id == req_sub_id for s in primary_candidates):
                return None, "SUBSCRIPTION_INACTIVE", "当前客服订阅已过期，禁止处理", False
            target_sub = await session.get(ServiceSubscription, req_sub_id)
            if target_sub is not None:
                if (target_sub.bound_device_id or "").strip() != device_id:
                    return None, "SUBSCRIPTION_MISMATCH", "目标订阅与当前绑定设备不匹配，已拒绝处理", False
                if (target_sub.wechat_clone_slot or "primary") != "primary":
                    return None, "ACCOUNT_SLOT_MISMATCH", "目标订阅非主微信槽位，已拒绝处理", False
                return None, "SUBSCRIPTION_INACTIVE", "当前客服订阅未启用或已过期，禁止处理", False
        elif primary_candidates:
            return None, "SUBSCRIPTION_INACTIVE", "当前客服订阅已过期，禁止核验联系人", False
        return (
            None,
            "DEVICE_SUBSCRIPTION_NOT_FOUND",
            f"未找到绑定设备 {device_id} (primary) 的有效客服订阅",
            False,
        )

    sub = active_primary[0]
    if scoped_required:
        if req_sub_id != sub.id:
            return (
                None,
                "SUBSCRIPTION_MISMATCH",
                "事件中的 subscription_id 与设备当前绑定订阅不一致，已拒绝处理",
                False,
            )
        cur_bv = int(sub.binding_version or 1)
        if req_bv != cur_bv:
            return (
                None,
                "BINDING_VERSION_MISMATCH",
                f"事件中的 binding_version (v{req_bv}) 与当前订阅绑定版本 (v{cur_bv}) 不一致，已拒绝处理",
                False,
            )

    exp_wxid = (sub.wechat_id or "").strip()
    if require_wechat_id_configured and not exp_wxid:
        return (
            None,
            "WECHAT_ID_UNCONFIGURED",
            "客服订阅尚未绑定主微信号(wechat_id)，无法校验同号一致性",
            False,
        )
    if exp_wxid and exp_wxid != verified_wxid:
        return (
            sub,
            "IN_APP_ACCOUNT_SWITCHED",
            "设备核验主微信号与当前绑定客服微信号不符，请切回绑定账号后重新核验",
            True,
        )
    return sub, "", "", False


async def record_device_chat_backfill_event(
    db,
    *,
    device_id: str,
    payload: dict[str, Any],
    ws_hub=None,
) -> dict[str, Any]:
    """
    Persists verified, user-initiated single private-chat inbound messages from Main WeChat (u0).

    Strict invariants:
    - Rejects clone slots (`clone`, `android_user_id > 0`, `is_clone=True`) and group chats.
    - Requires verified real-device source mode (`real_device_a11y` | `real_device_ocr`) and verified WeChat ID.
    - Accepts ONLY `direction == "inbound"` messages (excludes self-sent outbound messages).
    - Never promotes display nickname to `stable_contact_id`.
    - Marks persisted `inbound_message` events with `history_backfill=True, is_history=True, auto_reply_allowed=False`
      and NEVER triggers auto-reply or auto-patrol.
    """
    import re

    clone_slot = str(payload.get("clone_slot") or payload.get("wechat_clone_slot") or "").strip().lower()
    raw_uid = payload.get("android_user_id")
    android_uid = int(raw_uid) if isinstance(raw_uid, (int, float)) or (isinstance(raw_uid, str) and raw_uid.strip().isdigit()) else 0
    is_clone = bool(payload.get("is_clone", False))
    if clone_slot != "primary" or android_uid > 0 or is_clone:
        return {
            "ok": False,
            "error_code": "CLONE_SLOT_FORBIDDEN",
            "error_detail": "分身或非主用户槽位(u999)严禁补收或采集入库",
        }

    source_mode = str(payload.get("source_mode") or "").strip()
    if source_mode not in ("real_device_a11y", "real_device_ocr"):
        return {
            "ok": False,
            "error_code": "INVALID_SOURCE_MODE",
            "error_detail": f"不支持或非真机采集来源 ({source_mode or 'unknown'})",
        }

    if bool(payload.get("is_group", False)):
        return {
            "ok": False,
            "error_code": "GROUP_CHAT_FORBIDDEN",
            "error_detail": "严禁补收群聊消息，仅限单个客户私聊",
        }

    cname = str(payload.get("target_customer_name") or "").strip()
    header_title = str(payload.get("observed_header_title") or cname).strip()
    if not cname or cname in ("微信", "WeChat") or re.search(r"[\(（]\d+[\)）]$", cname) or re.search(r"[\(（]\d+[\)）]$", header_title):
        return {
            "ok": False,
            "error_code": "GROUP_CHAT_FORBIDDEN" if re.search(r"[\(（]\d+[\)）]$", cname or header_title) else "TARGET_CUSTOMER_REQUIRED",
            "error_detail": "目标单聊客户名无效或包含群聊人数标记",
        }
    if header_title and header_title != cname:
        logger.warning("WECHAT_CHAT_BACKFILL rejected device=%s error_code=CHAT_TITLE_MISMATCH", device_id)
        return {
            "ok": False,
            "error_code": "CHAT_TITLE_MISMATCH",
            "error_detail": "顶部聊天标题与指定私聊客户不匹配，已拒绝补收",
        }

    verified_wxid = str(payload.get("verified_wechat_id") or "").strip()
    if not verified_wxid:
        return {
            "ok": False,
            "error_code": "WECHAT_PRIMARY_UNVERIFIED",
            "error_detail": "缺少主微信(u0)「我」页微信号核验凭证",
        }

    raw_msgs = payload.get("messages")
    if not isinstance(raw_msgs, list) or not raw_msgs:
        return {
            "ok": False,
            "error_code": "NO_INBOUND_MESSAGES",
            "error_detail": "补收消息列表为空",
        }

    default_proof = "media_projection_local_ocr" if source_mode == "real_device_ocr" else "a11y_chat_visible"
    raw_proof = str(payload.get("source_proof") or "").strip()
    source_proof = raw_proof or default_proof
    if source_proof != default_proof:
        return {
            "ok": False,
            "error_code": "INVALID_SOURCE_PROOF",
            "error_detail": "历史补收证据类型与采集模式不匹配，禁止与实时证据混用",
        }
    consent_ok, consent_code, consent_detail = validate_screen_consent_and_source_mode(
        payload,
        expected_ocr=(source_mode == "real_device_ocr"),
        expected_source_mode=source_mode,
    )
    if not consent_ok:
        return {
            "ok": False,
            "error_code": consent_code,
            "error_detail": consent_detail,
        }
    consent_mode = str(payload.get("capture_consent_mode") or ("explicit_one_time_user_consent" if source_mode == "real_device_ocr" else "a11y_visible")).strip()

    async with db.session_factory() as session:
        sub, resolve_err, resolve_detail, clear_ws = await _resolve_device_primary_ingress_subscription(
            session,
            ws_hub=ws_hub,
            device_id=device_id,
            payload=payload,
            verified_wxid=verified_wxid,
            require_wechat_id_configured=False,
        )
        if resolve_err:
            if clear_ws and sub is not None and ws_hub is not None:
                ws_hub.clear_wechat_verifications(device_id, subscription_id=sub.id)
            logger.warning("WECHAT_CHAT_BACKFILL rejected device=%s error_code=%s", device_id, resolve_err)
            return {
                "ok": False,
                "error_code": resolve_err,
                "error_detail": resolve_detail,
            }
        assert sub is not None

        dev_row = await session.get(Device, device_id)
        simulated = is_simulated_device(dev_row, ws_hub, device_id)
        req_stable_id = str(payload.get("stable_contact_id") or "").strip()
        req_stable_verified = bool(payload.get("stable_contact_id_verified", False))
        req_is_verified_cand = (
            not simulated
            and req_stable_verified
            and is_valid_wechat_id(req_stable_id)
            and req_stable_id != verified_wxid
            and req_stable_id != cname
            and str(payload.get("identity_confidence") or "") == "verified_device"
        )

        from app.db.models import WeChatCsOperatorPairing
        from app.services.wechat_operator_relay import (
            get_operator_relay_config,
            is_operator_private_chat,
        )

        now = utcnow()
        cfg = get_operator_relay_config(sub)
        cur_bv = int(sub.binding_version or 1)
        cur_relay_bv = int(cfg["relay_binding_version"])
        cfg_op_wxid = (cfg.get("operator_wechat_id") or "").strip()
        cfg_op_name = (cfg.get("operator_display_name") or "").strip()
        op_wxids: set[str] = {cfg_op_wxid} if cfg_op_wxid else set()
        op_names: set[str] = {cfg_op_name} if cfg_op_name else set()
        missing_wxid_for_matched_name = bool(
            cfg_op_name
            and not cfg_op_wxid
            and (cname.lower() == cfg_op_name.lower() or header_title.lower() == cfg_op_name.lower())
        )

        pairing_rows = list(
            (
                await session.execute(
                    select(WeChatCsOperatorPairing).where(
                        WeChatCsOperatorPairing.subscription_id == sub.id,
                        WeChatCsOperatorPairing.status.in_(("pending", "device_verified", "blocked_unverified")),
                    )
                )
            ).scalars().all()
        )
        for pairing in pairing_rows:
            p_exp = _as_utc(pairing.expires_at)
            if p_exp is not None and p_exp < now:
                continue
            if int(pairing.binding_version or 1) != cur_bv:
                continue
            if int(getattr(pairing, "relay_binding_version", 1) or 1) != cur_relay_bv:
                continue
            p_wxids = {
                w
                for w in (
                    (pairing.expected_operator_wechat_id or "").strip(),
                    (pairing.observed_sender_wechat_id or "").strip(),
                    (pairing.observed_stable_contact_key or "").strip(),
                )
                if w
            }
            p_names = {
                n
                for n in (
                    (pairing.expected_operator_display_name or "").strip(),
                    (pairing.observed_sender_name or "").strip(),
                )
                if n
            }
            op_wxids.update(p_wxids)
            op_names.update(p_names)
            if any(n.lower() in (cname.lower(), header_title.lower()) for n in p_names) and not p_wxids:
                missing_wxid_for_matched_name = True

        req_role = str(payload.get("role") or "").strip().lower()
        req_live_role = str(payload.get("live_role") or "").strip().lower()
        req_is_operator = bool(payload.get("is_operator", False) or payload.get("is_manager", False))
        req_sender_wxid = str(payload.get("sender_wechat_id") or "").strip()
        req_target_wxid = str(payload.get("target_wechat_id") or payload.get("contact_wechat_id") or "").strip()
        raw_customer_ref = str(payload.get("customer_ref") or "").strip()
        ref_stable_id = raw_customer_ref[7:].strip() if raw_customer_ref.startswith("stable:") else raw_customer_ref
        cand_wxids = {w for w in (req_stable_id, req_sender_wxid, req_target_wxid, ref_stable_id) if w}

        explicit_operator_role = (
            req_role in ("operator", "manager")
            or req_live_role in ("operator", "manager")
            or req_is_operator
        )
        wxid_matches_operator = bool(
            (cand_wxids & op_wxids)
            or cname in op_wxids
            or header_title in op_wxids
            or any(is_operator_private_chat(sub, sender_name="", sender_wechat_id=w) for w in cand_wxids)
        )
        msg_operator_hit = any(
            isinstance(item, dict)
            and (
                str(item.get("role") or "").strip().lower() in ("operator", "manager")
                or str(item.get("live_role") or "").strip().lower() in ("operator", "manager")
                or bool(item.get("is_operator", False) or item.get("is_manager", False))
                or str(item.get("sender_wechat_id") or "").strip() in op_wxids
                or str(item.get("stable_contact_id") or "").strip() in op_wxids
            )
            for item in raw_msgs
        )
        op_names_lower = {n.lower() for n in op_names}
        name_matches_operator = bool(
            cname.lower() in op_names_lower
            or header_title.lower() in op_names_lower
            or is_operator_private_chat(sub, sender_name=cname, sender_wechat_id="")
            or is_operator_private_chat(sub, sender_name=header_title, sender_wechat_id="")
        )
        verified_different_customer = bool(
            req_is_verified_cand
            and op_wxids
            and not missing_wxid_for_matched_name
            and req_stable_id not in op_wxids
            and not (cand_wxids - {req_stable_id})
        )
        if (
            explicit_operator_role
            or wxid_matches_operator
            or msg_operator_hit
            or (name_matches_operator and not verified_different_customer)
        ):
            logger.warning("WECHAT_CHAT_BACKFILL rejected device=%s error_code=OPERATOR_ROLE_CONFLICT", device_id)
            return {
                "ok": False,
                "error_code": "OPERATOR_ROLE_CONFLICT",
                "error_detail": "内部客户经理私聊或未核实同名会话禁止作为客户历史补收，请先核实独立客户微信号",
            }

        try:
            cust = await get_or_create_customer(
                session,
                sub=sub,
                customer_name=cname,
                stable_contact_id=req_stable_id if req_is_verified_cand else "",
                verified_stable_contact=req_is_verified_cand,
            )
        except AmbiguousCustomerError:
            logger.warning("WECHAT_CHAT_BACKFILL rejected device=%s error_code=AMBIGUOUS_CUSTOMER", device_id)
            return {
                "ok": False,
                "error_code": "AMBIGUOUS_CUSTOMER",
                "error_detail": "存在同名客户记录，禁止按昵称补收，请先完成联系人微信号核验",
            }
        except CustomerIdentityConflictError:
            logger.warning("WECHAT_CHAT_BACKFILL rejected device=%s error_code=STABLE_CONTACT_COLLISION", device_id)
            return {
                "ok": False,
                "error_code": "STABLE_CONTACT_COLLISION",
                "error_detail": "客户稳定微信号与既有档案冲突，已拒绝补收",
            }
        contact_verified = (
            not simulated
            and req_stable_verified
            and is_valid_wechat_id(req_stable_id)
            and req_stable_id != verified_wxid
            and req_stable_id != cname
            and bool(
                (cust.stable_contact_verified and cust.stable_contact_id == req_stable_id and int(cust.stable_contact_binding_version or 0) == cur_bv)
                or (not cust.stable_contact_verified and str(payload.get("identity_confidence") or "") == "verified_device")
            )
        )
        eff_stable_id = req_stable_id if contact_verified else ""
        eff_conf = "verified_device" if contact_verified else "unverified"
        if contact_verified and not cust.stable_contact_verified and not (cust.stable_contact_id or "").strip():
            cust.stable_contact_id = eff_stable_id
            cust.stable_contact_verified = True
            cust.stable_contact_binding_version = cur_bv
            cust.customer_key = f"wxid:{eff_stable_id}"
        cust_identity_scope = f"{cust.id}:{eff_stable_id}" if eff_stable_id else cust.id
        cust_hash = hashlib.sha256(cust_identity_scope.encode("utf-8")).hexdigest()[:12]

        ingested = 0
        deduped = 0
        skipped_outbound = 0
        seq_list: list[int] = []
        sample_text = ""

        for idx, item in enumerate(raw_msgs):
            if not isinstance(item, dict):
                continue
            direction = str(item.get("direction") or "").strip().lower()
            if direction != "inbound":
                skipped_outbound += 1
                continue
            msg_text = str(item.get("content_text") or "").strip()
            if not msg_text:
                continue
            msg_type = str(item.get("msg_type") or "text").strip() or "text"
            sec_time = str(item.get("section_time") or "").strip()
            raw_src_id = str(item.get("source_msg_id") or "").strip()
            raw_dedupe = str(item.get("dedupe_key") or "").strip()
            if raw_dedupe:
                dedupe_key = f"{sub.id}:{raw_dedupe}" if not raw_dedupe.startswith(sub.id) else raw_dedupe
            else:
                digest = hashlib.sha256(f"{sec_time}|{msg_text}".encode("utf-8")).hexdigest()[:16]
                dedupe_key = f"bkf:{sub.id}:primary:{cust.id}:{cust_hash}:{digest}:{idx}"
            if not raw_src_id:
                raw_src_id = f"bkf_{cust.id}_{cust_hash}_{hashlib.sha256(msg_text.encode('utf-8')).hexdigest()[:12]}_{idx}"

            ev, created = await append_channel_event(
                session,
                sub=sub,
                event_type="inbound_message",
                customer_name=cname,
                customer_id=cust.id,
                is_group=False,
                source_msg_id=raw_src_id,
                dedupe_key=dedupe_key,
                direction="inbound",
                msg_type=msg_type,
                content_text=msg_text,
                raw_summary=msg_text[:300],
                needs_read_confirm=False,
                meta_json={
                    "history_backfill": True,
                    "is_history": True,
                    "auto_reply_allowed": False,
                    "capture_kind": "user_single_chat_backfill",
                    "real_device": not simulated,
                    "source_mode": source_mode,
                    "source_proof": source_proof,
                    "capture_consent_mode": consent_mode,
                    "verified_wechat_id": verified_wxid,
                    "observed_header_title": header_title,
                    "android_user_id": 0,
                    "clone_slot": "primary",
                    "wechat_clone_slot": sub.wechat_clone_slot or "primary",
                    "binding_version": cur_bv,
                    "stable_contact_id": eff_stable_id,
                    "stable_contact_id_verified": contact_verified,
                    "identity_confidence": eff_conf,
                    "section_time": sec_time,
                },
                occurred_at=now,
                update_customer_recency=False,
            )
            seq_list.append(int(ev.seq))
            if created:
                ingested += 1
                if not sample_text:
                    sample_text = msg_text[:120]
            else:
                deduped += 1

        wxid_hash = hashlib.sha256(verified_wxid.encode("utf-8")).hexdigest()[:12]
        record_audit_log(
            session,
            sub=sub,
            actor="device_user_backfill",
            device_id=device_id,
            customer_name=cname,
            incoming_text=sample_text,
            action_taken="chat_history_backfill",
            action_detail=(
                f"source_mode={source_mode}; consent={consent_mode}; wxid_hash={wxid_hash}; "
                f"ingested={ingested}; deduped={deduped}; skipped_outbound={skipped_outbound}"
            ),
            status="recorded_history_only",
        )
        await session.commit()

        return {
            "ok": True,
            "subscription_id": sub.id,
            "binding_version": cur_bv,
            "customer_name": cname,
            "source_mode": source_mode,
            "capture_consent_mode": consent_mode,
            "ingested_count": ingested,
            "deduplicated_count": deduped,
            "skipped_outbound_count": skipped_outbound,
            "seqs": seq_list,
            "latest_seq": int(sub.event_seq or 0),
            "history_only": True,
            "auto_reply_triggered": False,
        }


async def record_device_contact_verified_event(
    db,
    ws_hub,
    *,
    device_id: str,
    payload: dict[str, Any],
) -> dict[str, Any]:
    from app.core.security import constant_time_equals, hash_secret
    from app.db.models import WeChatCsOperatorPairing
    from app.services.wechat_operator_relay import get_operator_relay_config, serialize_operator_pairing

    def _ctv_reject(code: str, detail: str) -> dict[str, Any]:
        logger.warning("WECHAT_CONTACT_VERIFIED rejected device=%s error_code=%s", device_id, code)
        return {
            "ok": False,
            "error_code": code,
            "error_detail": detail,
        }

    clone_slot = str(payload.get("clone_slot") or payload.get("wechat_clone_slot") or "").strip().lower()
    raw_uid = payload.get("android_user_id")
    android_uid = int(raw_uid) if isinstance(raw_uid, (int, float)) or (isinstance(raw_uid, str) and raw_uid.strip().isdigit()) else 0
    is_clone = bool(payload.get("is_clone", False))
    if clone_slot != "primary" or android_uid > 0 or is_clone:
        return _ctv_reject("CLONE_SLOT_FORBIDDEN", "分身或非主用户槽位(u999)禁止提交联系人核验证据")

    role = str(payload.get("role") or "customer").strip().lower()
    if role not in ("customer", "manager", "operator"):
        return _ctv_reject("INVALID_CONTACT_ROLE", "不支持的核验角色")
    live_role = "operator" if role in ("manager", "operator") else "customer"

    source_proof = str(payload.get("source_proof") or "").strip()
    if source_proof not in CONTACT_PROFILE_PROOF_TO_LIVE_PROOF:
        return _ctv_reject(
            "INVALID_SOURCE_PROOF",
            "联系人核验必须来自主微信个人资料页实证 (a11y_contact_profile 或 media_projection_contact_profile)",
        )
    consent_ok, consent_code, consent_detail = validate_screen_consent_and_source_mode(
        payload,
        expected_ocr=(source_proof == "media_projection_contact_profile"),
        expected_source_mode=(
            "real_device_ocr" if source_proof == "media_projection_contact_profile" else "real_device_a11y"
        ),
        require_capture_consent_mode=(source_proof == "media_projection_contact_profile"),
    )
    if not consent_ok:
        return _ctv_reject(consent_code, consent_detail)

    if payload.get("stable_contact_id_verified") is not True:
        return _ctv_reject("STABLE_CONTACT_UNVERIFIED", "缺少 stable_contact_id_verified=true 实证标志")

    verified_wxid = str(payload.get("verified_wechat_id") or "").strip()
    if not verified_wxid:
        return _ctv_reject("WECHAT_PRIMARY_UNVERIFIED", "缺少主微信(u0)「我」页微信号核验凭证")

    display_name = str(payload.get("contact_display_name") or "").strip()
    if not display_name or display_name in ("微信", "WeChat") or re.search(r"[\(（]\d+[\)）]$", display_name):
        return _ctv_reject("INVALID_CONTACT_DISPLAY_NAME", "私聊联系人显示名无效或疑似群聊")

    pairing_code = str(payload.get("pairing_code") or "").strip().upper()
    stable_id = str(payload.get("stable_contact_id") or "").strip()
    if not is_valid_wechat_id(stable_id):
        return _ctv_reject("STABLE_CONTACT_EVIDENCE_MISSING", "缺少完整合法的联系人微信号（禁止使用遮挡号、昵称或空值）")
    if stable_id == verified_wxid:
        return _ctv_reject("CONTACT_IS_SELF_ACCOUNT", "对方微信号与客服自身微信号相同，禁止自核验")
    if pairing_code and stable_id.lower() == pairing_code.lower():
        return _ctv_reject("STABLE_CONTACT_EVIDENCE_INVALID", "严禁用配对码代替稳定联系人微信号")

    sess = ws_hub.get_session(device_id) if ws_hub is not None else None
    if sess is None or not sess.registered:
        return _ctv_reject("DEVICE_OFFLINE", "设备未通过已认证 WebSocket 在线注册，拒绝核验证据")

    async with db.session_factory() as session:
        dev_row = await session.get(Device, device_id)
        if is_simulated_device(dev_row, ws_hub, device_id):
            return _ctv_reject("SIMULATED_IDENTITY_FORBIDDEN", "模拟测试设备严禁升级为真机已核验身份 (verified_device)")

        sub, resolve_err, resolve_detail, clear_ws = await _resolve_device_primary_ingress_subscription(
            session,
            ws_hub=ws_hub,
            device_id=device_id,
            payload=payload,
            verified_wxid=verified_wxid,
            require_wechat_id_configured=True,
        )
        if resolve_err:
            if clear_ws and sub is not None and ws_hub is not None:
                ws_hub.clear_wechat_verifications(device_id, subscription_id=sub.id)
            return _ctv_reject(resolve_err, resolve_detail)
        assert sub is not None

        cur_bv = int(sub.binding_version or 1)
        cur_slot = sub.wechat_clone_slot or "primary"
        raw_dedupe = str(payload.get("dedupe_key") or "").strip()
        dedupe_key = (
            f"ctv:{sub.id}:v{cur_bv}:{raw_dedupe}"
            if raw_dedupe
            else f"ctv:{sub.id}:v{cur_bv}:{role}:{stable_id}:{pairing_code or display_name}"
        )
        existing_ev = (
            await session.execute(
                select(WeChatCsInboundEvent).where(
                    WeChatCsInboundEvent.subscription_id == sub.id,
                    WeChatCsInboundEvent.dedupe_key == dedupe_key,
                ).limit(1)
            )
        ).scalar_one_or_none()
        if existing_ev is not None:
            existing_meta = existing_ev.meta_json or {}
            if bool(existing_meta.get("is_history")) or bool(existing_meta.get("history_backfill")):
                return {
                    "ok": False,
                    "error_code": "HISTORY_PROMOTION_FORBIDDEN",
                    "error_detail": "历史补收记录禁止作为联系人核验凭证",
                }
            if str(existing_meta.get("source_proof") or "").strip() != source_proof:
                return {
                    "ok": False,
                    "error_code": "SOURCE_PROOF_MISMATCH",
                    "error_detail": "重复联系人核验请求的证据类型与原核验记录不一致，已拒绝",
                }
            ctv_rec = ws_hub.record_wechat_contact_verification(
                device_id,
                subscription_id=sub.id,
                binding_version=cur_bv,
                verified_wechat_id=verified_wxid,
                wechat_clone_slot=cur_slot,
                stable_contact_id=stable_id,
                contact_display_name=display_name,
                live_role=live_role,
                source_proof=source_proof,
                dedupe_key=dedupe_key,
                reuse_on_same_dedupe=True,
            )
            if ctv_rec is not None:
                _persist_permanent_verification_on_sub(
                    sub,
                    device_id=device_id,
                    binding_version=cur_bv,
                    verified_wechat_id=verified_wxid,
                    wechat_clone_slot=cur_slot,
                    ctv_rec=ctv_rec,
                )
                await session.commit()
            return {
                "ok": True,
                "deduplicated": True,
                "subscription_id": sub.id,
                "role": role,
                "live_role": live_role,
                "stable_contact_id": stable_id,
                "stable_contact_id_verified": True,
                "identity_confidence": "verified_device",
                "source_proof": source_proof,
                "wechat_clone_slot": cur_slot,
                "binding_version": cur_bv,
                "contact_verification_id": ctv_rec["contact_verification_id"] if ctv_rec else "",
                "contact_verification_expires_at": ctv_rec["expires_at"].isoformat() if (ctv_rec and ctv_rec.get("expires_at")) else None,
                "event": serialize_inbound_event(existing_ev),
            }
        now = utcnow()
        pairing_out: dict[str, Any] | None = None
        cust_id_for_ev = ""
        ev_customer_name = ""

        if live_role == "customer":
            cfg = get_operator_relay_config(sub)
            if cfg["enabled"] and cfg["binding_state"] == "bound" and cfg["operator_wechat_id"] == stable_id:
                return {
                    "ok": False,
                    "error_code": "OPERATOR_ROLE_CONFLICT",
                    "error_detail": "该微信号已绑定为当前客服的经理微信，不能作为客户核验",
                }
            collision = (
                await session.execute(
                    select(WeChatCsCustomer).where(
                        WeChatCsCustomer.subscription_id == sub.id,
                        WeChatCsCustomer.stable_contact_id == stable_id,
                        WeChatCsCustomer.customer_name != display_name,
                    ).limit(1)
                )
            ).scalar_one_or_none()
            if collision is not None:
                logger.warning("WECHAT_CONTACT_VERIFIED rejected device=%s error_code=STABLE_CONTACT_COLLISION", device_id)
                return {
                    "ok": False,
                    "error_code": "STABLE_CONTACT_COLLISION",
                    "error_detail": "该联系人微信号已绑定给其他客户档案，与当前显示名冲突，请先核对客户记录",
                }
            cust = await get_or_create_customer(
                session,
                sub=sub,
                customer_name=display_name,
                stable_contact_id=stable_id,
                verified_stable_contact=True,
            )
            cust.customer_name = display_name
            cust.stable_contact_id = stable_id
            cust.stable_contact_verified = True
            cust.stable_contact_binding_version = cur_bv
            cust.customer_key = f"wxid:{stable_id}"
            cust.updated_at = now
            cust_id_for_ev = cust.id
            ev_customer_name = cust.customer_name
        else:
            cfg = get_operator_relay_config(sub)
            if not cfg["enabled"]:
                return {
                    "ok": False,
                    "error_code": "OPERATOR_RELAY_DISABLED",
                    "error_detail": "人工微信中继功能默认关闭，禁止经理核验升级",
                }
            already_bound_verified = (
                cfg["binding_state"] == "bound"
                and cfg["identity_confidence"] == "verified_device"
                and bool(cfg["stable_contact_id_verified"])
            )
            if not pairing_code:
                if not already_bound_verified:
                    return {
                        "ok": False,
                        "error_code": "PAIRING_CODE_MISSING",
                        "error_detail": "经理配对核验必须在同一主微信私聊中核实有效一次性配对码",
                    }
                if cfg["operator_wechat_id"] != stable_id:
                    return {
                        "ok": False,
                        "error_code": "OPERATOR_IDENTITY_MISMATCH",
                        "error_detail": "设备实证微信号与当前已绑定经理微信号不一致",
                    }
            else:
                cand_rows = list(
                    (
                        await session.execute(
                            select(WeChatCsOperatorPairing)
                            .where(
                                WeChatCsOperatorPairing.subscription_id == sub.id,
                                WeChatCsOperatorPairing.status.in_(("pending", "blocked_unverified")),
                            )
                            .order_by(WeChatCsOperatorPairing.created_at.desc())
                        )
                    ).scalars().all()
                )
                code_digest = hash_secret(pairing_code)
                matched_pair: WeChatCsOperatorPairing | None = None
                for cand in cand_rows:
                    exp_at = _as_utc(cand.expires_at)
                    if exp_at is not None and exp_at < now:
                        cand.status = "expired"
                        cand.updated_at = now
                        continue
                    if constant_time_equals(cand.code_hash, code_digest):
                        matched_pair = cand
                        break
                if matched_pair is None:
                    await session.commit()
                    return {
                        "ok": False,
                        "error_code": "PAIRING_CODE_INVALID",
                        "error_detail": "一次性配对码无效或已过期",
                    }
                if int(matched_pair.binding_version or 1) != cur_bv:
                    return {
                        "ok": False,
                        "error_code": "BINDING_VERSION_CHANGED",
                        "error_detail": "绑定版本已变更，请重新签发经理配对码",
                    }
                if int(getattr(matched_pair, "relay_binding_version", 1) or 1) != int(cfg["relay_binding_version"]):
                    matched_pair.status = "invalidated"
                    matched_pair.updated_at = now
                    await session.commit()
                    return {
                        "ok": False,
                        "error_code": "RELAY_BINDING_MISMATCH",
                        "error_detail": "客户经理配置版本已变更，请重新签发经理配对码",
                    }
                if matched_pair.expected_operator_wechat_id and matched_pair.expected_operator_wechat_id != stable_id:
                    matched_pair.status = "blocked_unverified"
                    matched_pair.verification_gap = "实证微信号与预设经理微信号不匹配"
                    matched_pair.updated_at = now
                    await session.commit()
                    return {
                        "ok": False,
                        "error_code": "OPERATOR_IDENTITY_MISMATCH",
                        "error_detail": "设备实证微信号与管理员预设经理微信号不一致",
                    }
                matched_pair.observed_sender_name = display_name
                matched_pair.observed_sender_wechat_id = stable_id
                matched_pair.observed_stable_contact_key = stable_id
                matched_pair.observed_device_id = device_id
                matched_pair.observed_clone_slot = cur_slot
                matched_pair.observed_identity_confidence = "verified_device"
                matched_pair.status = "device_verified"
                matched_pair.verification_gap = ""
                matched_pair.verified_at = now
                matched_pair.updated_at = now
                pairing_out = serialize_operator_pairing(matched_pair)

        ev, created = await append_channel_event(
            session,
            sub=sub,
            event_type="contact_verified",
            customer_name=ev_customer_name,
            customer_id=cust_id_for_ev,
            is_group=False,
            source_msg_id=str(payload.get("verification_id") or ""),
            dedupe_key=dedupe_key,
            direction="system",
            msg_type="system",
            content_text=f"已完成主微信(u0){'经理' if live_role == 'operator' else '客户'}联系人微信号核验",
            needs_read_confirm=False,
            meta_json={
                "role": role,
                "live_role": live_role,
                "identity_confidence": "verified_device",
                "stable_contact_id_verified": True,
                "stable_contact_id": stable_id,
                "wechat_clone_slot": cur_slot,
                "binding_version": cur_bv,
                "verified_wechat_id": verified_wxid,
                "contact_display_name": display_name,
                "source_proof": source_proof,
                **(
                    {"capture_consent_mode": str(payload.get("capture_consent_mode") or "").strip()}
                    if source_proof == "media_projection_contact_profile"
                    else {}
                ),
                "android_user_id": 0,
                "real_device": True,
                **({"pairing_id": pairing_out["id"]} if pairing_out else {}),
            },
            occurred_at=now,
        )
        stable_hash = hashlib.sha256(stable_id.encode("utf-8")).hexdigest()[:12]
        record_audit_log(
            session,
            sub=sub,
            actor="device_contact_verify",
            device_id=device_id,
            customer_name=display_name,
            action_taken=f"contact_verified:{role}",
            action_detail=f"stable_contact_hash={stable_hash}; slot={cur_slot}; bv={cur_bv}; proof={source_proof}",
            status="verified_device",
        )
        ctv_rec = ws_hub.record_wechat_contact_verification(
            device_id,
            subscription_id=sub.id,
            binding_version=cur_bv,
            verified_wechat_id=verified_wxid,
            wechat_clone_slot=cur_slot,
            stable_contact_id=stable_id,
            contact_display_name=display_name,
            live_role=live_role,
            source_proof=source_proof,
            dedupe_key=dedupe_key,
            reuse_on_same_dedupe=False,
        )
        if ctv_rec is not None:
            _persist_permanent_verification_on_sub(
                sub,
                device_id=device_id,
                binding_version=cur_bv,
                verified_wechat_id=verified_wxid,
                wechat_clone_slot=cur_slot,
                ctv_rec=ctv_rec,
            )
            await session.commit()
        return {
            "ok": True,
            "deduplicated": not created,
            "subscription_id": sub.id,
            "role": role,
            "live_role": live_role,
            "stable_contact_id": stable_id,
            "stable_contact_id_verified": True,
            "identity_confidence": "verified_device",
            "source_proof": source_proof,
            "wechat_clone_slot": cur_slot,
            "binding_version": cur_bv,
            "contact_verification_id": ctv_rec["contact_verification_id"] if ctv_rec else "",
            "contact_verification_expires_at": ctv_rec["expires_at"].isoformat() if (ctv_rec and ctv_rec.get("expires_at")) else None,
            "event": serialize_inbound_event(ev),
            **({"pairing": pairing_out} if pairing_out else {}),
        }


def _live_chat_reject(error_code: str, error_detail: str, recovery_hint: str = "") -> dict[str, Any]:
    hint = recovery_hint or error_detail
    return {
        "ok": False,
        "accepted": False,
        "error_code": error_code,
        "error_detail": error_detail,
        "recovery_hint": hint,
    }


def _parse_utc_iso8601(raw: Any) -> datetime | None:
    if not isinstance(raw, str):
        return None
    s = raw.strip()
    if not s:
        return None
    if s.endswith("Z") or s.endswith("z"):
        s = s[:-1] + "+00:00"
    try:
        dt = datetime.fromisoformat(s)
    except ValueError:
        return None
    if dt.tzinfo is None:
        return None
    return dt.astimezone(timezone.utc)


def _format_live_operator_ack(
    res: dict[str, Any],
    *,
    sub_id: str,
    binding_version: int,
) -> dict[str, Any]:
    is_ok = bool(res.get("ok"))
    detail = str(res.get("detail") or res.get("response_text") or "").strip()
    out: dict[str, Any] = {
        "ok": is_ok,
        "accepted": is_ok,
        "deduplicated": bool(res.get("deduplicated", False)),
        "subscription_id": sub_id,
        "binding_version": binding_version,
        "role": "operator",
        "command_kind": str(res.get("command_kind") or ""),
        "status": str(res.get("status") or ""),
        "response_text": str(res.get("response_text") or ""),
    }
    for extra_k in ("handle", "command", "history", "cancelled_queued_count", "handle_code", "customer_id", "customer_name", "outbound"):
        if extra_k in res:
            out[extra_k] = res[extra_k]
    if not is_ok:
        err_c = str(res.get("error_code") or "OPERATOR_COMMAND_REJECTED")
        err_d = detail or "经理指令未受理，请检查短号、接管状态及账号绑定后重试"
        out["error_code"] = err_c
        out["error_detail"] = err_d
        out["recovery_hint"] = err_d
    return out


async def record_device_chat_live_event(
    db,
    ws_hub,
    *,
    device_id: str,
    payload: dict[str, Any],
    dispatcher=None,
    webhooks=None,
    ack_sender=None,
) -> dict[str, Any]:
    from sqlalchemy import and_, or_
    from app.services.wechat_operator_relay import (
        retry_customer_forward,
        get_operator_relay_config,
        handle_operator_message_event,
    )

    async def _finish_reject(code: str, detail: str, recovery_hint: str = "") -> dict[str, Any]:
        logger.warning("WECHAT_CHAT_LIVE rejected device=%s error_code=%s", device_id, code)
        res = _live_chat_reject(code, detail, recovery_hint)
        if ack_sender is not None:
            await ack_sender(res)
        return res

    sess = ws_hub.get_session(device_id) if (ws_hub is not None and device_id) else None
    if sess is None or not sess.registered:
        return await _finish_reject("DEVICE_OFFLINE", "设备未通过已认证 WebSocket 在线注册，请重连后重试")

    slot_val = str(payload.get("wechat_clone_slot") or "").strip().lower()
    alt_slot = str(payload.get("clone_slot") or "").strip().lower()
    raw_uid = payload.get("android_user_id")
    is_clone = bool(payload.get("is_clone", False))
    if slot_val != "primary" or (alt_slot and alt_slot != "primary") or type(raw_uid) is not int or raw_uid != 0 or is_clone:
        return await _finish_reject(
            "CLONE_SLOT_FORBIDDEN",
            "仅允许主微信(primary, android_user_id=0)上报实时消息，分身槽位已阻断",
            "请切换回系统主微信(u0)后重新核验并推送",
        )

    live_source_proof = str(payload.get("source_proof") or "").strip()
    if live_source_proof not in LIVE_PROOF_TO_SOURCE_MODE:
        return await _finish_reject(
            "INVALID_SOURCE_PROOF",
            "实时消息缺少有效聊天实证 (a11y_verified_live_chat 或 media_projection_verified_live_chat)",
            "请升级并使用已开启实时聊天核验能力的客户端通道",
        )
    live_source_mode = LIVE_PROOF_TO_SOURCE_MODE[live_source_proof]
    consent_ok, consent_code, consent_detail = validate_screen_consent_and_source_mode(
        payload,
        expected_ocr=(live_source_proof == "media_projection_verified_live_chat"),
        expected_source_mode=live_source_mode,
        require_capture_consent_mode=(live_source_proof == "media_projection_verified_live_chat"),
    )
    if not consent_ok:
        return await _finish_reject(consent_code, consent_detail)

    if str(payload.get("direction") or "").strip().lower() != "inbound":
        return await _finish_reject("INVALID_DIRECTION", "实时入口仅接受 direction=inbound 的入站消息")

    if payload.get("is_group") is not False:
        return await _finish_reject("GROUP_CHAT_FORBIDDEN", "实时入口仅支持已核实单聊，严禁群聊入站")

    if payload.get("stable_contact_id_verified") is not True or str(payload.get("identity_confidence") or "").strip() != "verified_device":
        return await _finish_reject(
            "STABLE_CONTACT_UNVERIFIED",
            "缺少已核实稳定联系人标志 (stable_contact_id_verified=true, identity_confidence=verified_device)",
            "请先进入对方微信资料页完成 WECHAT_CONTACT_VERIFIED 核验",
        )

    role = str(payload.get("role") or "").strip().lower()
    if role not in ("customer", "operator"):
        return await _finish_reject("INVALID_CONTACT_ROLE", "实时消息 role 必须为 customer 或 operator")

    verified_wxid = str(payload.get("verified_wechat_id") or "").strip()
    if not verified_wxid:
        return await _finish_reject("WECHAT_PRIMARY_UNVERIFIED", "缺少主微信核验账号 verified_wechat_id，请先核验「我」页面微信号")

    sub_id = str(payload.get("subscription_id") or "").strip()
    if not sub_id:
        return await _finish_reject("SUBSCRIPTION_ID_REQUIRED", "缺少 subscription_id，请先使用 WECHAT_CONTACT_VERIFIED 回执中的订阅号")

    raw_bv = payload.get("binding_version")
    if type(raw_bv) is not int or raw_bv <= 0:
        return await _finish_reject(
            "BINDING_VERSION_REQUIRED",
            "缺少有效 binding_version，禁止伪造版本号，请使用 WECHAT_CONTACT_VERIFIED 成功回执",
            "请先完成联系人核验并使用回执中的 binding_version",
        )

    stable_id = str(payload.get("stable_contact_id") or "").strip()
    if not is_valid_wechat_id(stable_id):
        return await _finish_reject("STABLE_CONTACT_EVIDENCE_MISSING", "缺少完整合法的 stable_contact_id 微信号")
    if stable_id == verified_wxid:
        return await _finish_reject("CONTACT_IS_SELF_ACCOUNT", "对方微信号与当前主微信号相同，拒绝处理")

    header_title = str(payload.get("observed_header_title") or "").strip()
    if not header_title or header_title in ("微信", "WeChat") or re.search(r"[\(（]\d+[\)）]$", header_title):
        return await _finish_reject("INVALID_CHAT_HEADER", "聊天顶部标题无效或疑似群聊，请确认当前处于单聊窗口")

    source_msg_id = str(payload.get("source_msg_id") or "").strip()
    raw_dedupe = str(payload.get("dedupe_key") or "").strip()
    content_text = str(payload.get("content_text") or "").strip()
    if not source_msg_id or not raw_dedupe or not content_text:
        return await _finish_reject("INVALID_LIVE_CHAT_PAYLOAD", "缺少 source_msg_id、dedupe_key 或 content_text")

    occurred_at = _parse_utc_iso8601(payload.get("occurred_at"))
    if occurred_at is None:
        return await _finish_reject("INVALID_OCCURRED_AT", "occurred_at 必须为带时区的 UTC ISO8601 时间字符串")

    ctv_id = str(payload.get("contact_verification_id") or "").strip()
    if not ctv_id:
        return await _finish_reject(
            "CONTACT_VERIFICATION_REQUIRED",
            "缺少 contact_verification_id，请先通过 WECHAT_CONTACT_VERIFIED 获取核验会话凭证",
        )

    cv = ws_hub.get_wechat_contact_verification(device_id, ctv_id, allow_superseded=True)
    if cv is None or cv.get("device_id") != device_id:
        return await _finish_reject(
            "CONTACT_VERIFICATION_INVALID",
            "联系人核验会话不存在或已失效，请进入对方资料页完成核验",
        )
    if cv.get("verified_wechat_id") != verified_wxid:
        ws_hub.clear_wechat_verifications(device_id, subscription_id=sub_id)
        return await _finish_reject(
            "IN_APP_ACCOUNT_SWITCHED",
            "检测到主微信账号已切换，原核验会话已清除，请重新核验主微信号与联系人",
        )
    if int(cv.get("binding_version") or 0) != raw_bv:
        return await _finish_reject(
            "BINDING_VERSION_MISMATCH",
            f"消息中的 binding_version (v{raw_bv}) 与当前联系人核验版本 (v{int(cv.get('binding_version') or 0)}) 不匹配，请使用 WECHAT_CONTACT_VERIFIED 回执版本号",
        )
    cv_source_proof = str(cv.get("source_proof") or "").strip()
    expected_live_proof = CONTACT_PROFILE_PROOF_TO_LIVE_PROOF.get(cv_source_proof, "")
    if not expected_live_proof or live_source_proof != expected_live_proof:
        return await _finish_reject(
            "SOURCE_PROOF_MISMATCH",
            "实时消息证据类型与当前联系人核验凭证不匹配，请使用同一证据类型重新核验",
        )
    if (
        cv.get("subscription_id") != sub_id
        or cv.get("wechat_clone_slot") != "primary"
        or cv.get("stable_contact_id") != stable_id
        or cv.get("contact_display_name") != header_title
        or cv.get("live_role") != role
    ):
        return await _finish_reject(
            "CONTACT_VERIFICATION_MISMATCH",
            "实时消息上下文与当前 contact_verification_id 绑定对象或角色不匹配，请重新核验当前私聊联系人",
        )

    live_ack_res: dict[str, Any] | None = None
    forward_event_id = None
    async with _live_chat_lock(sub_id, stable_id):
        async with db.session_factory() as session:
            dev_row = await session.get(Device, device_id)
            if is_simulated_device(dev_row, ws_hub, device_id):
                ws_hub.clear_wechat_verifications(device_id)
                return await _finish_reject("SIMULATED_IDENTITY_FORBIDDEN", "模拟测试设备禁止推送真机已核验实时消息")

            sub = await session.get(ServiceSubscription, sub_id)
            now = utcnow()
            exp = _as_utc(sub.expires_at) if sub is not None else None
            if (
                sub is None
                or sub.service_code != "wechat_cs"
                or sub.status != "active"
                or (exp is not None and exp < now)
                or (sub.channel_type or "device_wechat") != "device_wechat"
                or (sub.bound_device_id or "").strip() != device_id
                or (sub.wechat_clone_slot or "primary") != "primary"
            ):
                ws_hub.clear_wechat_verifications(device_id, subscription_id=sub_id)
                return await _finish_reject(
                    "DEVICE_SUBSCRIPTION_NOT_FOUND",
                    "当前绑定设备或订阅已变更或停用，核验会话已清除，请刷新状态后重试",
                )

            exp_wxid = (sub.wechat_id or "").strip()
            if not exp_wxid or exp_wxid != verified_wxid:
                if clear_persisted_permanent_verifications_on_sub(sub):
                    await session.commit()
                ws_hub.clear_wechat_verifications(device_id, subscription_id=sub.id)
                return await _finish_reject(
                    "IN_APP_ACCOUNT_SWITCHED",
                    "当前主微信号与订阅绑定主微信号不符，登录状态已重置，请重新核验",
                )

            cur_bv = int(sub.binding_version or 1)
            if cur_bv != raw_bv:
                ws_hub.clear_wechat_verifications(device_id, subscription_id=sub.id)
                return await _finish_reject(
                    "BINDING_VERSION_MISMATCH",
                    f"账号绑定版本已更新为 v{cur_bv}（消息为 v{raw_bv}），请重新核验联系人后再推送",
                )

            cfg = get_operator_relay_config(sub)
            if role == "customer":
                if cfg["enabled"] and cfg["binding_state"] == "bound" and cfg["operator_wechat_id"] == stable_id:
                    if clear_persisted_permanent_verifications_on_sub(sub, contact_verification_id=ctv_id):
                        await session.commit()
                    ws_hub.invalidate_wechat_contact_verification(device_id, ctv_id)
                    return await _finish_reject("OPERATOR_ROLE_CONFLICT", "当前联系人已绑定为经理微信号，不可按客户入站")

                try:
                    cust = await get_or_create_customer(
                        session,
                        sub=sub,
                        customer_name=header_title,
                        stable_contact_id=stable_id,
                        allow_create=False,
                    )
                except (AmbiguousCustomerError, CustomerIdentityConflictError, LookupError):
                    if clear_persisted_permanent_verifications_on_sub(sub, contact_verification_id=ctv_id):
                        await session.commit()
                    ws_hub.invalidate_wechat_contact_verification(device_id, ctv_id)
                    return await _finish_reject(
                        "STABLE_CONTACT_UNVERIFIED",
                        "当前客户核验记录不存在或名称已变更，请重新打开对方资料页完成核验",
                    )

                if (
                    not cust.stable_contact_verified
                    or (cust.stable_contact_id or "").strip() != stable_id
                    or int(cust.stable_contact_binding_version or 0) != cur_bv
                    or cust.customer_name != header_title
                ):
                    if clear_persisted_permanent_verifications_on_sub(sub, contact_verification_id=ctv_id):
                        await session.commit()
                    ws_hub.invalidate_wechat_contact_verification(device_id, ctv_id)
                    return await _finish_reject(
                        "STABLE_CONTACT_UNVERIFIED",
                        "客户稳定微信号核验已失效，请重新完成联系人资料页核验",
                    )

                scoped_dedupe = raw_dedupe if raw_dedupe.startswith(f"live:{sub.id}:") else f"live:{sub.id}:{raw_dedupe}"
                existing = (
                    await session.execute(
                        select(WeChatCsInboundEvent).where(
                            WeChatCsInboundEvent.subscription_id == sub.id,
                            or_(
                                WeChatCsInboundEvent.dedupe_key == scoped_dedupe,
                                and_(
                                    WeChatCsInboundEvent.event_type == "inbound_message",
                                    WeChatCsInboundEvent.customer_id == cust.id,
                                    WeChatCsInboundEvent.source_msg_id == source_msg_id,
                                ),
                            ),
                        ).limit(1)
                    )
                ).scalar_one_or_none()
                if existing is not None:
                    existing_meta = existing.meta_json or {}
                    if (
                        bool(existing_meta.get("is_history"))
                        or bool(existing_meta.get("history_backfill"))
                        or existing_meta.get("live_chat") is not True
                        or existing_meta.get("identity_confidence") != "verified_device"
                    ):
                        return await _finish_reject(
                            "HISTORY_PROMOTION_FORBIDDEN",
                            "历史补收或非实时消息严禁自动升格为已核实实时消息",
                        )
                    if str(existing_meta.get("source_proof") or "").strip() != live_source_proof:
                        return await _finish_reject(
                            "SOURCE_PROOF_MISMATCH",
                            "重复实时消息证据类型与原记录不匹配，已拒绝",
                        )
                    if existing.customer_id == cust.id and existing_meta.get("forward_status") == "pending":
                        forward_event_id = existing.id
                    ws_hub.refresh_wechat_login_verification(device_id, sub.id)
                    live_ack_res = {
                        "ok": True,
                        "accepted": True,
                        "deduplicated": True,
                        "subscription_id": sub.id,
                        "binding_version": cur_bv,
                        "role": "customer",
                        "customer_id": cust.id,
                        "customer_ref": f"stable:{stable_id}",
                        "source_proof": live_source_proof,
                        "collect_only": bool(existing_meta.get("collect_only", False)),
                        "auto_reply_allowed": bool(existing_meta.get("auto_reply_allowed", True)),
                        "draft_allowed": bool(
                            existing_meta.get("draft_allowed", bool(existing_meta.get("auto_reply_allowed", True)))
                        ),
                        "human_takeover": bool(existing_meta.get("human_takeover", False)),
                        "seq": int(existing.seq),
                        "event": serialize_inbound_event(existing),
                    }
                else:
                    is_takeover = bool(cust.human_takeover)
                    cur_takeover_ver = int(cust.takeover_version or 0)
                    cur_owner = (cust.assigned_owner or "").strip()
                    ev, created = await append_channel_event(
                        session,
                        sub=sub,
                        event_type="inbound_message",
                        customer_name=cust.customer_name,
                        customer_id=cust.id,
                        is_group=False,
                        source_msg_id=source_msg_id,
                        dedupe_key=scoped_dedupe,
                        direction="inbound",
                        msg_type=str(payload.get("msg_type") or "text").strip() or "text",
                        content_text=content_text,
                        raw_summary=content_text[:300],
                        needs_read_confirm=False,
                        meta_json={
                            "history_backfill": False,
                            "is_history": False,
                            "auto_reply_allowed": not is_takeover,
                            "collect_only": is_takeover,
                            "draft_allowed": not is_takeover,
                            "reply_allowed": not is_takeover,
                            "human_takeover": is_takeover,
                            "takeover_version": cur_takeover_ver,
                            "assigned_owner": cur_owner,
                            "live_chat": True,
                            "capture_kind": "verified_live_chat",
                            "real_device": True,
                            "source_mode": live_source_mode,
                            "source_proof": live_source_proof,
                            **(
                                {
                                    "capture_consent_mode": str(
                                        payload.get("capture_consent_mode") or ""
                                    ).strip()
                                }
                                if live_source_proof == "media_projection_verified_live_chat"
                                else {}
                            ),
                            "verified_wechat_id": verified_wxid,
                            "observed_header_title": header_title,
                            "android_user_id": 0,
                            "clone_slot": "primary",
                            "wechat_clone_slot": "primary",
                            "binding_version": cur_bv,
                            "stable_contact_id": stable_id,
                            "stable_contact_id_verified": True,
                            "identity_confidence": "verified_device",
                            "customer_ref": f"stable:{stable_id}",
                            "contact_verification_id": ctv_id,
                            "role": "customer",
                        },
                        occurred_at=occurred_at,
                    )
                    if created and is_takeover:
                        record_audit_log(
                            session,
                            sub=sub,
                            actor="device_live_chat",
                            device_id=device_id,
                            customer_name=cust.customer_name,
                            incoming_text=content_text,
                            reply_text="",
                            matched_rule_name="人工接管静默(只采不回)",
                            action_taken="collect_only",
                            action_detail="客户处于人工接管期间，实时消息已留痕采集(collect_only=true, auto_reply_allowed=false)，禁止自动草稿或回复",
                            status="skipped_takeover",
                        )
                    if (
                        created
                        and is_takeover
                        and cfg["enabled"]
                        and cfg["binding_state"] == "bound"
                        and cfg["operator_id"]
                    ):
                        from app.services.wechat_operator_relay import find_active_relay_handle_for_customer

                        active_handle = await find_active_relay_handle_for_customer(
                            session, sub=sub, customer_id=cust.id
                        )
                        expected_owner = f"human:{cfg['operator_id']}"
                        if (
                            active_handle is not None
                            and active_handle.operator_id == cfg["operator_id"]
                            and cur_owner == expected_owner
                            and int(active_handle.takeover_version or 0) == cur_takeover_ver
                        ):
                            # Commit the retry intent before acknowledging the phone.
                            ev.meta_json = {
                                **ev.meta_json, "forward_status": "pending",
                                "forward_handle": active_handle.handle_code,
                                "forward_relay_version": active_handle.relay_binding_version,
                            }
                            forward_event_id = ev.id
                    sub.last_notification_at = now
                    await session.commit()
                    ws_hub.refresh_wechat_login_verification(device_id, sub.id)
                    ev_meta = ev.meta_json or {}
                    live_ack_res = {
                        "ok": True,
                        "accepted": True,
                        "deduplicated": not created,
                        "subscription_id": sub.id,
                        "binding_version": cur_bv,
                        "role": "customer",
                        "customer_id": cust.id,
                        "customer_ref": f"stable:{stable_id}",
                        "source_proof": live_source_proof,
                        "collect_only": bool(ev_meta.get("collect_only", is_takeover)),
                        "auto_reply_allowed": bool(ev_meta.get("auto_reply_allowed", not is_takeover)),
                        "draft_allowed": bool(ev_meta.get("draft_allowed", not is_takeover)),
                        "human_takeover": bool(ev_meta.get("human_takeover", is_takeover)),
                        "seq": int(ev.seq),
                        "event": serialize_inbound_event(ev),
                    }
            else:
                if (
                    not cfg["enabled"]
                    or cfg["binding_state"] != "bound"
                    or cfg["identity_confidence"] != "verified_device"
                    or not cfg["stable_contact_id_verified"]
                    or cfg["operator_wechat_id"] != stable_id
                ):
                    ws_hub.invalidate_wechat_contact_verification(device_id, ctv_id)
                    return await _finish_reject(
                        "OPERATOR_IDENTITY_UNVERIFIED",
                        "当前经理微信绑定已失效或不匹配，请重新配对核验后再发送指令",
                    )

    if live_ack_res is not None:
        if ack_sender is not None:
            await ack_sender(live_ack_res)
        if forward_event_id:
            await retry_customer_forward(db, ws_hub, forward_event_id)
        return live_ack_res

    op_acked = False

    async def _op_ack_cb(pre_res: dict[str, Any]) -> None:
        nonlocal op_acked
        if ack_sender is not None and not op_acked:
            op_acked = True
            await ack_sender(_format_live_operator_ack(pre_res, sub_id=sub_id, binding_version=raw_bv))

    op_dedupe = raw_dedupe if raw_dedupe.startswith(f"liveop:{sub_id}:") else f"liveop:{sub_id}:{raw_dedupe}"
    op_res = await handle_operator_message_event(
        db,
        ws_hub,
        sub_id=sub_id,
        text=content_text,
        sender_display_name=header_title,
        sender_wechat_id=stable_id,
        device_id=device_id,
        clone_slot="primary",
        source_msg_id=source_msg_id,
        dedupe_key=op_dedupe,
        stable_contact_id=stable_id,
        stable_contact_id_verified=True,
        identity_confidence="verified_device",
        from_authenticated_device_ws=True,
        is_self_echo=bool(payload.get("is_self_echo", False)),
        is_quote_reply=bool(payload.get("is_quote_reply", False)),
        quoted_msg_id=str(payload.get("quoted_msg_id") or ""),
        quoted_sender_account=str(payload.get("quoted_sender_account") or ""),
        expected_sticky_handle_code=str(payload.get("expected_sticky_handle_code") or "").strip(),
        deliver_receipt_to_device=bool(payload.get("deliver_receipt_to_device", True)),
        dispatcher=dispatcher,
        webhooks=webhooks,
        ack_callback=_op_ack_cb,
    )
    ws_hub.refresh_wechat_login_verification(device_id, sub_id)
    final_ack = _format_live_operator_ack(op_res, sub_id=sub_id, binding_version=raw_bv)
    if ack_sender is not None and not op_acked:
        op_acked = True
        await ack_sender(final_ack)
    return final_ack
