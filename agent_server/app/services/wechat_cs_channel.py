from __future__ import annotations

import asyncio
import hashlib
import logging
from datetime import datetime, timezone
from typing import Any

from sqlalchemy import select, update
from sqlalchemy.ext.asyncio import AsyncSession

from app.db.models import (
    Device,
    ServiceSubscription,
    WeChatCsCustomer,
    WeChatCsInboundEvent,
    WeChatCsOutboundMessage,
    utcnow,
)
from app.gateway.ws_hub import RpcCallError
from app.services.wechat_cs_engine import (
    compute_message_hash,
    dispatch_escalation_notifications,
    get_or_create_customer,
    record_audit_log,
    set_customer_takeover,
)
from app.services.wechat_ui_locator import (
    device_exec_lock,
    find_chat_input_and_send,
    find_dual_app_choice,
    find_search_button,
    find_search_input,
    find_search_result_matches,
    find_unread_candidates_from_a11y,
    unwrap_observation,
    verify_chat_title,
    verify_message_displayed_in_chat,
)

logger = logging.getLogger("agent_server.wechat_cs_channel")

WECHAT_PACKAGE = "com.tencent.mm"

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


def _as_utc(dt: datetime | None) -> datetime | None:
    if dt is None:
        return None
    if dt.tzinfo is None:
        return dt.replace(tzinfo=timezone.utc)
    return dt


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
        "meta": ev.meta_json or {},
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
        "retry_allowed": msg.status == "failed" and msg.error_code not in ("TITLE_MISSING", "AMBIGUOUS_CUSTOMER", "IDENTITY_UNKNOWN"),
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
) -> tuple[WeChatCsInboundEvent, bool]:
    """
    Persists a per-account channel event with monotonic `seq` and optional `dedupe_key` idempotency.
    Returns (event_row, created_bool).
    """
    clean_dedupe = (dedupe_key or "").strip()
    if clean_dedupe:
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
    if cname:
        cust = await get_or_create_customer(session, sub=sub, customer_name=cname, is_group=is_group)
        eff_cust_id = cust.id

    next_seq = int(sub.event_seq or 0) + 1
    sub.event_seq = next_seq
    occ = _as_utc(occurred_at) or utcnow()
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
        needs_read_confirm=bool(needs_read_confirm),
        reconcile_warning=reconcile_warning,
        meta_json=meta_json or {},
        occurred_at=occ,
    )
    session.add(ev)

    if cust is not None and direction == "inbound" and event_type in ("inbound_message", "unread_detected"):
        cust.last_inbound_seq = next_seq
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
    customer_name: str,
    new_status: str = "cancelled_takeover",
    error_code: str = "HUMAN_TAKEOVER",
    error_detail: str = "人工接管已取消待发 AI 回复",
) -> int:
    res = await session.execute(
        select(WeChatCsOutboundMessage).where(
            WeChatCsOutboundMessage.subscription_id == subscription_id,
            WeChatCsOutboundMessage.customer_name == customer_name,
            WeChatCsOutboundMessage.status == "queued",
        )
    )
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


async def apply_customer_takeover_or_release(
    session: AsyncSession,
    *,
    sub: ServiceSubscription,
    customer_name: str,
    enabled: bool,
    reason: str = "",
    operator: str = "human",
    actor: str = "human_operator",
    is_group: bool = False,
) -> tuple[WeChatCsCustomer, int, WeChatCsInboundEvent]:
    cust = await get_or_create_customer(session, sub=sub, customer_name=customer_name, is_group=is_group)
    eff_owner = f"human:{operator}" if enabled else ("external_agent" if sub.mode == "external_mcp" else "ai")
    set_customer_takeover(
        cust,
        enabled=enabled,
        reason=reason or ("人工接管会话" if enabled else ""),
        owner=eff_owner,
    )
    cancelled_cnt = 0
    if enabled:
        cancelled_cnt = await cancel_pending_outbound_for_customer(
            session,
            subscription_id=sub.id,
            customer_name=cust.customer_name,
        )

    ev, _ = await append_channel_event(
        session,
        sub=sub,
        event_type="takeover_changed",
        customer_name=cust.customer_name,
        customer_id=cust.id,
        is_group=bool(cust.is_group),
        direction="system",
        content_text=reason if enabled else "已释放人工接管",
        meta_json={
            "human_takeover": bool(enabled),
            "takeover_version": int(cust.takeover_version or 0),
            "assigned_owner": cust.assigned_owner,
            "operator": operator,
            "cancelled_queued_count": cancelled_cnt,
        },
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


async def record_device_notification_event(
    db,
    *,
    device_id: str,
    pkg: str,
    title: str,
    text: str,
    ts_ms: int = 0,
    payload: dict[str, Any] | None = None,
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
    hint_slot = str(raw_payload.get("clone_slot") or raw_payload.get("wechat_clone_slot") or "").strip()
    wake_sub_ids: list[str] = []

    async with db.session_factory() as session:
        subs = list(
            (
                await session.execute(
                    select(ServiceSubscription).where(
                        ServiceSubscription.service_code == "wechat_cs",
                        ServiceSubscription.status == "active",
                        ServiceSubscription.bound_device_id == device_id,
                    )
                )
            ).scalars().all()
        )
        if not subs:
            return []

        matched_subs = [s for s in subs if not hint_slot or s.wechat_clone_slot == hint_slot]
        ambiguous_multi = len(subs) > 1 and not hint_slot

        now = utcnow()
        occ = datetime.fromtimestamp(ts_ms / 1000.0, tz=timezone.utc) if ts_ms and ts_ms > 1_000_000_000_000 else now
        digest = hashlib.sha256(f"{title.strip()}|{text.strip()}".encode("utf-8")).hexdigest()[:16]
        operator_diverts: list[dict[str, Any]] = []

        from app.services.wechat_operator_relay import is_operator_private_chat

        for sub in matched_subs:
            sender_wxid = str(raw_payload.get("sender_wechat_id") or "").strip()
            clean_title = title.strip()
            if is_operator_private_chat(sub, sender_name=clean_title, sender_wechat_id=sender_wxid):
                # Divert internal operator private-chat lane away from customer queue, LLM, and patrol wake-up!
                if not ambiguous_multi:
                    operator_diverts.append(
                        {
                            "sub_id": sub.id,
                            "text": str(raw_payload.get("full_text") or text or "").strip(),
                            "sender_display_name": clean_title,
                            "sender_wechat_id": sender_wxid,
                            "device_id": device_id,
                            "clone_slot": hint_slot,
                            "source_msg_id": str(raw_payload.get("source_msg_id") or ""),
                            "identity_confidence": str(raw_payload.get("identity_confidence") or "unverified"),
                            "is_self_echo": bool(raw_payload.get("is_self_echo", False)),
                            "is_quote_reply": bool(raw_payload.get("is_quote_reply", False)),
                            "quoted_msg_id": str(raw_payload.get("quoted_msg_id") or ""),
                            "quoted_sender_account": str(raw_payload.get("quoted_sender_account") or ""),
                        }
                    )
                continue

            sub.last_notification_at = now
            if ambiguous_multi:
                sub.needs_unread_reconcile = True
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
                meta_json={"pkg": clean_pkg or WECHAT_PACKAGE, "title": clean_title, "ts_ms": ts_ms},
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
                await handle_operator_message_event(db, None, **divert)
            except Exception:
                logger.warning("Failed to handle diverted operator relay notification for sub %s", divert["sub_id"])
    return wake_sub_ids


async def record_device_connection_change(
    db,
    *,
    device_id: str,
    connected: bool,
) -> None:
    """Persists device offline / reconnect events and marks subscriptions for unread reconciliation."""
    async with db.session_factory() as session:
        subs = list(
            (
                await session.execute(
                    select(ServiceSubscription).where(
                        ServiceSubscription.service_code == "wechat_cs",
                        ServiceSubscription.status == "active",
                        ServiceSubscription.bound_device_id == device_id,
                    )
                )
            ).scalars().all()
        )
        if not subs:
            return

        now = utcnow()
        for sub in subs:
            sub.needs_unread_reconcile = True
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


async def open_wechat_and_handle_clone(ws_hub, dev_id: str, clone_slot: str) -> dict[str, Any]:
    """Opens WeChat on the bound device via `call_rpc`, checks action result, and unwraps `observation`."""
    open_res = await ws_hub.call_rpc(
        dev_id,
        "action.exec",
        {"action": {"type": "open_app", "package": WECHAT_PACKAGE}, "executor": "auto", "fallback": "esp32", "humanize": "stealth"},
    )
    _assert_action_ok(open_res, "open_app")
    await asyncio.sleep(0.9)
    snap_raw = await ws_hub.call_rpc(
        dev_id,
        "observe.snapshot",
        {"include_tree": True, "include_screenshot": False, "som_overlay": False, "max_nodes": 100},
    )
    obs = unwrap_observation(snap_raw)
    obs_dict = obs if isinstance(obs, dict) else {}
    dual_tap = find_dual_app_choice(obs_dict, clone_slot=clone_slot)
    if dual_tap is not None:
        tap_res = await ws_hub.call_rpc(
            dev_id,
            "action.exec",
            {"action": {"type": "tap", "x": dual_tap[0], "y": dual_tap[1]}, "executor": "auto", "fallback": "esp32", "humanize": "stealth"},
        )
        _assert_action_ok(tap_res, "select_dual_app")
        await asyncio.sleep(1.0)
        snap_raw = await ws_hub.call_rpc(
            dev_id,
            "observe.snapshot",
            {"include_tree": True, "include_screenshot": False, "som_overlay": False, "max_nodes": 100},
        )
        obs = unwrap_observation(snap_raw)
        obs_dict = obs if isinstance(obs, dict) else {}
    return obs_dict


async def smart_open_customer_chat(
    ws_hub,
    dev_id: str,
    clone_slot: str,
    customer_name: str,
) -> tuple[bool, str, str, dict[str, Any]]:
    """
    Deterministically opens customer chat and guards against missing results,
    duplicate/ambiguous names, missing title, and title mismatches.
    Returns (ok, error_code, error_reason, unwrapped_chat_obs).
    """
    home_obs = await open_wechat_and_handle_clone(ws_hub, dev_id, clone_slot)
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
    set_res = await ws_hub.call_rpc(
        dev_id,
        "action.exec",
        {
            "action": {"type": "set_text", "x": ix, "y": iy, "text": customer_name, "clear_first": True, "submit": False},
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

    tap_row = await ws_hub.call_rpc(
        dev_id,
        "action.exec",
        {"action": {"type": "tap", "x": row[0], "y": row[1]}, "executor": "auto", "fallback": "esp32", "humanize": "stealth"},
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
    verified, detected_title = verify_chat_title(chat_obs_dict, customer_name)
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
    return True, "", "", chat_obs_dict


async def _escalate_safety_pause(
    db,
    *,
    sub_id: str,
    customer_name: str,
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
        cust = await get_or_create_customer(session, sub=sub, customer_name=customer_name)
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
            customer_name=customer_name,
            customer_id=cust.id,
            direction="system",
            content_text=reason,
            meta_json={"error_code": error_code, "human_takeover": True, "takeover_version": cust.takeover_version},
        )
        record_audit_log(
            session,
            sub=sub,
            actor=actor,
            customer_name=customer_name,
            incoming_text=incoming_text,
            matched_rule_name=error_code,
            action_taken="safety_pause_escalate",
            action_detail=reason,
            status="escalated",
        )
        await session.commit()


async def execute_idempotent_outbound_send(
    db,
    ws_hub,
    *,
    sub: ServiceSubscription,
    customer_name: str,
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
    reply = (reply_text or "").strip()
    req_id = (client_request_id or "").strip()
    if not cname or not reply or not req_id:
        return {
            "ok": False,
            "idempotent_replay": False,
            "error_code": "INVALID_PARAMS",
            "error_detail": "customer_name, reply_text and client_request_id are required",
            "outbound": None,
        }

    # 1. Idempotency check + pre-send DB validation
    async with db.session_factory() as session:
        existing = (
            await session.execute(
                select(WeChatCsOutboundMessage).where(
                    WeChatCsOutboundMessage.subscription_id == sub.id,
                    WeChatCsOutboundMessage.client_request_id == req_id,
                ).limit(1)
            )
        ).scalar_one_or_none()
        if existing is not None:
            return {
                "ok": existing.status in ("accepted", "ui_displayed"),
                "idempotent_replay": True,
                "error_code": existing.error_code or "",
                "error_detail": existing.error_detail or "",
                "outbound": serialize_outbound_message(existing),
            }

        db_sub = await session.get(ServiceSubscription, sub.id)
        if db_sub is None:
            return {
                "ok": False,
                "idempotent_replay": False,
                "error_code": "SUBSCRIPTION_NOT_FOUND",
                "error_detail": "客服订阅不存在",
                "outbound": None,
            }

        cust = await get_or_create_customer(session, sub=db_sub, customer_name=cname)
        cur_binding_ver = int(db_sub.binding_version or 1)
        cur_takeover_ver = int(cust.takeover_version or 0)
        cur_inbound_seq = int(cust.last_inbound_seq or 0)

        def _make_rejected_row(status: str, err_code: str, err_detail: str) -> WeChatCsOutboundMessage:
            now = utcnow()
            row = WeChatCsOutboundMessage(
                subscription_id=db_sub.id,
                user_id=db_sub.user_id,
                client_request_id=req_id,
                customer_id=cust.id,
                customer_name=cname,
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
                verification_json={"pre_send_ok": False, "reason": err_code},
                completed_at=now,
            )
            session.add(row)
            record_audit_log(
                session,
                sub=db_sub,
                actor=actor,
                customer_name=cname,
                incoming_text=incoming_text,
                reply_text=reply,
                matched_rule_name=matched_rule_name,
                action_taken="send_rejected",
                action_detail=err_detail,
                status="skipped_takeover" if status == "cancelled_takeover" else ("cancelled_stale" if status == "cancelled_stale" else "failed"),
                client_request_id=req_id,
            )
            return row

        # Pre-send Guard 1: Account & Device validation
        valid_dev, dev_err_code, dev_err_msg = await validate_bound_device_for_sub(
            session, ws_hub, db_sub, require_identity=True
        )
        if not valid_dev:
            row = _make_rejected_row("failed", dev_err_code, dev_err_msg)
            await session.commit()
            return {
                "ok": False,
                "idempotent_replay": False,
                "error_code": dev_err_code,
                "error_detail": dev_err_msg,
                "outbound": serialize_outbound_message(row),
            }

        # Pre-send Guard 2: Binding version check
        if expected_binding_version is not None and int(expected_binding_version) != cur_binding_ver:
            msg = f"绑定版本已变化（请求 v{expected_binding_version} != 当前 v{cur_binding_ver}），发送任务已失效"
            row = _make_rejected_row("cancelled_stale", "BINDING_VERSION_MISMATCH", msg)
            await session.commit()
            return {
                "ok": False,
                "idempotent_replay": False,
                "error_code": "BINDING_VERSION_MISMATCH",
                "error_detail": msg,
                "outbound": serialize_outbound_message(row),
            }

        # Pre-send Guard 3: Human takeover & version check
        # Ordinary AI / external agents are ALWAYS blocked during human takeover!
        # Only explicit, verified `human_operator_relay` calls may send body-only replies
        # without ever temporarily releasing `cust.human_takeover`.
        if relay_authorization is not None:
            if actor != "human_operator_relay":
                msg = "仅受授权的人工微信中继路径可携带接管中继凭据发送"
                row = _make_rejected_row("cancelled_takeover", "RELAY_ACTOR_FORBIDDEN", msg)
                await session.commit()
                return {
                    "ok": False,
                    "idempotent_replay": False,
                    "error_code": "RELAY_ACTOR_FORBIDDEN",
                    "error_detail": msg,
                    "outbound": serialize_outbound_message(row),
                }
            from app.services.wechat_operator_relay import verify_operator_relay_send_guard

            r_ok, r_code, r_msg, _ = await verify_operator_relay_send_guard(
                session, sub=db_sub, cust=cust, relay_auth=relay_authorization
            )
            if not r_ok:
                rej_status = "cancelled_stale" if r_code in ("STALE_HANDLE", "BINDING_VERSION_MISMATCH", "RELAY_BINDING_MISMATCH", "TAKEOVER_VERSION_MISMATCH", "NOT_IN_TAKEOVER") else "cancelled_takeover"
                row = _make_rejected_row(rej_status, r_code, r_msg)
                await session.commit()
                return {
                    "ok": False,
                    "idempotent_replay": False,
                    "error_code": r_code,
                    "error_detail": r_msg,
                    "outbound": serialize_outbound_message(row),
                }
        elif cust.human_takeover:
            msg = f"客户「{cname}」处于人工接管静默期（{cust.takeover_reason or '人工跟进中'}），已取消发送"
            row = _make_rejected_row("cancelled_takeover", "HUMAN_TAKEOVER", msg)
            await session.commit()
            return {
                "ok": False,
                "idempotent_replay": False,
                "error_code": "HUMAN_TAKEOVER",
                "error_detail": msg,
                "outbound": serialize_outbound_message(row),
            }
        if expected_takeover_version is not None and int(expected_takeover_version) != cur_takeover_ver:
            msg = f"会话接管版本已变更（请求 v{expected_takeover_version} != 当前 v{cur_takeover_ver}），请刷新后重试"
            row = _make_rejected_row("cancelled_takeover", "TAKEOVER_VERSION_MISMATCH", msg)
            await session.commit()
            return {
                "ok": False,
                "idempotent_replay": False,
                "error_code": "TAKEOVER_VERSION_MISMATCH",
                "error_detail": msg,
                "outbound": serialize_outbound_message(row),
            }

        # Pre-send Guard 4: Stale draft check against newer inbound message
        if expected_last_inbound_seq is not None and cur_inbound_seq > int(expected_last_inbound_seq):
            msg = f"客户发来了更新的消息（最新 seq={cur_inbound_seq} > 预期 {expected_last_inbound_seq}），原回复草稿已失效"
            row = _make_rejected_row("cancelled_stale", "STALE_DRAFT_NEW_INBOUND", msg)
            await session.commit()
            return {
                "ok": False,
                "idempotent_replay": False,
                "error_code": "STALE_DRAFT_NEW_INBOUND",
                "error_detail": msg,
                "outbound": serialize_outbound_message(row),
            }

        # Passed pre-send validation -> persist `accepted` state before touching device
        dev_id = db_sub.bound_device_id
        clone_slot = db_sub.wechat_clone_slot or "primary"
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
            expected_last_inbound_seq=expected_last_inbound_seq,
            reply_text=reply,
            matched_rule_name=matched_rule_name,
            actor=actor,
            status="accepted",
            delivery_confidence="accepted_only",
            verification_json={
                "pre_send_checks": {
                    "binding_version": cur_binding_ver,
                    "takeover_version": cur_takeover_ver,
                    "device_id": dev_id,
                    "clone_slot": clone_slot,
                }
            },
        )
        session.add(outbound)
        await session.commit()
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
    final_status = "failed"
    final_conf = "failed"
    err_code = ""
    err_detail = ""
    verification: dict[str, Any] = {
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

    try:
        async with device_exec_lock.serial_hold(dev_id, f"send:{sub.id}:{req_id}"):
            ok_open, open_code, open_reason, chat_obs = await smart_open_customer_chat(
                ws_hub, dev_id, clone_slot, cname
            )
            if not ok_open:
                err_code = open_code
                err_detail = open_reason
                verification["chat_title_verified"] = False
                if open_code in ("AMBIGUOUS_CUSTOMER", "TITLE_MISSING", "TITLE_MISMATCH"):
                    safety_pause_needed = True
            else:
                verification["chat_title_verified"] = True
                # Final pre-tap re-check in DB before typing/tapping Send!
                async with db.session_factory() as session:
                    fresh_sub = await session.get(ServiceSubscription, sub.id)
                    fresh_cust = await get_or_create_customer(session, sub=fresh_sub or sub, customer_name=cname)
                    pre_tap_ok = True
                    if fresh_sub is None or int(fresh_sub.binding_version or 1) != cur_binding_ver:
                        pre_tap_ok = False
                        final_status = "cancelled_stale"
                        err_code = "BINDING_VERSION_MISMATCH"
                        err_detail = "执行发送前检测到账号绑定版本已变更，已中止发送"
                    elif relay_authorization is not None:
                        from app.services.wechat_operator_relay import verify_operator_relay_send_guard

                        r_ok, r_code, r_msg, _ = await verify_operator_relay_send_guard(
                            session, sub=fresh_sub, cust=fresh_cust, relay_auth=relay_authorization
                        )
                        if not r_ok:
                            pre_tap_ok = False
                            final_status = "cancelled_stale" if r_code in ("STALE_HANDLE", "BINDING_VERSION_MISMATCH", "RELAY_BINDING_MISMATCH", "TAKEOVER_VERSION_MISMATCH", "NOT_IN_TAKEOVER") else "cancelled_takeover"
                            err_code = r_code
                            err_detail = r_msg
                    elif fresh_cust.human_takeover or int(fresh_cust.takeover_version or 0) != cur_takeover_ver:
                        pre_tap_ok = False
                        final_status = "cancelled_takeover"
                        err_code = "HUMAN_TAKEOVER"
                        err_detail = "执行发送前检测到人工已接管，已中止发送"
                    if pre_tap_ok and expected_last_inbound_seq is not None and int(fresh_cust.last_inbound_seq or 0) > int(expected_last_inbound_seq):
                        pre_tap_ok = False
                        final_status = "cancelled_stale"
                        err_code = "STALE_DRAFT_NEW_INBOUND"
                        err_detail = "执行发送前检测到客户发来新消息，已中止发送"
                    if pre_tap_ok:
                        input_pos, send_pos = find_chat_input_and_send(chat_obs)
                        set_res = await ws_hub.call_rpc(
                            dev_id,
                            "action.exec",
                            {
                                "action": {
                                    "type": "set_text",
                                    "x": input_pos[0],
                                    "y": input_pos[1],
                                    "text": reply,
                                    "clear_first": False,
                                    "submit": False,
                                },
                                "executor": "auto",
                                "fallback": "esp32",
                                "humanize": "stealth",
                            },
                        )
                        _assert_action_ok(set_res, "chat_set_text")
                        verification["input_ok"] = True
                        await asyncio.sleep(0.4)

                        tap_sent = True
                        try:
                            tap_res = await ws_hub.call_rpc(
                                dev_id,
                                "action.exec",
                                {
                                    "action": {"type": "tap", "x": send_pos[0], "y": send_pos[1]},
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
                        else:
                            if tap_res.get("ok") is not True:
                                final_status = "failed"
                                final_conf = "failed"
                                err_code = str(tap_res.get("error_code") or "SEND_TAP_FAILED")
                                err_detail = str(tap_res.get("detail") or "点击发送按钮失败")
                                verification["tap_send_ok"] = False
                            else:
                                verification["tap_send_ok"] = True
                                post_obs = unwrap_observation(tap_res)
                                if not isinstance(post_obs, dict) or not (post_obs.get("nodes") or []):
                                    try:
                                        snap_after = await ws_hub.call_rpc(
                                            dev_id,
                                            "observe.snapshot",
                                            {"include_tree": True, "include_screenshot": False, "som_overlay": False, "max_nodes": 120},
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
                                else:
                                    final_status = "accepted"
                                    final_conf = "accepted_only"
    except RuntimeError as exc:
        msg = str(exc)
        if msg.startswith("DEVICE_BUSY:"):
            err_code = "DEVICE_BUSY"
            err_detail = f"设备 {dev_id} 当前正被占用，请稍后重试"
        elif ":" in msg:
            err_code, err_detail = msg.split(":", 1)
            err_detail = err_detail.strip()
        else:
            err_code = "DEVICE_EXEC_ERROR"
            err_detail = msg
        if tap_sent and final_status not in ("ui_displayed", "failed"):
            final_status = "unknown"
            final_conf = "unknown"
            err_code = "SEND_RESULT_UNKNOWN"
    except RpcCallError as exc:
        if tap_sent:
            final_status = "unknown"
            final_conf = "unknown"
            err_code = "SEND_RESULT_UNKNOWN"
            err_detail = f"发送阶段连接异常({exc})，结果未知，禁止盲目重发"
        else:
            final_status = "failed"
            final_conf = "failed"
            err_code = "DEVICE_RPC_ERROR"
            err_detail = str(exc)
    except Exception as exc:
        if tap_sent:
            final_status = "unknown"
            final_conf = "unknown"
            err_code = "SEND_RESULT_UNKNOWN"
            err_detail = f"发送阶段异常({exc})，结果未知，禁止盲目重发"
        else:
            final_status = "failed"
            final_conf = "failed"
            err_code = "INTERNAL_SEND_ERROR"
            err_detail = str(exc)

    if safety_pause_needed:
        await _escalate_safety_pause(
            db,
            sub_id=sub.id,
            customer_name=cname,
            incoming_text=incoming_text,
            error_code=err_code,
            reason=err_detail,
            actor=actor,
            webhooks=webhooks,
        )

    # 4. Persist final outbound record, customer stats (only on ui_displayed), outbound event & audit log
    async with db.session_factory() as session:
        row = await session.get(WeChatCsOutboundMessage, outbound_id)
        db_sub = await session.get(ServiceSubscription, sub.id)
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
            cust = await get_or_create_customer(session, sub=db_sub, customer_name=cname)
            if final_status == "ui_displayed":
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
                action_taken="reply_text",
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
                customer_id=cust.id,
                direction="outbound",
                content_text=reply if final_status == "ui_displayed" else "",
                meta_json={
                    "outbound_id": outbound_id,
                    "client_request_id": req_id,
                    "status": final_status,
                    "delivery_confidence": final_conf,
                    "error_code": err_code,
                },
            )
        await session.commit()
        serialized = serialize_outbound_message(row) if row is not None else None

    return {
        "ok": final_status in ("ui_displayed", "accepted"),
        "idempotent_replay": False,
        "error_code": err_code,
        "error_detail": err_detail,
        "outbound": serialized,
    }


async def ingest_unread_candidates_from_obs(
    session: AsyncSession,
    *,
    sub: ServiceSubscription,
    obs: dict[str, Any],
) -> list[dict[str, Any]]:
    """Extracts unread candidates from observation and persists deduplicated `unread_detected` events."""
    cands = find_unread_candidates_from_a11y(obs)
    recorded: list[dict[str, Any]] = []
    for item in cands:
        cname = str(item.get("customer") or "").strip()
        preview = str(item.get("preview") or "").strip()
        if not cname:
            continue
        digest = hashlib.sha256(f"{cname}|{preview}".encode("utf-8")).hexdigest()[:16]
        dedupe_key = f"unread:{sub.id}:{cname}:{digest}"
        ev, created = await append_channel_event(
            session,
            sub=sub,
            event_type="unread_detected",
            customer_name=cname,
            is_group=bool(item.get("is_group", False)),
            dedupe_key=dedupe_key,
            direction="inbound",
            content_text=preview,
            raw_summary=preview,
            needs_read_confirm=True,
            meta_json={"x": item.get("x"), "y": item.get("y")},
        )
        recorded.append({"customer_name": cname, "preview": preview, "seq": ev.seq, "created": created})
    sub.needs_unread_reconcile = False
    await session.flush()
    return recorded
