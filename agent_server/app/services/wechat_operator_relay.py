from __future__ import annotations

import hashlib
import logging
import re
from datetime import datetime, timedelta, timezone
from typing import Any

from sqlalchemy import func, select
from sqlalchemy.ext.asyncio import AsyncSession

from app.db.models import (
    ServiceSubscription,
    WeChatCsCustomer,
    WeChatCsEventLog,
    WeChatCsInboundEvent,
    WeChatCsOperatorCommand,
    WeChatCsOperatorMessage,
    WeChatCsRelaySession,
    utcnow,
)
from app.gateway.ws_hub import RpcCallError
from app.services.wechat_cs_engine import (
    get_or_create_customer,
    record_audit_log,
    redact_sensitive_text,
)
from app.services.wechat_ui_locator import (
    device_exec_lock,
    find_chat_input_and_send,
    unwrap_observation,
    verify_message_displayed_in_chat,
)

logger = logging.getLogger("agent_server.wechat_operator_relay")

DEFAULT_OPERATOR_RELAY_CONFIG: dict[str, Any] = {
    "enabled": False,
    "operator_id": "",
    "operator_display_name": "",
    "operator_wechat_id": "",
    "binding_state": "unbound",  # unbound | bound | revoked
    "identity_confidence": "unverified",  # unverified | simulated | verified_device
    "allow_simulated_identity": False,
    "relay_binding_version": 1,
    "default_handle_ttl_sec": 86400,
    "quote_routing_enabled": False,
}

_CMD_TAKEOVER_RE = re.compile(r"^\s*接管[\s\u3000]+(\d{1,6})\s*$")
_CMD_HISTORY_RE = re.compile(r"^\s*记录[\s\u3000]+(\d{1,6})\s*$")
_CMD_RELEASE_RE = re.compile(r"^\s*交还[\s\u3000]+(\d{1,6})\s*$")
_CMD_REPLY_RE = re.compile(r"^\s*回[\s\u3000]+(\d{1,6})[\s\u3000]+(.+?)\s*$", re.DOTALL)
_LOOP_SUPPRESSION_WINDOW_SEC = 300


def _as_utc(dt: datetime | None) -> datetime | None:
    if dt is None:
        return None
    if dt.tzinfo is None:
        return dt.replace(tzinfo=timezone.utc)
    return dt


def normalize_message_digest(text: str) -> str:
    norm = " ".join((text or "").strip().split())
    return hashlib.sha256(norm.encode("utf-8")).hexdigest()[:24]


def get_operator_relay_config(sub: ServiceSubscription) -> dict[str, Any]:
    raw_cfg = dict(sub.channel_config_json or {})
    op_raw = raw_cfg.get("operator_relay") if isinstance(raw_cfg.get("operator_relay"), dict) else {}
    merged = dict(DEFAULT_OPERATOR_RELAY_CONFIG)
    merged.update(op_raw)
    merged["enabled"] = bool(merged.get("enabled", False))
    merged["operator_id"] = str(merged.get("operator_id") or "").strip()
    merged["operator_display_name"] = str(merged.get("operator_display_name") or "").strip()
    merged["operator_wechat_id"] = str(merged.get("operator_wechat_id") or "").strip()
    merged["binding_state"] = str(merged.get("binding_state") or "unbound").strip() or "unbound"
    merged["identity_confidence"] = str(merged.get("identity_confidence") or "unverified").strip() or "unverified"
    merged["allow_simulated_identity"] = bool(merged.get("allow_simulated_identity", False))
    merged["relay_binding_version"] = max(1, int(merged.get("relay_binding_version") or 1))
    merged["default_handle_ttl_sec"] = max(60, int(merged.get("default_handle_ttl_sec") or 86400))
    # Native quote auto-routing stays blocked unless verified structural evidence exists.
    merged["quote_routing_enabled"] = bool(merged.get("quote_routing_enabled", False))
    return merged


def serialize_relay_session(row: WeChatCsRelaySession) -> dict[str, Any]:
    return {
        "id": row.id,
        "subscription_id": row.subscription_id,
        "round_seq": int(row.round_seq),
        "handle_code": row.handle_code,
        "customer_id": row.customer_id,
        "customer_name": row.customer_name,
        "operator_id": row.operator_id,
        "binding_version": int(row.binding_version or 1),
        "relay_binding_version": int(row.relay_binding_version or 1),
        "takeover_version": int(row.takeover_version or 0),
        "status": row.status,
        "identity_confidence": row.identity_confidence,
        "real_device_verified": row.identity_confidence == "verified_device",
        "expires_at": row.expires_at.isoformat() if row.expires_at else None,
        "created_at": row.created_at.isoformat() if row.created_at else None,
        "updated_at": row.updated_at.isoformat() if row.updated_at else None,
        "closed_at": row.closed_at.isoformat() if row.closed_at else None,
    }


def serialize_operator_command(row: WeChatCsOperatorCommand) -> dict[str, Any]:
    return {
        "id": row.id,
        "subscription_id": row.subscription_id,
        "source_msg_id": row.source_msg_id,
        "sender_display_name": row.sender_display_name,
        "sender_wechat_id": redact_sensitive_text(row.sender_wechat_id),
        "device_id": row.device_id,
        "clone_slot": row.clone_slot,
        "identity_confidence": row.identity_confidence,
        "real_device_verified": row.identity_confidence == "verified_device",
        "raw_command_text": redact_sensitive_text(row.raw_command_text),
        "command_kind": row.command_kind,
        "handle_code": row.handle_code,
        "customer_id": row.customer_id,
        "customer_name": row.customer_name,
        "binding_version": int(row.binding_version or 1),
        "relay_binding_version": int(row.relay_binding_version or 1),
        "takeover_version": int(row.takeover_version or 0),
        "outbound_id": row.outbound_id,
        "status": row.status,
        "error_code": row.error_code,
        "response_text": redact_sensitive_text(row.response_text),
        "meta": row.meta_json or {},
        "created_at": row.created_at.isoformat() if row.created_at else None,
    }


def is_operator_private_chat(
    sub: ServiceSubscription,
    *,
    sender_name: str = "",
    sender_wechat_id: str = "",
) -> bool:
    """
    Determines whether an inbound chat/notification belongs to the bound internal operator
    private-chat lane. Uses a conservative match so suspected operator messages (including
    display-name spoofs) are diverted AWAY from the customer queue and LLM, then strictly
    verified inside `verify_operator_identity`.
    """
    cfg = get_operator_relay_config(sub)
    if not cfg["enabled"] or cfg["binding_state"] == "unbound":
        return False
    clean_wxid = (sender_wechat_id or "").strip()
    clean_name = (sender_name or "").strip()
    if cfg["operator_wechat_id"] and clean_wxid and clean_wxid == cfg["operator_wechat_id"]:
        return True
    if cfg["operator_display_name"] and clean_name and clean_name == cfg["operator_display_name"]:
        return True
    return False


def verify_operator_identity(
    sub: ServiceSubscription,
    *,
    sender_display_name: str = "",
    sender_wechat_id: str = "",
    device_id: str = "",
    clone_slot: str = "",
    identity_confidence: str = "unverified",
) -> tuple[bool, str, str, str]:
    """
    Strict operator identity verification.
    Display name or short code NEVER substitutes for verified account identity!
    Simulated identities are strictly rejected unless `allow_simulated_identity=True`
    (explicitly opted in for isolated local pilot tests).
    Returns (ok, error_code, error_detail, effective_confidence).
    """
    cfg = get_operator_relay_config(sub)
    if not cfg["enabled"]:
        return False, "OPERATOR_RELAY_DISABLED", "人工微信中继功能默认关闭，未启用", "unverified"
    if cfg["binding_state"] != "bound" or not cfg["operator_id"]:
        return False, "OPERATOR_UNBOUND", "当前客服实例未绑定人工操作员微信", "unverified"

    sub_dev = (sub.bound_device_id or "").strip()
    if not sub_dev:
        return False, "DEVICE_UNBOUND", "当前客服实例未绑定专属设备，禁止处理人工中继指令", "unverified"
    if device_id and device_id.strip() != sub_dev:
        return False, "DEVICE_MISMATCH", f"指令来源设备 {device_id} 与绑定设备 {sub_dev} 不一致", "unverified"

    sub_slot = (sub.wechat_clone_slot or "primary").strip()
    clean_slot = (clone_slot or "").strip()
    if not clean_slot:
        return False, "ACCOUNT_SLOT_MISSING", "缺少微信账号槽位(primary/clone)归属证据，已阻断", "unverified"
    if clean_slot != sub_slot:
        return False, "ACCOUNT_SLOT_MISMATCH", f"账号槽位 {clean_slot} 与绑定槽位 {sub_slot} 不一致", "unverified"

    expected_wxid = cfg["operator_wechat_id"]
    clean_wxid = (sender_wechat_id or "").strip()
    if not expected_wxid:
        return False, "OPERATOR_WECHAT_ID_UNCONFIGURED", "未配置可核验的操作员微信号标识，禁止仅凭昵称放行", "unverified"
    if not clean_wxid:
        return False, "OPERATOR_WECHAT_ID_MISSING", "缺少发送者微信号标识，禁止仅凭显示名放行", "unverified"
    if clean_wxid != expected_wxid:
        return False, "OPERATOR_IDENTITY_MISMATCH", "发送者微信号与已绑定操作员不一致，疑似未授权或伪造显示名", "unverified"

    clean_conf = (identity_confidence or "unverified").strip()
    if clean_conf == "verified_device":
        if cfg["identity_confidence"] != "verified_device":
            return False, "BINDING_NOT_DEVICE_VERIFIED", "当前操作员绑定记录未经真机核验，拒绝真机级放行", clean_conf
        return True, "", "", "verified_device"
    if clean_conf == "simulated":
        if not cfg["allow_simulated_identity"]:
            return False, "SIMULATED_IDENTITY_FORBIDDEN", "模拟身份证据禁止用于非演练放行", clean_conf
        return True, "", "", "simulated"
    return False, "OPERATOR_IDENTITY_UNVERIFIED", f"操作员身份置信度不足({clean_conf})，已阻断", clean_conf


def check_quote_routing_guard(
    *,
    is_quote_reply: bool,
    quoted_msg_id: str = "",
    quoted_sender_account: str = "",
    clone_slot: str = "",
    identity_confidence: str = "unverified",
) -> tuple[bool, str, str, list[str]]:
    """
    Evaluates whether a native WeChat quote-reply carries reliable, device-verified
    structural evidence to locate the original message, sender, and account slot.
    Always blocks when evidence is incomplete OR not verified on real device!
    """
    if not is_quote_reply:
        return True, "", "", []
    missing: list[str] = []
    if not (quoted_msg_id or "").strip():
        missing.append("quoted_msg_id")
    if not (quoted_sender_account or "").strip():
        missing.append("quoted_sender_account")
    if not (clone_slot or "").strip():
        missing.append("clone_slot")
    if (identity_confidence or "").strip() != "verified_device":
        missing.append("verified_device_identity")
    if missing:
        detail = (
            f"原生微信引用路由缺少可靠结构化证据（缺失: {', '.join(missing)}），"
            "已阻断自动转发并保留为真机待验项；请改用显式短号命令（如「回 037 正文」）"
        )
        return False, "QUOTE_ROUTING_BLOCKED", detail, missing
    return True, "", "", []


def parse_operator_command(text: str) -> dict[str, Any]:
    """
    Strictly parses the 4 short-code commands:
    - `接管 037`
    - `记录 037`
    - `回 037 正文`
    - `交还 037`
    Never guesses a target customer from bare text!
    """
    raw = text or ""
    stripped = raw.strip()
    if not stripped:
        return {"kind": "unknown_command", "handle_code": "", "body": "", "error_code": "EMPTY_COMMAND"}

    m = _CMD_TAKEOVER_RE.match(raw)
    if m:
        return {"kind": "takeover", "handle_code": m.group(1), "body": "", "error_code": ""}

    m = _CMD_HISTORY_RE.match(raw)
    if m:
        return {"kind": "history", "handle_code": m.group(1), "body": "", "error_code": ""}

    m = _CMD_RELEASE_RE.match(raw)
    if m:
        return {"kind": "release", "handle_code": m.group(1), "body": "", "error_code": ""}

    m = _CMD_REPLY_RE.match(raw)
    if m:
        return {"kind": "reply", "handle_code": m.group(1), "body": m.group(2).strip(), "error_code": ""}

    if stripped.startswith(("接管", "记录", "回", "交还")):
        return {
            "kind": "unknown_command",
            "handle_code": "",
            "body": "",
            "error_code": "INVALID_COMMAND_FORMAT",
        }

    # Any bare text without explicit command + short handle is strictly blocked.
    return {
        "kind": "bare_text_blocked",
        "handle_code": "",
        "body": "",
        "error_code": "HANDLE_REQUIRED",
    }


async def invalidate_relay_handles_for_binding(
    session: AsyncSession,
    *,
    subscription_id: str,
    reason: str = "账号或设备绑定变更，旧短号句柄已作废",
) -> int:
    rows = list(
        (
            await session.execute(
                select(WeChatCsRelaySession).where(
                    WeChatCsRelaySession.subscription_id == subscription_id,
                    WeChatCsRelaySession.status.in_(("pending_takeover", "active_takeover")),
                )
            )
        ).scalars().all()
    )
    now = utcnow()
    for row in rows:
        row.status = "invalidated_binding"
        row.updated_at = now
        row.closed_at = now
    await session.flush()
    return len(rows)


async def update_operator_relay_config(
    session: AsyncSession,
    *,
    sub: ServiceSubscription,
    enabled: bool | None = None,
    operator_id: str | None = None,
    operator_display_name: str | None = None,
    operator_wechat_id: str | None = None,
    binding_state: str | None = None,
    identity_confidence: str | None = None,
    allow_simulated_identity: bool | None = None,
    default_handle_ttl_sec: int | None = None,
) -> tuple[dict[str, Any], bool, int]:
    """
    Updates the single operator WeChat binding on a CS subscription.
    Returns (new_cfg, binding_changed, invalidated_handle_count).
    """
    cur = get_operator_relay_config(sub)
    updated = dict(cur)
    if enabled is not None:
        updated["enabled"] = bool(enabled)
    if operator_id is not None:
        updated["operator_id"] = operator_id.strip()
    if operator_display_name is not None:
        updated["operator_display_name"] = operator_display_name.strip()
    if operator_wechat_id is not None:
        updated["operator_wechat_id"] = operator_wechat_id.strip()
    if binding_state is not None:
        if binding_state not in ("unbound", "bound", "revoked"):
            raise ValueError(f"Unsupported binding_state: {binding_state}")
        updated["binding_state"] = binding_state
    if identity_confidence is not None:
        if identity_confidence not in ("unverified", "simulated", "verified_device"):
            raise ValueError(f"Unsupported identity_confidence: {identity_confidence}")
        updated["identity_confidence"] = identity_confidence
    if allow_simulated_identity is not None:
        updated["allow_simulated_identity"] = bool(allow_simulated_identity)
    if default_handle_ttl_sec is not None:
        updated["default_handle_ttl_sec"] = max(60, int(default_handle_ttl_sec))
    updated["quote_routing_enabled"] = False

    binding_changed = (
        updated["operator_id"] != cur["operator_id"]
        or updated["operator_wechat_id"] != cur["operator_wechat_id"]
        or updated["operator_display_name"] != cur["operator_display_name"]
        or updated["binding_state"] != cur["binding_state"]
        or updated["identity_confidence"] != cur["identity_confidence"]
        or updated["enabled"] != cur["enabled"]
    )
    invalidated = 0
    if binding_changed:
        updated["relay_binding_version"] = int(cur["relay_binding_version"]) + 1
        sub.binding_version = int(sub.binding_version or 1) + 1
        invalidated = await invalidate_relay_handles_for_binding(
            session,
            subscription_id=sub.id,
            reason="操作员绑定已变更，旧短号句柄已作废",
        )

    channel_cfg = dict(sub.channel_config_json or {})
    channel_cfg["operator_relay"] = updated
    sub.channel_config_json = channel_cfg
    sub.updated_at = utcnow()
    await session.flush()
    return updated, binding_changed, invalidated


async def issue_relay_handle(
    session: AsyncSession,
    *,
    sub: ServiceSubscription,
    customer_name: str,
    is_group: bool = False,
    round_seq_hint: int | None = None,
    ttl_sec: int | None = None,
) -> WeChatCsRelaySession:
    """
    Issues a fresh, monotonic, never-reused short-code handle (e.g. `037`) for one
    `(subscription, customer)` round. Never reuses released or invalidated codes!
    """
    cfg = get_operator_relay_config(sub)
    cust = await get_or_create_customer(session, sub=sub, customer_name=customer_name, is_group=is_group)

    max_seq = (
        await session.execute(
            select(func.max(WeChatCsRelaySession.round_seq)).where(
                WeChatCsRelaySession.subscription_id == sub.id
            )
        )
    ).scalar_one_or_none()
    next_seq = int(max_seq or 0) + 1
    if round_seq_hint is not None and int(round_seq_hint) >= next_seq:
        next_seq = int(round_seq_hint)

    handle_code = f"{next_seq:03d}"
    eff_ttl = max(60, int(ttl_sec if ttl_sec is not None else cfg["default_handle_ttl_sec"]))
    now = utcnow()
    row = WeChatCsRelaySession(
        subscription_id=sub.id,
        user_id=sub.user_id,
        round_seq=next_seq,
        handle_code=handle_code,
        customer_id=cust.id,
        customer_name=cust.customer_name,
        operator_id=cfg["operator_id"],
        binding_version=int(sub.binding_version or 1),
        relay_binding_version=int(cfg["relay_binding_version"]),
        takeover_version=int(cust.takeover_version or 0),
        status="pending_takeover",
        identity_confidence=cfg["identity_confidence"],
        expires_at=now + timedelta(seconds=eff_ttl),
    )
    session.add(row)
    await session.flush()
    return row


async def find_active_relay_handle_for_customer(
    session: AsyncSession,
    *,
    sub: ServiceSubscription,
    customer_id: str,
) -> WeChatCsRelaySession | None:
    cfg = get_operator_relay_config(sub)
    return (
        await session.execute(
            select(WeChatCsRelaySession)
            .where(
                WeChatCsRelaySession.subscription_id == sub.id,
                WeChatCsRelaySession.customer_id == customer_id,
                WeChatCsRelaySession.status == "active_takeover",
                WeChatCsRelaySession.binding_version == int(sub.binding_version or 1),
                WeChatCsRelaySession.relay_binding_version == int(cfg["relay_binding_version"]),
            )
            .order_by(WeChatCsRelaySession.round_seq.desc())
            .limit(1)
        )
    ).scalar_one_or_none()


async def is_loopback_operator_echo(
    session: AsyncSession,
    *,
    subscription_id: str,
    text: str,
    source_msg_id: str = "",
) -> bool:
    """Suppresses self-sent operator receipts/alerts from re-entering as operator commands."""
    clean_src = (source_msg_id or "").strip()
    if clean_src:
        hit_src = (
            await session.execute(
                select(WeChatCsOperatorMessage.id)
                .where(
                    WeChatCsOperatorMessage.subscription_id == subscription_id,
                    WeChatCsOperatorMessage.direction == "outbound",
                    WeChatCsOperatorMessage.source_msg_id == clean_src,
                )
                .limit(1)
            )
        ).scalar_one_or_none()
        if hit_src is not None:
            return True

    digest = normalize_message_digest(text)
    if not digest:
        return False
    cutoff = utcnow() - timedelta(seconds=_LOOP_SUPPRESSION_WINDOW_SEC)
    rows = list(
        (
            await session.execute(
                select(WeChatCsOperatorMessage)
                .where(
                    WeChatCsOperatorMessage.subscription_id == subscription_id,
                    WeChatCsOperatorMessage.direction == "outbound",
                    WeChatCsOperatorMessage.message_digest == digest,
                )
                .order_by(WeChatCsOperatorMessage.created_at.desc())
                .limit(5)
            )
        ).scalars().all()
    )
    for row in rows:
        ts = _as_utc(row.created_at)
        if ts is None or ts >= cutoff:
            return True
    return False


async def check_duplicate_customer_name(
    session: AsyncSession,
    *,
    subscription_id: str,
    customer_name: str,
) -> tuple[bool, int]:
    norm = (customer_name or "").strip().lower()
    rows = list(
        (
            await session.execute(
                select(WeChatCsCustomer.customer_name).where(
                    WeChatCsCustomer.subscription_id == subscription_id
                )
            )
        ).scalars().all()
    )
    matches = [r for r in rows if (r or "").strip().lower() == norm]
    return len(matches) > 1, len(matches)


async def verify_operator_relay_send_guard(
    session: AsyncSession,
    *,
    sub: ServiceSubscription,
    cust: WeChatCsCustomer,
    relay_auth: dict[str, Any],
) -> tuple[bool, str, str, WeChatCsRelaySession | None]:
    """
    Re-verifies operator relay authorization both pre-lock and inside `device_exec_lock`
    immediately before tapping Send. Never releases `cust.human_takeover`!
    """
    cfg = get_operator_relay_config(sub)
    if not cfg["enabled"] or cfg["binding_state"] != "bound":
        return False, "OPERATOR_RELAY_DISABLED", "人工微信中继未启用或操作员未绑定", None

    op_id = str(relay_auth.get("operator_id") or "").strip()
    handle_code = str(relay_auth.get("handle_code") or "").strip()
    eff_conf = str(relay_auth.get("identity_confidence") or "unverified").strip()
    if not op_id or op_id != cfg["operator_id"]:
        return False, "OPERATOR_IDENTITY_MISMATCH", "发送操作员与当前绑定操作员不一致", None

    if eff_conf == "verified_device":
        if cfg["identity_confidence"] != "verified_device":
            return False, "BINDING_NOT_DEVICE_VERIFIED", "绑定操作员未通过真机核验", None
    elif eff_conf == "simulated":
        if not cfg["allow_simulated_identity"]:
            return False, "SIMULATED_IDENTITY_FORBIDDEN", "模拟身份禁止用于非演练发送", None
    else:
        return False, "OPERATOR_IDENTITY_UNVERIFIED", "缺少已核验的操作员身份", None

    if not cust.human_takeover:
        return False, "NOT_IN_TAKEOVER", "目标客户已不在人工接管状态，旧中继发送已失效", None

    expected_owner = f"human:{op_id}"
    if (cust.assigned_owner or "").strip() != expected_owner:
        return False, "TAKEOVER_OWNER_MISMATCH", f"当前接管归属({cust.assigned_owner})并非该绑定操作员({expected_owner})", None

    dup_cust, match_cnt = await check_duplicate_customer_name(
        session, subscription_id=sub.id, customer_name=cust.customer_name
    )
    if dup_cust:
        return False, "AMBIGUOUS_CUSTOMER_RECORD", f"库内存在 {match_cnt} 条同名客户记录，已阻断发送", None

    handle = (
        await session.execute(
            select(WeChatCsRelaySession).where(
                WeChatCsRelaySession.subscription_id == sub.id,
                WeChatCsRelaySession.handle_code == handle_code,
            ).limit(1)
        )
    ).scalar_one_or_none()
    if handle is None:
        return False, "STALE_HANDLE", f"短号 {handle_code} 不存在", None
    if handle.status != "active_takeover":
        return False, "STALE_HANDLE", f"短号 {handle_code} 当前状态为 {handle.status}，不可发送", handle
    exp = _as_utc(handle.expires_at)
    if exp is not None and exp < utcnow():
        handle.status = "expired"
        handle.closed_at = utcnow()
        return False, "STALE_HANDLE", f"短号 {handle_code} 已过期作废", handle
    if handle.customer_id != cust.id or handle.operator_id != op_id:
        return False, "HANDLE_TARGET_MISMATCH", f"短号 {handle_code} 目标会话或操作员不匹配", handle
    if int(handle.binding_version or 1) != int(sub.binding_version or 1):
        return False, "BINDING_VERSION_MISMATCH", f"账号绑定版本已变更（句柄 v{handle.binding_version} != 当前 v{sub.binding_version}），旧短号作废", handle
    if int(handle.relay_binding_version or 1) != int(cfg["relay_binding_version"]):
        return False, "RELAY_BINDING_MISMATCH", "操作员绑定版本已变更，旧短号作废", handle
    if int(handle.takeover_version or 0) != int(cust.takeover_version or 0):
        return False, "TAKEOVER_VERSION_MISMATCH", f"接管版本已变更（句柄 v{handle.takeover_version} != 当前 v{cust.takeover_version}），旧短号作废", handle

    return True, "", "", handle


async def build_customer_history_report(
    session: AsyncSession,
    *,
    sub: ServiceSubscription,
    cust: WeChatCsCustomer,
    visible_messages: list[dict[str, str]] | None = None,
    limit: int = 20,
) -> dict[str, Any]:
    """
    Returns an honest, source-annotated customer history summary.
    Explicitly declares `coverage="partial"` and lists known gaps — NEVER claims
    TouchLink holds 100% of WeChat server-side history!
    """
    events = list(
        (
            await session.execute(
                select(WeChatCsInboundEvent)
                .where(
                    WeChatCsInboundEvent.subscription_id == sub.id,
                    WeChatCsInboundEvent.customer_name == cust.customer_name,
                    WeChatCsInboundEvent.event_type.in_(
                        ("inbound_message", "unread_detected", "notification_hint", "outbound_status")
                    ),
                )
                .order_by(WeChatCsInboundEvent.seq.desc())
                .limit(limit)
            )
        ).scalars().all()
    )
    events.reverse()

    sources = ["db_persisted"]
    gaps: list[str] = ["pre_binding_history_unavailable"]
    messages: list[dict[str, Any]] = []
    has_truncated = False
    has_non_text = False

    for ev in events:
        if ev.event_type == "notification_hint":
            has_truncated = has_truncated or len(ev.raw_summary or "") >= 155 or ev.needs_read_confirm
            txt = redact_sensitive_text(ev.raw_summary or "")
            if not txt:
                continue
            messages.append(
                {
                    "seq": int(ev.seq),
                    "direction": "inbound_hint",
                    "msg_type": ev.msg_type,
                    "text": txt,
                    "source": "notification_hint",
                    "needs_read_confirm": bool(ev.needs_read_confirm),
                    "ts": ev.occurred_at.isoformat() if ev.occurred_at else None,
                }
            )
        else:
            if ev.msg_type and ev.msg_type != "text":
                has_non_text = True
            txt = redact_sensitive_text(ev.content_text or ev.raw_summary or "")
            if not txt and ev.event_type == "outbound_status":
                continue
            messages.append(
                {
                    "seq": int(ev.seq),
                    "direction": ev.direction,
                    "msg_type": ev.msg_type,
                    "text": txt,
                    "source": "db_persisted",
                    "needs_read_confirm": bool(ev.needs_read_confirm),
                    "ts": ev.occurred_at.isoformat() if ev.occurred_at else None,
                }
            )

    if not messages:
        logs = list(
            (
                await session.execute(
                    select(WeChatCsEventLog)
                    .where(
                        WeChatCsEventLog.subscription_id == sub.id,
                        WeChatCsEventLog.customer_name == cust.customer_name,
                    )
                    .order_by(WeChatCsEventLog.created_at.desc())
                    .limit(limit)
                )
            ).scalars().all()
        )
        logs.reverse()
        for lg in logs:
            if lg.incoming_text:
                messages.append(
                    {
                        "seq": 0,
                        "direction": "inbound",
                        "msg_type": lg.msg_type or "text",
                        "text": redact_sensitive_text(lg.incoming_text),
                        "source": "audit_log",
                        "ts": lg.created_at.isoformat() if lg.created_at else None,
                    }
                )
            if lg.reply_text and lg.status in ("replied", "ui_displayed", "escalated"):
                messages.append(
                    {
                        "seq": 0,
                        "direction": "outbound",
                        "msg_type": "text",
                        "text": redact_sensitive_text(lg.reply_text),
                        "source": "audit_log",
                        "ts": lg.created_at.isoformat() if lg.created_at else None,
                    }
                )

    if visible_messages:
        sources.append("visible_window")
        for vm in visible_messages[-10:]:
            messages.append(
                {
                    "seq": 0,
                    "direction": str(vm.get("role") or "visible"),
                    "msg_type": str(vm.get("msg_type") or "text"),
                    "text": redact_sensitive_text(str(vm.get("text") or "")),
                    "source": "visible_window",
                    "ts": None,
                }
            )

    if sub.needs_unread_reconcile or sub.last_device_disconnect_at is not None:
        gaps.append("device_offline_gap")
    if has_truncated:
        gaps.append("notification_truncated_160")
    if has_non_text:
        gaps.append("non_text_media_omitted")
    if not events:
        gaps.append("no_persisted_inbound_events")

    coverage_note = (
        "仅反映 TouchLink 已采集/持久化或当前可见窗口内的脱敏记录，不保证覆盖微信端全部历史消息；"
        f"已知缺失项: {', '.join(gaps)}"
    )
    return {
        "customer_id": cust.id,
        "customer_name": cust.customer_name,
        "source": sources,
        "coverage": "partial",
        "is_complete_wechat_history": False,
        "gaps": gaps,
        "coverage_note": coverage_note,
        "messages": messages,
    }


def _format_history_receipt(handle_code: str, report: dict[str, Any]) -> str:
    lines = [
        f"[{handle_code}] 客户「{report['customer_name']}」记录（来源: {'/'.join(report['source'])}，覆盖: {report['coverage']}）",
        f"缺失提示: {', '.join(report['gaps'])}",
    ]
    if not report["messages"]:
        lines.append("（暂无已持久化消息）")
    else:
        for item in report["messages"][-8:]:
            tag = "客户" if "inbound" in item["direction"] else ("客服" if item["direction"] == "outbound" else "可见")
            lines.append(f"- {tag}: {item['text'][:120]}")
    return "\n".join(lines)


async def send_operator_receipt(
    db,
    ws_hub,
    *,
    sub: ServiceSubscription,
    operator_id: str,
    handle_code: str,
    text: str,
    deliver_to_device: bool = False,
    receipt_source_msg_id: str = "",
) -> dict[str, Any]:
    """
    Records an internal system receipt / forwarded customer notice addressed to the bound
    operator private chat (`WeChatCsOperatorMessage`). Never touches `WeChatCsCustomer`
    or customer `WeChatCsInboundEvent`!
    """
    cfg = get_operator_relay_config(sub)
    redacted = redact_sensitive_text(text)
    digest = normalize_message_digest(text)
    delivery_status = "recorded"
    error_code = ""

    if deliver_to_device:
        op_chat_name = cfg["operator_display_name"]
        dev_id = (sub.bound_device_id or "").strip()
        if not op_chat_name or not dev_id or ws_hub is None or not ws_hub.is_connected(dev_id):
            delivery_status = "failed"
            error_code = "DEVICE_OFFLINE" if dev_id else "OPERATOR_CHAT_UNBOUND"
        else:
            from app.services.wechat_cs_channel import smart_open_customer_chat

            try:
                async with device_exec_lock.serial_hold(dev_id, f"op_receipt:{sub.id}:{handle_code or 'sys'}"):
                    ok_open, open_code, _, chat_obs = await smart_open_customer_chat(
                        ws_hub, dev_id, sub.wechat_clone_slot or "primary", op_chat_name
                    )
                    if not ok_open:
                        delivery_status = "failed"
                        error_code = open_code
                    else:
                        input_pos, send_pos = find_chat_input_and_send(chat_obs)
                        set_res = await ws_hub.call_rpc(
                            dev_id,
                            "action.exec",
                            {
                                "action": {"type": "set_text", "x": input_pos[0], "y": input_pos[1], "text": redacted, "clear_first": False, "submit": False},
                                "executor": "auto",
                                "fallback": "esp32",
                                "humanize": "stealth",
                            },
                        )
                        if set_res.get("ok") is not True:
                            delivery_status = "failed"
                            error_code = str(set_res.get("error_code") or "OP_RECEIPT_SET_TEXT_FAILED")
                        else:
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
                            except RpcCallError:
                                delivery_status = "unknown"
                                error_code = "OP_RECEIPT_SEND_UNKNOWN"
                            else:
                                if tap_res.get("ok") is not True:
                                    delivery_status = "failed"
                                    error_code = str(tap_res.get("error_code") or "OP_RECEIPT_TAP_FAILED")
                                else:
                                    post_obs = unwrap_observation(tap_res)
                                    verdict, _ = verify_message_displayed_in_chat(
                                        post_obs if isinstance(post_obs, dict) else {}, redacted
                                    )
                                    delivery_status = "ui_displayed" if verdict == "ui_displayed" else ("failed" if verdict == "failed" else "unknown")
                                    if delivery_status == "unknown":
                                        error_code = "OP_RECEIPT_VERIFY_INCONCLUSIVE"
            except RuntimeError:
                delivery_status = "failed"
                error_code = "DEVICE_BUSY"
            except RpcCallError:
                delivery_status = "failed"
                error_code = "DEVICE_RPC_ERROR"

    async with db.session_factory() as session:
        msg = WeChatCsOperatorMessage(
            subscription_id=sub.id,
            user_id=sub.user_id,
            direction="outbound",
            operator_id=operator_id,
            handle_code=handle_code,
            source_msg_id=receipt_source_msg_id,
            message_digest=digest,
            content_text=redacted,
            delivery_status=delivery_status,
            meta_json={"error_code": error_code, "deliver_to_device": deliver_to_device},
        )
        session.add(msg)
        await session.commit()
        return {
            "id": msg.id,
            "handle_code": handle_code,
            "text": redacted,
            "delivery_status": delivery_status,
            "error_code": error_code,
        }


async def forward_customer_inbound_to_operator(
    db,
    ws_hub,
    *,
    sub_id: str,
    customer_id: str,
    customer_name: str,
    incoming_text: str,
    inbound_seq: int,
    deliver_to_device: bool = False,
) -> dict[str, Any] | None:
    """Forwards a newly captured message from a taken-over customer to the bound operator."""
    async with db.session_factory() as session:
        sub = await session.get(ServiceSubscription, sub_id)
        if sub is None:
            return None
        cfg = get_operator_relay_config(sub)
        if not cfg["enabled"] or cfg["binding_state"] != "bound":
            return None
        handle = await find_active_relay_handle_for_customer(session, sub=sub, customer_id=customer_id)
        if handle is None:
            return None
        relay_text = f"[{handle.handle_code}] 客户「{customer_name}」新消息(#{inbound_seq}): {redact_sensitive_text(incoming_text)}"
        op_id = handle.operator_id
        h_code = handle.handle_code

    return await send_operator_receipt(
        db,
        ws_hub,
        sub=sub,
        operator_id=op_id,
        handle_code=h_code,
        text=relay_text,
        deliver_to_device=deliver_to_device,
        receipt_source_msg_id=f"fwd:{sub_id}:{h_code}:{inbound_seq}",
    )


async def handle_operator_message_event(
    db,
    ws_hub,
    *,
    sub_id: str,
    text: str,
    sender_display_name: str = "",
    sender_wechat_id: str = "",
    device_id: str = "",
    clone_slot: str = "",
    source_msg_id: str = "",
    dedupe_key: str = "",
    identity_confidence: str = "unverified",
    is_self_echo: bool = False,
    is_quote_reply: bool = False,
    quoted_msg_id: str = "",
    quoted_sender_account: str = "",
    deliver_receipt_to_device: bool = False,
    dispatcher=None,
    webhooks=None,
) -> dict[str, Any]:
    """
    Isolated internal operator private-chat command processor.
    Guarantees:
    - Default off when `operator_relay.enabled` is False
    - Zero writes to `WeChatCsCustomer` / customer `WeChatCsInboundEvent` on operator input
    - Loop suppression on self-sent receipts
    - Strict operator identity verification (display name & short code never substitute for wxid)
    - Explicit block on native WeChat quote-replies lacking device-verified structured evidence
    - Unique per-round short-code commands (`接管 037`, `记录 037`, `回 037 正文`, `交还 037`)
    - Human relay sends ONLY message body and NEVER temporarily calls `release`!
    """
    from app.services.wechat_cs_channel import (
        append_channel_event,
        apply_customer_takeover_or_release,
        execute_idempotent_outbound_send,
    )

    clean_text = text or ""
    async with db.session_factory() as session:
        sub = await session.get(ServiceSubscription, sub_id)
        if sub is None:
            return {"ok": False, "status": "rejected", "error_code": "SUBSCRIPTION_NOT_FOUND"}
        cfg = get_operator_relay_config(sub)
        if not cfg["enabled"]:
            return {
                "ok": False,
                "status": "disabled",
                "command_kind": "disabled",
                "error_code": "OPERATOR_RELAY_DISABLED",
                "detail": "人工微信中继功能默认关闭",
            }

        # 1. Loop suppression (never re-process our own system receipts!)
        if is_self_echo or await is_loopback_operator_echo(
            session, subscription_id=sub.id, text=clean_text, source_msg_id=source_msg_id
        ):
            return {
                "ok": True,
                "status": "loop_suppressed",
                "command_kind": "loop_suppressed",
                "error_code": "",
                "detail": "内部回执自回环已抑制",
            }

        # 2. Idempotency / duplicate command check
        eff_dedupe = (dedupe_key or "").strip()
        if not eff_dedupe:
            if (source_msg_id or "").strip():
                eff_dedupe = f"opsrc:{sub.id}:{source_msg_id.strip()}"
            else:
                eff_dedupe = f"opmsg:{sub.id}:{normalize_message_digest(clean_text)}:{int(utcnow().timestamp())}"

        existing = (
            await session.execute(
                select(WeChatCsOperatorCommand).where(
                    WeChatCsOperatorCommand.subscription_id == sub.id,
                    WeChatCsOperatorCommand.dedupe_key == eff_dedupe,
                ).limit(1)
            )
        ).scalar_one_or_none()
        if existing is not None:
            return {
                "ok": existing.status in ("executed", "ui_displayed"),
                "deduplicated": True,
                "status": "deduplicated",
                "command_kind": existing.command_kind,
                "error_code": existing.error_code,
                "response_text": existing.response_text,
                "command": serialize_operator_command(existing),
            }

        async def _save_cmd(
            *,
            command_kind: str,
            status: str,
            error_code: str = "",
            response_text: str = "",
            handle_code: str = "",
            customer_id: str = "",
            customer_name: str = "",
            takeover_version: int = 0,
            outbound_id: str = "",
            eff_conf: str = identity_confidence,
            meta: dict[str, Any] | None = None,
        ) -> WeChatCsOperatorCommand:
            row = WeChatCsOperatorCommand(
                subscription_id=sub.id,
                user_id=sub.user_id,
                source_msg_id=(source_msg_id or "").strip(),
                dedupe_key=eff_dedupe,
                sender_display_name=(sender_display_name or "").strip(),
                sender_wechat_id=(sender_wechat_id or "").strip(),
                device_id=(device_id or "").strip(),
                clone_slot=(clone_slot or "").strip(),
                identity_confidence=eff_conf,
                raw_command_text=redact_sensitive_text(clean_text),
                command_kind=command_kind,
                handle_code=handle_code,
                customer_id=customer_id,
                customer_name=customer_name,
                binding_version=int(sub.binding_version or 1),
                relay_binding_version=int(cfg["relay_binding_version"]),
                takeover_version=takeover_version,
                outbound_id=outbound_id,
                status=status,
                error_code=error_code,
                response_text=redact_sensitive_text(response_text),
                meta_json=meta or {},
            )
            session.add(row)
            session.add(
                WeChatCsOperatorMessage(
                    subscription_id=sub.id,
                    user_id=sub.user_id,
                    direction="inbound",
                    operator_id=cfg["operator_id"],
                    handle_code=handle_code,
                    source_msg_id=(source_msg_id or "").strip(),
                    message_digest=normalize_message_digest(clean_text),
                    content_text=redact_sensitive_text(clean_text),
                    delivery_status=status,
                    meta_json={"error_code": error_code, "identity_confidence": eff_conf},
                )
            )
            record_audit_log(
                session,
                sub=sub,
                actor="human_operator_relay",
                device_id=(device_id or sub.bound_device_id or ""),
                customer_name=customer_name,
                incoming_text=redact_sensitive_text(clean_text),
                reply_text="",
                matched_rule_name=f"operator_relay:{command_kind}",
                action_taken=command_kind,
                action_detail=redact_sensitive_text(
                    f"status={status}; error={error_code}; handle={handle_code}; identity_confidence={eff_conf}; real_device_verified={eff_conf == 'verified_device'}"
                ),
                status="skipped_takeover" if status == "blocked" else ("failed" if status in ("rejected", "unauthorized") else "mcp_executed"),
                client_request_id=eff_dedupe,
                outbound_id=outbound_id,
            )
            await session.flush()
            return row

        # 3. Strict operator identity verification (BEFORE trusting any command or handle!)
        id_ok, id_err, id_detail, eff_conf = verify_operator_identity(
            sub,
            sender_display_name=sender_display_name,
            sender_wechat_id=sender_wechat_id,
            device_id=device_id,
            clone_slot=clone_slot,
            identity_confidence=identity_confidence,
        )
        if not id_ok:
            cmd_row = await _save_cmd(
                command_kind="unauthorized",
                status="rejected",
                error_code=id_err,
                response_text=id_detail,
                eff_conf=eff_conf,
                meta={"real_device_verified": False},
            )
            await session.commit()
            return {
                "ok": False,
                "status": "rejected",
                "command_kind": "unauthorized",
                "error_code": id_err,
                "detail": id_detail,
                "command": serialize_operator_command(cmd_row),
            }

        # 4. Native quote routing guard (always blocks unless verified structured evidence exists!)
        q_ok, q_err, q_detail, q_missing = check_quote_routing_guard(
            is_quote_reply=is_quote_reply,
            quoted_msg_id=quoted_msg_id,
            quoted_sender_account=quoted_sender_account,
            clone_slot=clone_slot,
            identity_confidence=eff_conf,
        )
        if not q_ok:
            cmd_row = await _save_cmd(
                command_kind="quote_blocked",
                status="blocked",
                error_code=q_err,
                response_text=q_detail,
                eff_conf=eff_conf,
                meta={"missing_evidence": q_missing, "real_device_verification_required": True},
            )
            await session.commit()
            receipt = await send_operator_receipt(
                db,
                ws_hub,
                sub=sub,
                operator_id=cfg["operator_id"],
                handle_code="",
                text=q_detail,
                deliver_to_device=deliver_receipt_to_device,
            )
            return {
                "ok": False,
                "status": "blocked",
                "command_kind": "quote_blocked",
                "error_code": q_err,
                "detail": q_detail,
                "missing_evidence": q_missing,
                "real_device_verification_required": True,
                "receipt": receipt,
                "command": serialize_operator_command(cmd_row),
            }

        # 5. Strict short-code command parsing (never defaults to most recent customer!)
        parsed = parse_operator_command(clean_text)
        kind = parsed["kind"]
        handle_code = parsed["handle_code"]
        body = parsed["body"]
        if kind in ("bare_text_blocked", "unknown_command"):
            err_code = parsed["error_code"]
            resp = (
                "未指定会话短号，已阻断发送（不会默认发给最近客户）。请使用：「接管 037」「记录 037」「回 037 正文」「交还 037」"
                if kind == "bare_text_blocked"
                else "指令格式无效，支持：「接管 037」「记录 037」「回 037 正文」「交还 037」"
            )
            cmd_row = await _save_cmd(
                command_kind=kind,
                status="blocked",
                error_code=err_code,
                response_text=resp,
                eff_conf=eff_conf,
                meta={"real_device_verified": eff_conf == "verified_device"},
            )
            await session.commit()
            receipt = await send_operator_receipt(
                db,
                ws_hub,
                sub=sub,
                operator_id=cfg["operator_id"],
                handle_code="",
                text=resp,
                deliver_to_device=deliver_receipt_to_device,
            )
            return {
                "ok": False,
                "status": "blocked",
                "command_kind": kind,
                "error_code": err_code,
                "detail": resp,
                "receipt": receipt,
                "command": serialize_operator_command(cmd_row),
            }

        # 6. Lookup handle & validate binding / expiry / duplicate customer records
        handle = (
            await session.execute(
                select(WeChatCsRelaySession).where(
                    WeChatCsRelaySession.subscription_id == sub.id,
                    WeChatCsRelaySession.handle_code == handle_code,
                ).limit(1)
            )
        ).scalar_one_or_none()
        if handle is None:
            resp = f"短号 {handle_code} 不存在或已失效，请核对最新提醒短号"
            cmd_row = await _save_cmd(
                command_kind=kind,
                status="stale",
                error_code="STALE_HANDLE",
                response_text=resp,
                handle_code=handle_code,
                eff_conf=eff_conf,
            )
            await session.commit()
            return {"ok": False, "status": "stale", "command_kind": kind, "error_code": "STALE_HANDLE", "detail": resp, "command": serialize_operator_command(cmd_row)}

        exp = _as_utc(handle.expires_at)
        if exp is not None and exp < utcnow() and handle.status in ("pending_takeover", "active_takeover"):
            handle.status = "expired"
            handle.closed_at = utcnow()
        if handle.status in ("released", "invalidated_binding", "expired"):
            resp = f"短号 {handle_code} 已失效（状态={handle.status}），禁止复用旧短号"
            cmd_row = await _save_cmd(
                command_kind=kind,
                status="stale",
                error_code="STALE_HANDLE",
                response_text=resp,
                handle_code=handle_code,
                customer_id=handle.customer_id,
                customer_name=handle.customer_name,
                eff_conf=eff_conf,
            )
            await session.commit()
            return {"ok": False, "status": "stale", "command_kind": kind, "error_code": "STALE_HANDLE", "detail": resp, "command": serialize_operator_command(cmd_row)}

        if int(handle.binding_version or 1) != int(sub.binding_version or 1) or int(handle.relay_binding_version or 1) != int(cfg["relay_binding_version"]):
            handle.status = "invalidated_binding"
            handle.closed_at = utcnow()
            resp = f"账号或操作员绑定已变更，短号 {handle_code} 已作废"
            cmd_row = await _save_cmd(
                command_kind=kind,
                status="stale",
                error_code="BINDING_VERSION_MISMATCH",
                response_text=resp,
                handle_code=handle_code,
                customer_id=handle.customer_id,
                customer_name=handle.customer_name,
                eff_conf=eff_conf,
            )
            await session.commit()
            return {"ok": False, "status": "stale", "command_kind": kind, "error_code": "BINDING_VERSION_MISMATCH", "detail": resp, "command": serialize_operator_command(cmd_row)}

        if handle.operator_id and handle.operator_id != cfg["operator_id"]:
            resp = f"短号 {handle_code} 归属其他操作员，已拒绝"
            cmd_row = await _save_cmd(
                command_kind=kind,
                status="rejected",
                error_code="HANDLE_OPERATOR_MISMATCH",
                response_text=resp,
                handle_code=handle_code,
                eff_conf=eff_conf,
            )
            await session.commit()
            return {"ok": False, "status": "rejected", "command_kind": kind, "error_code": "HANDLE_OPERATOR_MISMATCH", "detail": resp, "command": serialize_operator_command(cmd_row)}

        dup_cust, match_cnt = await check_duplicate_customer_name(
            session, subscription_id=sub.id, customer_name=handle.customer_name
        )
        if dup_cust:
            resp = f"库内存在 {match_cnt} 条同名客户「{handle.customer_name}」，为防误发已阻断"
            cmd_row = await _save_cmd(
                command_kind=kind,
                status="blocked",
                error_code="AMBIGUOUS_CUSTOMER_RECORD",
                response_text=resp,
                handle_code=handle_code,
                customer_id=handle.customer_id,
                customer_name=handle.customer_name,
                eff_conf=eff_conf,
            )
            await session.commit()
            return {"ok": False, "status": "blocked", "command_kind": kind, "error_code": "AMBIGUOUS_CUSTOMER_RECORD", "detail": resp, "command": serialize_operator_command(cmd_row)}

        cust = await session.get(WeChatCsCustomer, handle.customer_id)
        if cust is None:
            resp = f"短号 {handle_code} 对应客户记录不存在"
            cmd_row = await _save_cmd(
                command_kind=kind,
                status="stale",
                error_code="CUSTOMER_NOT_FOUND",
                response_text=resp,
                handle_code=handle_code,
                eff_conf=eff_conf,
            )
            await session.commit()
            return {"ok": False, "status": "stale", "command_kind": kind, "error_code": "CUSTOMER_NOT_FOUND", "detail": resp, "command": serialize_operator_command(cmd_row)}

        # 7. Execute specific short-code command
        if kind == "takeover":
            if handle.status == "active_takeover" and cust.human_takeover and cust.assigned_owner == f"human:{cfg['operator_id']}":
                resp = f"[{handle_code}] 客户「{cust.customer_name}」已处于您的人工接管中（v{cust.takeover_version}）"
                cmd_row = await _save_cmd(
                    command_kind="takeover",
                    status="executed",
                    response_text=resp,
                    handle_code=handle_code,
                    customer_id=cust.id,
                    customer_name=cust.customer_name,
                    takeover_version=int(cust.takeover_version or 0),
                    eff_conf=eff_conf,
                    meta={"idempotent_takeover": True, "real_device_verified": eff_conf == "verified_device"},
                )
                await session.commit()
                return {"ok": True, "status": "executed", "command_kind": "takeover", "response_text": resp, "handle": serialize_relay_session(handle), "command": serialize_operator_command(cmd_row)}

            cust, cancelled_cnt, _ = await apply_customer_takeover_or_release(
                session,
                sub=sub,
                customer_name=cust.customer_name,
                enabled=True,
                reason=f"王经理微信原生私聊接管({handle_code})",
                operator=cfg["operator_id"],
                actor="human_operator_relay",
                is_group=bool(cust.is_group),
            )
            handle.status = "active_takeover"
            handle.operator_id = cfg["operator_id"]
            handle.takeover_version = int(cust.takeover_version or 0)
            handle.identity_confidence = eff_conf
            handle.updated_at = utcnow()
            await append_channel_event(
                session,
                sub=sub,
                event_type="operator_relay_status",
                customer_name=cust.customer_name,
                customer_id=cust.id,
                direction="system",
                content_text=f"操作员微信私聊已接管会话 {handle_code}",
                meta_json={
                    "action": "takeover",
                    "handle_code": handle_code,
                    "operator_id": cfg["operator_id"],
                    "takeover_version": int(cust.takeover_version or 0),
                    "binding_version": int(sub.binding_version or 1),
                    "cancelled_queued_count": cancelled_cnt,
                    "identity_confidence": eff_conf,
                    "real_device_verified": eff_conf == "verified_device",
                },
            )
            resp = (
                f"[{handle_code}] 已接管客户「{cust.customer_name}」（已取消排队AI回复 {cancelled_cnt} 条）。"
                f"发送「记录 {handle_code}」查摘要，「回 {handle_code} 正文」直发，「交还 {handle_code}」交回。"
            )
            cmd_row = await _save_cmd(
                command_kind="takeover",
                status="executed",
                response_text=resp,
                handle_code=handle_code,
                customer_id=cust.id,
                customer_name=cust.customer_name,
                takeover_version=int(cust.takeover_version or 0),
                eff_conf=eff_conf,
                meta={"cancelled_queued_count": cancelled_cnt, "real_device_verified": eff_conf == "verified_device"},
            )
            await session.commit()
            receipt = await send_operator_receipt(
                db, ws_hub, sub=sub, operator_id=cfg["operator_id"], handle_code=handle_code, text=resp, deliver_to_device=deliver_receipt_to_device
            )
            return {
                "ok": True,
                "status": "executed",
                "command_kind": "takeover",
                "cancelled_queued_count": cancelled_cnt,
                "response_text": resp,
                "receipt": receipt,
                "handle": serialize_relay_session(handle),
                "command": serialize_operator_command(cmd_row),
            }

        if kind == "history":
            report = await build_customer_history_report(session, sub=sub, cust=cust)
            resp = _format_history_receipt(handle_code, report)
            cmd_row = await _save_cmd(
                command_kind="history",
                status="executed",
                response_text=resp,
                handle_code=handle_code,
                customer_id=cust.id,
                customer_name=cust.customer_name,
                takeover_version=int(cust.takeover_version or 0),
                eff_conf=eff_conf,
                meta={
                    "source": report["source"],
                    "coverage": report["coverage"],
                    "gaps": report["gaps"],
                    "real_device_verified": eff_conf == "verified_device",
                },
            )
            await session.commit()
            receipt = await send_operator_receipt(
                db, ws_hub, sub=sub, operator_id=cfg["operator_id"], handle_code=handle_code, text=resp, deliver_to_device=deliver_receipt_to_device
            )
            return {
                "ok": True,
                "status": "executed",
                "command_kind": "history",
                "history": report,
                "response_text": resp,
                "receipt": receipt,
                "command": serialize_operator_command(cmd_row),
            }

        if kind == "release":
            if handle.status != "active_takeover" or not cust.human_takeover or int(handle.takeover_version or 0) != int(cust.takeover_version or 0):
                resp = f"[{handle_code}] 当前未处于匹配的人工接管状态，不可交还"
                cmd_row = await _save_cmd(
                    command_kind="release",
                    status="stale",
                    error_code="TAKEOVER_VERSION_MISMATCH",
                    response_text=resp,
                    handle_code=handle_code,
                    customer_id=cust.id,
                    customer_name=cust.customer_name,
                    takeover_version=int(cust.takeover_version or 0),
                    eff_conf=eff_conf,
                )
                await session.commit()
                return {"ok": False, "status": "stale", "command_kind": "release", "error_code": "TAKEOVER_VERSION_MISMATCH", "detail": resp, "command": serialize_operator_command(cmd_row)}

            cust, _, _ = await apply_customer_takeover_or_release(
                session,
                sub=sub,
                customer_name=cust.customer_name,
                enabled=False,
                reason="",
                operator=cfg["operator_id"],
                actor="human_operator_relay",
                is_group=bool(cust.is_group),
            )
            now = utcnow()
            handle.status = "released"
            handle.closed_at = now
            handle.updated_at = now
            await append_channel_event(
                session,
                sub=sub,
                event_type="operator_relay_status",
                customer_name=cust.customer_name,
                customer_id=cust.id,
                direction="system",
                content_text=f"操作员微信私聊已交还会话 {handle_code}",
                meta_json={
                    "action": "release",
                    "handle_code": handle_code,
                    "operator_id": cfg["operator_id"],
                    "takeover_version": int(cust.takeover_version or 0),
                    "binding_version": int(sub.binding_version or 1),
                    "identity_confidence": eff_conf,
                    "real_device_verified": eff_conf == "verified_device",
                },
            )
            resp = f"[{handle_code}] 已交还客户「{cust.customer_name}」，短号 {handle_code} 已作废，智能体可恢复接待。"
            cmd_row = await _save_cmd(
                command_kind="release",
                status="executed",
                response_text=resp,
                handle_code=handle_code,
                customer_id=cust.id,
                customer_name=cust.customer_name,
                takeover_version=int(cust.takeover_version or 0),
                eff_conf=eff_conf,
            )
            await session.commit()
            receipt = await send_operator_receipt(
                db, ws_hub, sub=sub, operator_id=cfg["operator_id"], handle_code=handle_code, text=resp, deliver_to_device=deliver_receipt_to_device
            )
            return {
                "ok": True,
                "status": "executed",
                "command_kind": "release",
                "response_text": resp,
                "receipt": receipt,
                "handle": serialize_relay_session(handle),
                "command": serialize_operator_command(cmd_row),
            }

        # kind == "reply": snapshot values & validate BEFORE leaving DB session to run device send
        if handle.status != "active_takeover" or not cust.human_takeover:
            err_c = "NOT_IN_TAKEOVER" if handle.status == "pending_takeover" else "STALE_HANDLE"
            resp = f"[{handle_code}] 尚未接管或已交还，请先发送「接管 {handle_code}」"
            cmd_row = await _save_cmd(
                command_kind="reply",
                status="stale",
                error_code=err_c,
                response_text=resp,
                handle_code=handle_code,
                customer_id=cust.id,
                customer_name=cust.customer_name,
                takeover_version=int(cust.takeover_version or 0),
                eff_conf=eff_conf,
            )
            await session.commit()
            return {"ok": False, "status": "stale", "command_kind": "reply", "error_code": err_c, "detail": resp, "command": serialize_operator_command(cmd_row)}

        if int(handle.takeover_version or 0) != int(cust.takeover_version or 0):
            resp = f"[{handle_code}] 接管版本已变更，旧回复指令失效"
            cmd_row = await _save_cmd(
                command_kind="reply",
                status="stale",
                error_code="TAKEOVER_VERSION_MISMATCH",
                response_text=resp,
                handle_code=handle_code,
                customer_id=cust.id,
                customer_name=cust.customer_name,
                takeover_version=int(cust.takeover_version or 0),
                eff_conf=eff_conf,
            )
            await session.commit()
            return {"ok": False, "status": "stale", "command_kind": "reply", "error_code": "TAKEOVER_VERSION_MISMATCH", "detail": resp, "command": serialize_operator_command(cmd_row)}

        target_sub = sub
        target_cust_id = cust.id
        target_cust_name = cust.customer_name
        exp_bv = int(sub.binding_version or 1)
        exp_tv = int(cust.takeover_version or 0)
        relay_auth = {
            "operator_id": cfg["operator_id"],
            "handle_code": handle_code,
            "identity_confidence": eff_conf,
            "binding_version": exp_bv,
            "relay_binding_version": int(cfg["relay_binding_version"]),
            "takeover_version": exp_tv,
        }

    # Execute relay send OUTSIDE previous DB session; NEVER releases `human_takeover`!
    send_res = await execute_idempotent_outbound_send(
        db,
        ws_hub,
        sub=target_sub,
        customer_name=target_cust_name,
        reply_text=body,  # Pure message body ONLY (no `回 037` prefix or operator tag)
        client_request_id=f"relay:{eff_dedupe}",
        matched_rule_name=f"人工微信中继({handle_code})",
        actor="human_operator_relay",
        expected_binding_version=exp_bv,
        expected_takeover_version=exp_tv,
        verify_ui=True,
        relay_authorization=relay_auth,
        dispatcher=dispatcher,
        webhooks=webhooks,
    )
    out = send_res.get("outbound") or {}
    out_status = str(out.get("status") or "failed")
    err_code = str(send_res.get("error_code") or "")
    out_id = str(out.get("id") or "")
    cmd_status = (
        "ui_displayed"
        if out_status == "ui_displayed"
        else ("send_unknown" if out_status == "unknown" else ("stale" if out_status in ("cancelled_stale", "cancelled_takeover") else "failed"))
    )
    resp = (
        f"[{handle_code}] 正文已在客服微信界面显示（非客户已读回执）"
        if out_status == "ui_displayed"
        else (
            f"[{handle_code}] 发送结果未知（禁止自动重发，请先核查手机界面）"
            if out_status == "unknown"
            else f"[{handle_code}] 发送未完成：{err_code or out_status} {send_res.get('error_detail') or ''}".strip()
        )
    )

    async with db.session_factory() as session:
        fresh_sub = await session.get(ServiceSubscription, target_sub.id)
        if fresh_sub is not None:
            cmd_row = WeChatCsOperatorCommand(
                subscription_id=fresh_sub.id,
                user_id=fresh_sub.user_id,
                source_msg_id=(source_msg_id or "").strip(),
                dedupe_key=eff_dedupe,
                sender_display_name=(sender_display_name or "").strip(),
                sender_wechat_id=(sender_wechat_id or "").strip(),
                device_id=(device_id or "").strip(),
                clone_slot=(clone_slot or "").strip(),
                identity_confidence=eff_conf,
                raw_command_text=redact_sensitive_text(clean_text),
                command_kind="reply",
                handle_code=handle_code,
                customer_id=target_cust_id,
                customer_name=target_cust_name,
                binding_version=exp_bv,
                relay_binding_version=int(relay_auth["relay_binding_version"]),
                takeover_version=exp_tv,
                outbound_id=out_id,
                status=cmd_status,
                error_code=err_code,
                response_text=redact_sensitive_text(resp),
                meta_json={
                    "outbound_status": out_status,
                    "delivery_confidence": out.get("delivery_confidence", ""),
                    "retry_allowed": bool(out.get("retry_allowed", False)),
                    "real_device_verified": eff_conf == "verified_device",
                },
            )
            session.add(cmd_row)
            session.add(
                WeChatCsOperatorMessage(
                    subscription_id=fresh_sub.id,
                    user_id=fresh_sub.user_id,
                    direction="inbound",
                    operator_id=relay_auth["operator_id"],
                    handle_code=handle_code,
                    source_msg_id=(source_msg_id or "").strip(),
                    message_digest=normalize_message_digest(clean_text),
                    content_text=redact_sensitive_text(clean_text),
                    delivery_status=cmd_status,
                    meta_json={"outbound_id": out_id, "error_code": err_code},
                )
            )
            await session.commit()
            serialized_cmd = serialize_operator_command(cmd_row)
        else:
            serialized_cmd = None

    receipt = await send_operator_receipt(
        db, ws_hub, sub=target_sub, operator_id=relay_auth["operator_id"], handle_code=handle_code, text=resp, deliver_to_device=deliver_receipt_to_device
    )
    return {
        "ok": bool(send_res.get("ok")),
        "status": cmd_status,
        "command_kind": "reply",
        "error_code": err_code,
        "detail": send_res.get("error_detail") or "",
        "response_text": resp,
        "outbound": out,
        "receipt": receipt,
        "command": serialized_cmd,
    }
