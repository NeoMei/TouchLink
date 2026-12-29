from __future__ import annotations

import asyncio
from contextlib import asynccontextmanager
from dataclasses import dataclass
import hashlib
import logging
import re
import secrets
import unicodedata
import weakref
from datetime import datetime, timedelta, timezone
from typing import Any

from sqlalchemy import and_, case, func, or_, select, text
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import settings
from app.core.security import constant_time_equals, hash_secret
from app.db.models import (
    Device,
    ServiceSubscription,
    User,
    WeChatCsCustomer,
    WeChatCsInboundEvent,
    WeChatCsOperatorCommand,
    WeChatCsOperatorMessage,
    WeChatCsOperatorPairing,
    WeChatCsOutboundMessage,
    WeChatCsRelaySession,
    utcnow,
)
from app.gateway.ws_hub import RpcCallError
from app.services.wechat_cs_channel import (
    _UI_TREE_MAX_UTF16_UNITS,
    _assert_obs_matches_bound_wechat,
    _utf16_unit_len,
    WECHAT_PACKAGE,
)
from app.services.wechat_cs_engine import (
    AmbiguousCustomerError,
    CustomerIdentityConflictError,
    get_or_create_customer,
    is_valid_wechat_id,
    parse_customer_ref,
    record_audit_log,
    redact_sensitive_text,
)
from app.services.wechat_ui_locator import (
    device_exec_lock,
    inspect_chat_input_state,
    is_system_dual_app_chooser,
    unwrap_observation,
    verify_chat_title,
    verify_message_displayed_in_chat,
)
from app.services.wechat_verified_chat_prepare import (
    _is_primary_sub_ready,
    _is_simulated_device,
    device_has_verified_chat_prepare_capability,
    prepare_verified_private_chat,
    should_prepare_operator_chat,
    verify_hub_contact_credential,
    verify_prepared_chat_snapshot,
)

logger = logging.getLogger("agent_server.wechat_operator_relay")

DEFAULT_OPERATOR_RELAY_CONFIG: dict[str, Any] = {
    "enabled": False,
    "operator_id": "",
    "operator_display_name": "",
    "operator_wechat_id": "",
    "binding_state": "unbound",
    "identity_confidence": "unverified",
    "stable_contact_id_verified": False,
    "allow_simulated_identity": False,
    "relay_binding_version": 1,
    "default_handle_ttl_sec": 86400,
    "quote_routing_enabled": False,
}

_CMD_TAKEOVER_RE = re.compile(r"^\s*接管[\s\u3000]*(\d{1,6})[\s\u3000。.！!]*$")
_CMD_HISTORY_RE = re.compile(r"^\s*(?:记录|纪录)[\s\u3000]*(\d{1,6})(?:[\s\u3000]+(?:第)?(\d{1,4})页?)?[\s\u3000。.！!]*$")
_CMD_RELEASE_RE = re.compile(r"^\s*交还[\s\u3000]*(\d{1,6})[\s\u3000。.！!]*$")
_CMD_REPLY_RE = re.compile(
    r"^\s*回[\s\u3000]*([0-9０-９]{1,6})(?:[\s\u3000]*[,，:：、][\s\u3000]*|[\s\u3000]+|(?=[\u4e00-\u9fff]))(.+?)\s*$",
    re.DOTALL,
)
_CMD_PAIRING_RE = re.compile(r"^\s*绑定[\s\u3000]+([A-Za-z0-9]{4,16})\s*$")
_MALFORMED_CMD_PREFIX_RE = re.compile(r"^(?:接管|交还|记录|纪录|绑定|回(?:[\s\u3000,，:：、]*\d|$))")
_OPERATOR_CMD_GLYPH_TRANSLATION = str.maketrans(
    {
        "０": "0",
        "１": "1",
        "２": "2",
        "３": "3",
        "４": "4",
        "５": "5",
        "６": "6",
        "７": "7",
        "８": "8",
        "９": "9",
        "［": "[",
        "］": "]",
        "還": "还",
        "錄": "录",
        "録": "录",
        "記": "记",
        "紀": "纪",
        "綁": "绑",
        "頁": "页",
    }
)


def _normalize_operator_command_glyphs(raw: str) -> str:
    return (raw or "").translate(_OPERATOR_CMD_GLYPH_TRANSLATION)
_LOOP_SUPPRESSION_WINDOW_SEC = 300
_OPERATOR_RECEIPT_MAX_UTF16_UNITS = _UI_TREE_MAX_UTF16_UNITS - 1
_GROUP_TITLE_SUFFIX_RE = re.compile(r"[\(（]\d+[\)）]$")
_HISTORY_GAP_LABELS: dict[str, str] = {
    "pre_binding_history_unavailable": "绑定前",
    "device_offline_gap": "离线",
    "notification_truncated_160": "通知截断",
    "non_text_media_omitted": "非文本",
    "no_persisted_inbound_events": "无持久化",
    "older_events_beyond_window": "超窗旧记录",
}
_RECEIPT_LOCKS: dict[str, asyncio.Lock] = {}
@dataclass
class _SerialLockState:
    lock: asyncio.Lock
    owner_task: asyncio.Task[Any] | None = None
    depth: int = 0


_ISSUE_HANDLE_LOCKS: weakref.WeakKeyDictionary[asyncio.AbstractEventLoop, dict[str, _SerialLockState]] = (
    weakref.WeakKeyDictionary()
)


@asynccontextmanager
async def issue_relay_handle_serial_lock(subscription_key: str):
    """Serialize per-subscription operations while allowing reentrancy only within the owning task."""
    loop = asyncio.get_running_loop()
    loop_locks = _ISSUE_HANDLE_LOCKS.setdefault(loop, {})
    state = loop_locks.get(subscription_key)
    if state is None:
        state = _SerialLockState(lock=asyncio.Lock())
        loop_locks[subscription_key] = state
    current_task = asyncio.current_task()
    if current_task is not None and state.owner_task is current_task:
        state.depth += 1
        try:
            yield
        finally:
            state.depth -= 1
        return
    async with state.lock:
        state.owner_task = current_task
        state.depth = 1
        try:
            yield
        finally:
            state.depth = 0
            state.owner_task = None


@asynccontextmanager
async def _locked_subscription_session(db, sub_id: str):
    dialect = db.engine.dialect.name
    if dialect == "sqlite":
        async with issue_relay_handle_serial_lock(f"{id(db)}:{sub_id}"):
            async with db.session_factory() as session:
                await session.execute(text("BEGIN IMMEDIATE"))
                sub = (
                    await session.execute(
                        select(ServiceSubscription)
                        .where(ServiceSubscription.id == sub_id)
                        .execution_options(populate_existing=True)
                    )
                ).scalar_one_or_none()
                yield session, sub
    else:
        async with db.session_factory() as session:
            sub = (
                await session.execute(
                    select(ServiceSubscription)
                    .where(ServiceSubscription.id == sub_id)
                    .execution_options(populate_existing=True)
                    .with_for_update()
                )
            ).scalar_one_or_none()
            yield session, sub


@asynccontextmanager
async def _receipt_serial_lock(sub_id: str, source_msg_id: str):
    clean_src = (source_msg_id or "").strip()
    if not clean_src:
        yield
        return
    key = f"{sub_id}:{clean_src}"
    lock = _RECEIPT_LOCKS.setdefault(key, asyncio.Lock())
    async with lock:
        yield


def parse_pairing_code(text: str) -> str | None:
    m = _CMD_PAIRING_RE.match(text or "")
    return m.group(1).strip().upper() if m else None


def _pairing_timestamp(dt: datetime | None) -> str | None:
    # Keep SQLite UTC timestamps unambiguous for Date.parse in both clients.
    value = _as_utc(dt)
    return value.astimezone(timezone.utc).isoformat() if value is not None else None


def serialize_operator_pairing(row: WeChatCsOperatorPairing) -> dict[str, Any]:
    return {
        "id": row.id,
        "subscription_id": row.subscription_id,
        "pairing_code_masked": row.pairing_code_masked,
        "binding_version": int(row.binding_version or 1),
        "relay_binding_version": int(getattr(row, "relay_binding_version", 1) or 1),
        "expected_operator_display_name": row.expected_operator_display_name,
        "expected_operator_wechat_id": redact_sensitive_text(row.expected_operator_wechat_id),
        "status": row.status,
        "observed_sender_name": row.observed_sender_name,
        "observed_sender_wechat_id": redact_sensitive_text(row.observed_sender_wechat_id),
        "observed_stable_contact_key": row.observed_stable_contact_key,
        "observed_device_id": row.observed_device_id,
        "observed_clone_slot": row.observed_clone_slot,
        "observed_identity_confidence": row.observed_identity_confidence,
        "real_device_verified": row.observed_identity_confidence == "verified_device",
        "verification_gap": row.verification_gap,
        "test_notice_id": row.test_notice_id,
        "test_notice_status": row.test_notice_status,
        "expires_at": _pairing_timestamp(row.expires_at),
        "verified_at": _pairing_timestamp(row.verified_at),
        "confirmed_at": _pairing_timestamp(row.confirmed_at),
        "created_at": _pairing_timestamp(row.created_at),
        "updated_at": _pairing_timestamp(row.updated_at),
    }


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
    merged["stable_contact_id_verified"] = bool(merged.get("stable_contact_id_verified", False))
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


def serialize_issued_relay_handle(
    row: WeChatCsRelaySession,
    *,
    sub: ServiceSubscription,
    cust: WeChatCsCustomer | None,
) -> dict[str, Any]:
    """Serializes an issued relay handle enriched with verified DB customer identity and bound_device_id."""
    payload = serialize_relay_session(row)
    actual_bv = int(getattr(sub, "binding_version", 1) or 1)
    cust_stable = (getattr(cust, "stable_contact_id", "") or "").strip() if cust is not None else ""
    cust_stable_bv = int(getattr(cust, "stable_contact_binding_version", 0) or 0) if cust is not None else 0
    is_verified_stable = bool(
        cust is not None
        and getattr(cust, "stable_contact_verified", False)
        and cust_stable
        and cust_stable_bv == actual_bv
    )
    payload["bound_device_id"] = (getattr(sub, "bound_device_id", "") or "").strip()
    payload["stable_contact_id"] = cust_stable if is_verified_stable else ""
    payload["stable_contact_verified"] = is_verified_stable
    payload["stable_contact_binding_version"] = cust_stable_bv if is_verified_stable else 0
    payload["customer_ref"] = f"stable:{cust_stable}" if is_verified_stable else ""
    return payload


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
    stable_contact_id: str = "",
    stable_contact_id_verified: bool = False,
    from_authenticated_device_ws: bool = False,
) -> tuple[bool, str, str, str]:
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
    clean_stable = (stable_contact_id or "").strip()
    if not expected_wxid:
        return False, "OPERATOR_WECHAT_ID_UNCONFIGURED", "未配置可核验的操作员微信号标识，禁止仅凭昵称放行", "unverified"

    clean_conf = (identity_confidence or "unverified").strip()
    if not from_authenticated_device_ws and (clean_conf == "verified_device" or stable_contact_id_verified):
        return False, "DEVICE_WS_EVIDENCE_REQUIRED", "真机身份证据仅允许通过已认证设备 WebSocket 上报，拒绝通用注入", "unverified"

    if cfg["identity_confidence"] == "verified_device":
        if clean_conf != "verified_device":
            return False, "OPERATOR_IDENTITY_UNVERIFIED", "当前绑定经理需通过已核实真机稳定联系人身份执行命令", clean_conf
        if not cfg["stable_contact_id_verified"]:
            return False, "STABLE_CONTACT_ID_UNKNOWN", "经理绑定缺少已核实稳定联系人状态，未知状态禁止放行", clean_conf
        if not stable_contact_id_verified or not clean_stable:
            return False, "STABLE_CONTACT_ID_UNKNOWN", "当前命令缺少稳定联系人微信号实证，未知状态阻止放行", clean_conf
        if clean_stable != expected_wxid or (clean_wxid and clean_wxid != expected_wxid):
            return False, "OPERATOR_IDENTITY_MISMATCH", "当前联系人稳定微信号与已绑定经理不一致，已阻断命令", "unverified"
        return True, "", "", "verified_device"

    if not clean_wxid:
        return False, "OPERATOR_WECHAT_ID_MISSING", "缺少发送者微信号标识，禁止仅凭显示名放行", "unverified"
    if clean_wxid != expected_wxid:
        return False, "OPERATOR_IDENTITY_MISMATCH", "发送者微信号与已绑定操作员不一致，疑似未授权或伪造显示名", "unverified"

    if clean_conf == "verified_device":
        return False, "BINDING_NOT_DEVICE_VERIFIED", "当前操作员绑定记录未经真机核验，拒绝真机级放行", clean_conf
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

    norm_raw = _normalize_operator_command_glyphs(raw)
    norm_stripped = norm_raw.strip()

    m = _CMD_TAKEOVER_RE.match(norm_raw)
    if m:
        return {"kind": "takeover", "handle_code": m.group(1), "body": "", "error_code": ""}

    m = _CMD_HISTORY_RE.match(norm_raw)
    if m:
        page_num = max(1, int(m.group(2) or 1))
        return {"kind": "history", "handle_code": m.group(1), "body": "", "page": page_num, "error_code": ""}

    m = _CMD_RELEASE_RE.match(norm_raw)
    if m:
        return {"kind": "release", "handle_code": m.group(1), "body": "", "error_code": ""}

    m = _CMD_REPLY_RE.match(raw)
    if m:
        return {
            "kind": "reply",
            "handle_code": _normalize_operator_command_glyphs(m.group(1)),
            "body": m.group(2).strip(),
            "error_code": "",
        }

    if _MALFORMED_CMD_PREFIX_RE.match(norm_stripped):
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
    await cancel_customer_forwards(session, subscription_id)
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
    ws_hub=None,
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
    if allow_simulated_identity is not None:
        if bool(allow_simulated_identity) and settings.is_prod:
            raise ValueError("SIMULATED_IDENTITY_FORBIDDEN: 生产环境严禁启用模拟身份认证")
        updated["allow_simulated_identity"] = bool(allow_simulated_identity)

    if updated["enabled"] or binding_state == "bound":
        if (sub.channel_type or "device_wechat") != "device_wechat":
            raise ValueError("CHANNEL_NOT_ENABLED: 当前通道不支持客户经理功能")
        sub_exp = _as_utc(sub.expires_at)
        if sub.status != "active" or (sub_exp is not None and sub_exp < utcnow()):
            raise ValueError("SUBSCRIPTION_INACTIVE: 当前客服订阅已暂停或过期")
        owner = await session.get(User, sub.user_id)
        if owner is None or owner.status != "active":
            raise ValueError("USER_INACTIVE: 当前账号状态异常")

    had_existing_operator = bool(
        cur["operator_id"]
        or cur["operator_wechat_id"]
        or cur["operator_display_name"]
        or cur.get("identity_confidence") == "verified_device"
        or cur.get("stable_contact_id_verified")
    )
    operator_account_changed = (
        updated["operator_id"] != cur["operator_id"]
        or updated["operator_wechat_id"] != cur["operator_wechat_id"]
        or updated["operator_display_name"] != cur["operator_display_name"]
    )
    if binding_state is not None:
        if binding_state not in ("unbound", "bound", "revoked"):
            raise ValueError(f"Unsupported binding_state: {binding_state}")
        updated["binding_state"] = binding_state
    if identity_confidence is not None:
        if identity_confidence not in ("unverified", "simulated", "verified_device"):
            raise ValueError(f"Unsupported identity_confidence: {identity_confidence}")
        if identity_confidence == "verified_device" and (
            operator_account_changed or cur.get("identity_confidence") != "verified_device"
        ):
            raise ValueError("DEVICE_VERIFICATION_REQUIRED: 禁止通过控制台接口自报 verified_device，必须由设备端配对与联系人证据核验")
        updated["identity_confidence"] = identity_confidence

    if operator_account_changed:
        updated["stable_contact_id_verified"] = False
        if identity_confidence == "simulated" and updated.get("allow_simulated_identity") and not settings.is_prod:
            updated["identity_confidence"] = "simulated"
        else:
            updated["identity_confidence"] = "unverified"
            if had_existing_operator or binding_state != "bound":
                updated["binding_state"] = "revoked" if binding_state == "revoked" else "unbound"
    elif updated.get("binding_state") in ("unbound", "revoked"):
        updated["stable_contact_id_verified"] = False
        updated["identity_confidence"] = "unverified"
    elif updated.get("identity_confidence") != "verified_device":
        updated["stable_contact_id_verified"] = False

    if updated.get("identity_confidence") == "simulated" and not updated.get("allow_simulated_identity"):
        updated["identity_confidence"] = "unverified"
    if had_existing_operator and operator_account_changed and updated.get("identity_confidence") == "unverified" and updated.get("binding_state") == "bound":
        updated["binding_state"] = "unbound"
    if default_handle_ttl_sec is not None:
        updated["default_handle_ttl_sec"] = max(60, int(default_handle_ttl_sec))
    updated["quote_routing_enabled"] = False

    binding_changed = (
        operator_account_changed
        or updated["binding_state"] != cur["binding_state"]
        or updated["identity_confidence"] != cur["identity_confidence"]
        or bool(updated["stable_contact_id_verified"]) != bool(cur.get("stable_contact_id_verified", False))
        or updated["enabled"] != cur["enabled"]
    )
    invalidated = 0
    if binding_changed:
        updated["relay_binding_version"] = int(cur["relay_binding_version"]) + 1
        invalidated = await invalidate_relay_handles_for_binding(
            session,
            subscription_id=sub.id,
            reason="操作员绑定已变更，旧短号句柄已作废",
        )
        stale_pairings = list(
            (
                await session.execute(
                    select(WeChatCsOperatorPairing).where(
                        WeChatCsOperatorPairing.subscription_id == sub.id,
                        WeChatCsOperatorPairing.status.in_(("pending", "device_verified", "blocked_unverified")),
                    )
                )
            ).scalars().all()
        )
        now = utcnow()
        for pairing_row in stale_pairings:
            pairing_row.status = "invalidated"
            pairing_row.updated_at = now
        if ws_hub is not None:
            ws_hub.clear_wechat_verifications(subscription_id=sub.id, live_role="operator")

    channel_cfg = dict(sub.channel_config_json or {})
    channel_cfg["operator_relay"] = updated
    if binding_changed:
        prev_perm = channel_cfg.get("permanent_verifications")
        if isinstance(prev_perm, dict):
            contacts_map = {
                k: v
                for k, v in dict(prev_perm.get("contacts") or {}).items()
                if not (isinstance(v, dict) and v.get("live_role") == "operator")
            }
            updated_perm = dict(prev_perm)
            updated_perm["contacts"] = contacts_map
            channel_cfg["permanent_verifications"] = updated_perm
    sub.channel_config_json = channel_cfg
    sub.updated_at = utcnow()
    await session.flush()
    return updated, binding_changed, invalidated


async def _resolve_verified_customer_by_stable_id(
    session: AsyncSession,
    *,
    sub: ServiceSubscription,
    target_stable: str,
    customer_name: str = "",
) -> WeChatCsCustomer:
    rows = list(
        (
            await session.execute(
                select(WeChatCsCustomer).where(
                    WeChatCsCustomer.subscription_id == sub.id,
                    WeChatCsCustomer.stable_contact_id == target_stable,
                )
            )
        ).scalars().all()
    )
    if len(rows) > 1:
        raise ValueError(f"AMBIGUOUS_CUSTOMER: 存在多条微信号为 {target_stable} 的客户记录")
    if not rows:
        raise ValueError(
            "CUSTOMER_IDENTITY_UNVERIFIED: 未找到当前绑定下已核实该稳定微信号的客户记录，不可回落昵称或新建未核验客户"
        )
    cust = rows[0]
    actual_bv = int(sub.binding_version or 1)
    if not bool(getattr(cust, "stable_contact_verified", False)):
        raise ValueError("CUSTOMER_IDENTITY_UNVERIFIED: 目标客户稳定身份尚未通过真机核验，禁止按稳定标识签发")
    cust_bv = int(getattr(cust, "stable_contact_binding_version", 0) or 0)
    if cust_bv != actual_bv:
        raise ValueError(
            f"CUSTOMER_BINDING_VERSION_MISMATCH: 客户身份核验版本(v{cust_bv})与当前账号绑定版本(v{actual_bv})不一致，请重新核验"
        )
    cust_key = (getattr(cust, "customer_key", "") or "").strip()
    if cust_key and cust_key != f"wxid:{target_stable}":
        raise ValueError("CUSTOMER_IDENTITY_CONFLICT: 客户稳定标识记录不一致")
    cname = (customer_name or "").strip()
    if cname and cust.customer_name.strip().lower() != cname.lower():
        raise ValueError(
            f"CUSTOMER_TARGET_MISMATCH: 目标名称「{cname}」与微信号 {target_stable} 已核实客户「{cust.customer_name}」不符"
        )
    return cust


async def issue_relay_handle(
    session: AsyncSession,
    *,
    sub: ServiceSubscription,
    customer_name: str = "",
    customer_ref: str = "",
    stable_contact_id: str = "",
    is_group: bool = False,
    round_seq_hint: int | None = None,
    ttl_sec: int | None = None,
    client_request_id: str = "",
    pause_customer: bool = False,
    reason: str = "",
    expected_binding_version: int | None = None,
    expected_device_id: str | None = None,
    expected_relay_binding_version: int | None = None,
) -> WeChatCsRelaySession:
    """
    Issues a fresh, monotonic, never-reused short-code handle (e.g. `037`) for one
    `(subscription, customer)` round. Never reuses released or invalidated codes!
    Optionally pauses the customer immediately (for external SuperBots handoff).
    """
    bind = session.get_bind()
    dialect = bind.dialect.name if bind is not None else ""
    if dialect == "sqlite" and not session.in_transaction():
        await session.execute(text("BEGIN IMMEDIATE"))

    lock_stmt = (
        select(ServiceSubscription)
        .where(ServiceSubscription.id == sub.id)
        .execution_options(populate_existing=True)
    )
    if dialect != "sqlite":
        lock_stmt = lock_stmt.with_for_update()
    locked_sub = (await session.execute(lock_stmt)).scalar_one_or_none()
    if locked_sub is None:
        raise ValueError("SUBSCRIPTION_NOT_FOUND: 客服订阅不存在")
    sub = locked_sub

    actual_bv = int(sub.binding_version or 1)
    actual_device_id = (sub.bound_device_id or "").strip()
    cfg = get_operator_relay_config(sub)
    actual_relay_bv = int(cfg["relay_binding_version"])

    if expected_binding_version is not None and actual_bv != int(expected_binding_version):
        raise ValueError(
            f"BINDING_VERSION_MISMATCH: 账号绑定版本已变更（期望 v{expected_binding_version}，当前 v{actual_bv}）"
        )
    if expected_device_id is not None and actual_device_id != expected_device_id.strip():
        raise ValueError(
            f"DEVICE_MISMATCH: 绑定设备已变更（期望 {expected_device_id.strip() or '(空)'}，当前 {actual_device_id or '(空)'}）"
        )
    if expected_relay_binding_version is not None and actual_relay_bv != int(expected_relay_binding_version):
        raise ValueError(
            f"RELAY_BINDING_MISMATCH: 客户经理绑定版本已变更（期望 v{expected_relay_binding_version}，当前 v{actual_relay_bv}）"
        )

    now = utcnow()
    exp_sub = _as_utc(sub.expires_at)
    if sub.status != "active" or (exp_sub is not None and exp_sub < now):
        raise ValueError("SUBSCRIPTION_INACTIVE: 当前客服订阅已暂停或过期")

    if not cfg["enabled"]:
        raise ValueError("OPERATOR_RELAY_DISABLED: 人工微信中继功能默认关闭")
    if cfg["binding_state"] != "bound" or not cfg["operator_id"]:
        raise ValueError("OPERATOR_UNBOUND: 请先完成经理微信号配对核验并确认测试提醒实收")
    eff_conf = cfg["identity_confidence"]
    if eff_conf == "unverified":
        raise ValueError("OPERATOR_IDENTITY_UNVERIFIED: 经理微信身份尚未核验通过，禁止签发短号")
    if eff_conf == "simulated" and (not cfg["allow_simulated_identity"] or settings.is_prod):
        raise ValueError("SIMULATED_IDENTITY_FORBIDDEN: 模拟身份仅可在显式隔离测试环境使用")

    try:
        ref_stable = parse_customer_ref(customer_ref)
        clean_stable = (stable_contact_id or "").strip()
        if clean_stable and not is_valid_wechat_id(clean_stable):
            raise CustomerIdentityConflictError("INVALID_STABLE_CONTACT_ID: stable_contact_id 格式无效")
        if ref_stable and clean_stable and ref_stable != clean_stable:
            raise CustomerIdentityConflictError("CUSTOMER_REF_MISMATCH: customer_ref 与 stable_contact_id 不一致")
    except CustomerIdentityConflictError as exc:
        raise ValueError(str(exc)) from exc

    target_stable = ref_stable or clean_stable
    cname = (customer_name or "").strip()

    clean_req_id = (client_request_id or "").strip()
    if clean_req_id:
        existing = (
            await session.execute(
                select(WeChatCsRelaySession)
                .where(
                    WeChatCsRelaySession.subscription_id == sub.id,
                    WeChatCsRelaySession.client_request_id == clean_req_id,
                )
                .order_by(WeChatCsRelaySession.round_seq.desc())
                .limit(1)
            )
        ).scalar_one_or_none()
        if existing is not None:
            if (
                int(existing.binding_version or 1) != actual_bv
                or int(existing.relay_binding_version or 1) != actual_relay_bv
                or (existing.operator_id or "") != cfg["operator_id"]
            ):
                raise ValueError(
                    "STALE_IDEMPOTENCY_HANDLE: 原短号对应的账号或客户经理绑定已变更，请使用新的 client_request_id 重新签发"
                )
            exp_handle = _as_utc(existing.expires_at)
            if existing.status not in ("pending_takeover", "active_takeover") or (
                exp_handle is not None and exp_handle < now
            ):
                raise ValueError(
                    "STALE_IDEMPOTENCY_HANDLE: 原短号已撤销、交还、过期或已失效，不可再作为有效签发返回"
                )
            existing_cust = await session.get(WeChatCsCustomer, existing.customer_id)
            if existing_cust is None or existing_cust.subscription_id != sub.id:
                raise ValueError("IDEMPOTENCY_TARGET_CONFLICT: 原短号关联客户记录不存在或归属异常")
            if existing.status == "active_takeover":
                if (
                    not existing_cust.human_takeover
                    or (existing_cust.assigned_owner or "").strip() != f"human:{cfg['operator_id']}"
                    or int(existing.takeover_version or 0) != int(existing_cust.takeover_version or 0)
                ):
                    raise ValueError("STALE_IDEMPOTENCY_HANDLE: 原短号接管状态已变更或已交还，不可继续返回")
            if target_stable:
                verified_cust = await _resolve_verified_customer_by_stable_id(
                    session,
                    sub=sub,
                    target_stable=target_stable,
                    customer_name=cname,
                )
                if verified_cust.id != existing.customer_id:
                    raise ValueError("IDEMPOTENCY_CONFLICT: client_request_id 已被其他客户占用，禁止复用")
            else:
                if cname and existing_cust.customer_name.strip().lower() != cname.lower():
                    raise ValueError("IDEMPOTENCY_CONFLICT: client_request_id 已被其他客户占用，禁止复用")
                dup_cust, match_cnt = await check_duplicate_customer_name(
                    session, subscription_id=sub.id, customer_name=existing_cust.customer_name
                )
                if dup_cust:
                    raise ValueError(
                        f"AMBIGUOUS_CUSTOMER: 存在 {match_cnt} 位同名客户「{existing_cust.customer_name}」，禁止按昵称复用短号，请使用 customer_ref='stable:'+微信号"
                    )
            return existing

    ev_pause_origin: WeChatCsInboundEvent | None = None
    prior_human_takeover = False
    try:
        if target_stable:
            cust = await _resolve_verified_customer_by_stable_id(
                session,
                sub=sub,
                target_stable=target_stable,
                customer_name=cname,
            )
            prior_human_takeover = bool(cust.human_takeover)
            if is_group and not cust.is_group:
                cust.is_group = True
            if pause_customer:
                from app.services.wechat_cs_channel import apply_customer_takeover_or_release

                cust, _, ev_pause_origin = await apply_customer_takeover_or_release(
                    session,
                    sub=sub,
                    customer_id=cust.id,
                    customer_name=cust.customer_name,
                    enabled=True,
                    reason=reason.strip() or "转交客户经理处理（等待接管）",
                    operator=cfg["operator_id"],
                    actor="external_agent",
                    is_group=bool(cust.is_group),
                )
        else:
            cust = await get_or_create_customer(
                session,
                sub=sub,
                customer_name=cname,
                is_group=is_group,
            )
            prior_human_takeover = bool(cust.human_takeover)
            if pause_customer:
                from app.services.wechat_cs_channel import apply_customer_takeover_or_release

                cust, _, ev_pause_origin = await apply_customer_takeover_or_release(
                    session,
                    sub=sub,
                    customer_id=cust.id,
                    customer_name=cust.customer_name,
                    enabled=True,
                    reason=reason.strip() or "转交客户经理处理（等待接管）",
                    operator=cfg["operator_id"],
                    actor="external_agent",
                    is_group=bool(cust.is_group),
                )
    except (AmbiguousCustomerError, CustomerIdentityConflictError) as exc:
        raise ValueError(str(exc)) from exc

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
    row = WeChatCsRelaySession(
        subscription_id=sub.id,
        user_id=sub.user_id,
        round_seq=next_seq,
        handle_code=handle_code,
        client_request_id=clean_req_id,
        customer_id=cust.id,
        customer_name=cust.customer_name,
        operator_id=cfg["operator_id"],
        binding_version=actual_bv,
        relay_binding_version=actual_relay_bv,
        takeover_version=int(cust.takeover_version or 0),
        status="pending_takeover",
        identity_confidence=eff_conf,
        expires_at=now + timedelta(seconds=eff_ttl),
    )
    session.add(row)
    await session.flush()
    if pause_customer and ev_pause_origin is not None:
        ev_pause_origin.meta_json = {
            **dict(ev_pause_origin.meta_json or {}),
            "relay_pause_origin": True,
            "paused_from_idle": not prior_human_takeover,
            "prior_human_takeover": prior_human_takeover,
            "relay_handle_id": row.id,
            "relay_handle_code": handle_code,
            "relay_client_request_id": clean_req_id,
            "operator_id": cfg["operator_id"],
            "binding_version": actual_bv,
            "relay_binding_version": actual_relay_bv,
            "bound_device_id": actual_device_id,
        }
        await session.flush()
    return row


async def cancel_pending_relay_handle(
    session: AsyncSession,
    *,
    sub: ServiceSubscription,
    handle_code: str,
    client_request_id: str,
    customer_ref: str,
    expected_device_id: str,
    expected_binding_version: int,
    expected_relay_binding_version: int,
    expected_takeover_version: int,
) -> tuple[WeChatCsRelaySession, WeChatCsCustomer, ServiceSubscription, bool]:
    """
    Precisely cancels a `pending_takeover` relay handle and its matching `pause_customer=True`
    pause ONLY when every identity, binding, version, status, and notification guard matches.
    Returns `(row, cust, locked_sub, already_cancelled)`.
    """
    from app.services.wechat_cs_channel import append_channel_event, apply_customer_takeover_or_release

    clean_handle = (handle_code or "").strip()
    if not clean_handle:
        raise ValueError("HANDLE_CODE_REQUIRED: 缺少待撤销的 handle_code")
    clean_req_id = (client_request_id or "").strip()
    if not clean_req_id:
        raise ValueError("CLIENT_REQUEST_ID_REQUIRED: 缺少签发对应的 client_request_id")
    clean_ref = (customer_ref or "").strip()
    if not clean_ref.startswith("stable:"):
        raise ValueError("CUSTOMER_REF_STABLE_REQUIRED: cancel-pending 仅允许使用 customer_ref='stable:'+已核实微信号")
    try:
        target_stable = parse_customer_ref(clean_ref)
    except CustomerIdentityConflictError as exc:
        raise ValueError(str(exc)) from exc
    if not target_stable:
        raise ValueError("CUSTOMER_REF_STABLE_REQUIRED: customer_ref 必须包含有效微信号")
    clean_expected_dev = (expected_device_id or "").strip()
    if not clean_expected_dev:
        raise ValueError("DEVICE_ID_REQUIRED: 缺少 expected_device_id")

    bind = session.get_bind()
    dialect = bind.dialect.name if bind is not None else ""
    if dialect == "sqlite" and not session.in_transaction():
        await session.execute(text("BEGIN IMMEDIATE"))

    lock_stmt = (
        select(ServiceSubscription)
        .where(ServiceSubscription.id == sub.id)
        .execution_options(populate_existing=True)
    )
    if dialect != "sqlite":
        lock_stmt = lock_stmt.with_for_update()
    locked_sub = (await session.execute(lock_stmt)).scalar_one_or_none()
    if locked_sub is None:
        raise ValueError("SUBSCRIPTION_NOT_FOUND: 客服订阅不存在")
    sub = locked_sub

    now = utcnow()
    exp_sub = _as_utc(sub.expires_at)
    if sub.status != "active" or (exp_sub is not None and exp_sub < now):
        raise ValueError("SUBSCRIPTION_INACTIVE: 当前客服订阅已暂停或过期")
    if (sub.channel_type or "device_wechat") != "device_wechat":
        raise ValueError("CHANNEL_NOT_ENABLED: 当前通道不支持客户经理功能")

    actual_bv = int(sub.binding_version or 1)
    actual_device_id = (sub.bound_device_id or "").strip()
    cfg = get_operator_relay_config(sub)
    actual_relay_bv = int(cfg["relay_binding_version"])

    if not actual_device_id:
        raise ValueError("DEVICE_UNBOUND: 当前客服订阅未绑定专属设备")
    if actual_bv != int(expected_binding_version):
        raise ValueError(
            f"BINDING_VERSION_MISMATCH: 账号绑定版本已变更（期望 v{expected_binding_version}，当前 v{actual_bv}）"
        )
    if actual_device_id != clean_expected_dev:
        raise ValueError(
            f"DEVICE_MISMATCH: 绑定设备已变更（期望 {clean_expected_dev}，当前 {actual_device_id}）"
        )
    if actual_relay_bv != int(expected_relay_binding_version):
        raise ValueError(
            f"RELAY_BINDING_MISMATCH: 客户经理绑定版本已变更（期望 v{expected_relay_binding_version}，当前 v{actual_relay_bv}）"
        )

    if not cfg["enabled"]:
        raise ValueError("OPERATOR_RELAY_DISABLED: 人工微信中继功能默认关闭")
    if cfg["binding_state"] != "bound" or not cfg["operator_id"]:
        raise ValueError("OPERATOR_UNBOUND: 人工微信尚未完成核验绑定")
    eff_conf = cfg["identity_confidence"]
    if eff_conf == "unverified":
        raise ValueError("OPERATOR_IDENTITY_UNVERIFIED: 经理微信身份尚未核验通过")
    if eff_conf == "simulated" and (not cfg["allow_simulated_identity"] or settings.is_prod):
        raise ValueError("SIMULATED_IDENTITY_FORBIDDEN: 模拟身份仅可在显式隔离测试环境使用")

    cust = await _resolve_verified_customer_by_stable_id(
        session,
        sub=sub,
        target_stable=target_stable,
    )
    cust_stmt = (
        select(WeChatCsCustomer)
        .where(WeChatCsCustomer.id == cust.id)
        .execution_options(populate_existing=True)
    )
    if dialect != "sqlite":
        cust_stmt = cust_stmt.with_for_update()
    locked_cust = (await session.execute(cust_stmt)).scalar_one_or_none()
    if locked_cust is None or locked_cust.subscription_id != sub.id:
        raise ValueError("CUSTOMER_NOT_FOUND: 客户记录不存在")
    cust = locked_cust

    row_stmt = (
        select(WeChatCsRelaySession)
        .where(
            WeChatCsRelaySession.subscription_id == sub.id,
            WeChatCsRelaySession.handle_code == clean_handle,
        )
        .execution_options(populate_existing=True)
        .limit(1)
    )
    if dialect != "sqlite":
        row_stmt = row_stmt.with_for_update()
    row = (await session.execute(row_stmt)).scalar_one_or_none()
    if row is None:
        raise ValueError(f"HANDLE_NOT_FOUND: 短号 {clean_handle} 不存在")
    if (row.client_request_id or "").strip() != clean_req_id:
        raise ValueError("CLIENT_REQUEST_ID_MISMATCH: client_request_id 与待撤销短号不匹配")
    if row.customer_id != cust.id:
        raise ValueError("CUSTOMER_TARGET_MISMATCH: customer_ref 与待撤销短号归属客户不匹配")
    if (row.operator_id or "") != cfg["operator_id"]:
        raise ValueError("HANDLE_OPERATOR_MISMATCH: 短号归属操作员与当前绑定经理不一致")
    if int(row.binding_version or 1) != actual_bv or int(row.relay_binding_version or 1) != actual_relay_bv:
        raise ValueError("BINDING_VERSION_MISMATCH: 短号所属绑定版本与当前状态不一致")
    if int(row.takeover_version or 0) != int(expected_takeover_version):
        raise ValueError(
            f"TAKEOVER_VERSION_MISMATCH: 短号接管版本不匹配（期望 v{expected_takeover_version}，短号记录 v{int(row.takeover_version or 0)}）"
        )

    other_sessions = list(
        (
            await session.execute(
                select(WeChatCsRelaySession).where(
                    WeChatCsRelaySession.subscription_id == sub.id,
                    WeChatCsRelaySession.customer_id == cust.id,
                    WeChatCsRelaySession.id != row.id,
                    WeChatCsRelaySession.status.in_(("active_takeover", "pending_takeover")),
                )
            )
        ).scalars().all()
    )
    for other in other_sessions:
        if other.status == "active_takeover":
            raise ValueError(f"ACTIVE_TAKEOVER_EXISTS: 客户当前存在正式接管短号 {other.handle_code}，不可撤销")
        other_exp = _as_utc(other.expires_at)
        if int(other.round_seq or 0) > int(row.round_seq or 0) and (other_exp is None or other_exp >= now):
            raise ValueError(f"NEWER_PENDING_HANDLE_EXISTS: 客户存在更新的待接管短号 {other.handle_code}，不可撤销旧轮次")

    if row.status == "cancelled_pending":
        if cust.human_takeover or int(cust.takeover_version or 0) != int(row.takeover_version or 0) + 1:
            raise ValueError("HANDLE_STATE_CHANGED: 客户接管状态在撤销后已发生变更，禁止按幂等重试放行")
        return row, cust, sub, True

    if row.status == "active_takeover":
        raise ValueError(f"HANDLE_ALREADY_ACCEPTED: 短号 {clean_handle} 已被经理正式接管，禁止通过 cancel-pending 释放")
    if row.status != "pending_takeover":
        raise ValueError(f"HANDLE_NOT_PENDING: 短号 {clean_handle} 当前状态为 {row.status}，不可撤销")

    exp_handle = _as_utc(row.expires_at)
    if exp_handle is not None and exp_handle < now:
        raise ValueError(f"HANDLE_EXPIRED: 短号 {clean_handle} 已过期，不可撤销")

    if not cust.human_takeover:
        raise ValueError("CUSTOMER_NOT_PAUSED: 客户当前未处于人工接管暂停状态，无需撤销")
    if (cust.assigned_owner or "").strip() != f"human:{cfg['operator_id']}":
        raise ValueError("TAKEOVER_OWNER_MISMATCH: 当前客户接管责任人与短号绑定经理不一致，不可撤销")
    if int(cust.takeover_version or 0) != int(expected_takeover_version):
        raise ValueError(
            f"TAKEOVER_VERSION_MISMATCH: 客户当前接管版本已变更（期望 v{expected_takeover_version}，当前 v{int(cust.takeover_version or 0)}）"
        )

    latest_takeover_ev = (
        await session.execute(
            select(WeChatCsInboundEvent)
            .where(
                WeChatCsInboundEvent.subscription_id == sub.id,
                WeChatCsInboundEvent.customer_id == cust.id,
                WeChatCsInboundEvent.event_type == "takeover_changed",
            )
            .order_by(WeChatCsInboundEvent.seq.desc())
            .limit(1)
        )
    ).scalar_one_or_none()
    ev_meta = dict(latest_takeover_ev.meta_json or {}) if latest_takeover_ev is not None else {}
    if (
        latest_takeover_ev is None
        or ev_meta.get("human_takeover") is not True
        or int(ev_meta.get("takeover_version") or -1) != int(expected_takeover_version)
        or ev_meta.get("relay_pause_origin") is not True
        or ev_meta.get("paused_from_idle") is not True
        or ev_meta.get("relay_handle_id") != row.id
        or ev_meta.get("relay_handle_code") != row.handle_code
        or ev_meta.get("relay_client_request_id") != clean_req_id
        or str(ev_meta.get("bound_device_id") or "") != actual_device_id
        or int(ev_meta.get("binding_version") or 0) != actual_bv
        or int(ev_meta.get("relay_binding_version") or 0) != actual_relay_bv
    ):
        raise ValueError(
            "HANDLE_PAUSE_ORIGIN_MISMATCH: 该接管状态并非由本次 issue(pause_customer=true) 从空闲态产生，禁止解除已有人工接管"
        )

    sent_notice = (
        await session.execute(
            select(WeChatCsOperatorMessage.id)
            .where(
                WeChatCsOperatorMessage.subscription_id == sub.id,
                WeChatCsOperatorMessage.direction == "outbound",
                func.trim(WeChatCsOperatorMessage.handle_code) == row.handle_code,
            )
            .limit(1)
        )
    ).scalar_one_or_none()
    if sent_notice is not None:
        raise ValueError(f"NOTICE_ALREADY_SENT: 短号 {row.handle_code} 已向经理发起提醒，为保安全拒绝自动撤销")

    op_cmd = (
        await session.execute(
            select(WeChatCsOperatorCommand.id)
            .where(
                WeChatCsOperatorCommand.subscription_id == sub.id,
                func.trim(WeChatCsOperatorCommand.handle_code) == row.handle_code,
            )
            .limit(1)
        )
    ).scalar_one_or_none()
    if op_cmd is not None:
        raise ValueError(f"OPERATOR_COMMAND_ALREADY_RECEIVED: 短号 {row.handle_code} 已有经理交互指令记录，拒绝自动撤销")

    cancel_extra_meta = {
        "cancelled_pending_handle": True,
        "relay_handle_id": row.id,
        "relay_handle_code": row.handle_code,
        "relay_client_request_id": clean_req_id,
        "cancelled_takeover_version": int(expected_takeover_version),
        "binding_version": actual_bv,
        "relay_binding_version": actual_relay_bv,
        "bound_device_id": actual_device_id,
    }
    cust, _, _ = await apply_customer_takeover_or_release(
        session,
        sub=sub,
        customer_name=cust.customer_name,
        customer_id=cust.id,
        enabled=False,
        reason=f"撤销待接管短号({row.handle_code})",
        operator=cfg["operator_id"],
        actor="external_agent",
        is_group=bool(cust.is_group),
        extra_meta=cancel_extra_meta,
    )
    row.status = "cancelled_pending"
    row.closed_at = now
    row.updated_at = now
    await append_channel_event(
        session,
        sub=sub,
        event_type="operator_relay_status",
        customer_name=cust.customer_name,
        customer_id=cust.id,
        is_group=bool(cust.is_group),
        direction="system",
        content_text=f"已撤销待接管短号 {row.handle_code}",
        meta_json={
            "action": "cancel_pending",
            "handle_id": row.id,
            "handle_code": row.handle_code,
            "client_request_id": clean_req_id,
            "operator_id": cfg["operator_id"],
            "takeover_version": int(cust.takeover_version or 0),
            "cancelled_takeover_version": int(expected_takeover_version),
            "binding_version": actual_bv,
            "relay_binding_version": actual_relay_bv,
            "bound_device_id": actual_device_id,
            "stable_contact_id": target_stable,
            "stable_contact_id_verified": True,
        },
    )
    await session.flush()
    return row, cust, sub, False


def is_relay_handle_active(
    row: WeChatCsRelaySession,
    *,
    sub: ServiceSubscription,
    cfg: dict[str, Any],
    cust: WeChatCsCustomer | None,
    now: datetime | None = None,
) -> bool:
    if not cfg["enabled"] or cfg["binding_state"] != "bound" or not cfg["operator_id"]:
        return False
    if row.status != "active_takeover":
        return False
    cur_now = now or utcnow()
    exp = _as_utc(row.expires_at)
    if exp is not None and exp < cur_now:
        return False
    if (row.operator_id or "") != cfg["operator_id"]:
        return False
    if int(row.binding_version or 1) != int(sub.binding_version or 1):
        return False
    if int(row.relay_binding_version or 1) != int(cfg["relay_binding_version"]):
        return False
    if cust is None or not cust.human_takeover:
        return False
    if (cust.assigned_owner or "").strip() != f"human:{cfg['operator_id']}":
        return False
    if int(row.takeover_version or 0) != int(cust.takeover_version or 0):
        return False
    return True


async def find_active_relay_handle_for_customer(
    session: AsyncSession,
    *,
    sub: ServiceSubscription,
    customer_id: str,
) -> WeChatCsRelaySession | None:
    cfg = get_operator_relay_config(sub)
    if not cfg["enabled"] or cfg["binding_state"] != "bound" or not cfg["operator_id"]:
        return None
    cust = await session.get(WeChatCsCustomer, customer_id)
    if cust is None or not cust.human_takeover or (cust.assigned_owner or "").strip() != f"human:{cfg['operator_id']}":
        return None
    now = utcnow()
    rows = list(
        (
            await session.execute(
                select(WeChatCsRelaySession)
                .where(
                    WeChatCsRelaySession.subscription_id == sub.id,
                    WeChatCsRelaySession.customer_id == customer_id,
                    WeChatCsRelaySession.status == "active_takeover",
                    WeChatCsRelaySession.binding_version == int(sub.binding_version or 1),
                    WeChatCsRelaySession.relay_binding_version == int(cfg["relay_binding_version"]),
                    WeChatCsRelaySession.operator_id == cfg["operator_id"],
                )
                .order_by(WeChatCsRelaySession.round_seq.desc())
            )
        ).scalars().all()
    )
    for row in rows:
        if is_relay_handle_active(row, sub=sub, cfg=cfg, cust=cust, now=now):
            return row
    return None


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

    # Also suppress wrapped OCR tail fragments of recent outbound operator receipts
    # (e.g. `(非客户已读回执)` from `[003] 正文已在客服微信界面显示（非客户已读回执）`),
    # while NEVER swallowing valid short-code commands (`记录 037` / `交还 037` quoted in the help text)
    # or legitimate manager replies that quote words from a forwarded customer question!
    if parse_pairing_code(text) is not None or parse_operator_command(text)["kind"] in (
        "takeover",
        "history",
        "release",
        "reply",
    ):
        return False

    def _fold_echo(s: str) -> str:
        t = (s or "").strip().lstrip("|｜").strip()
        for a, b in (
            ("（", "("), ("）", ")"), ("，", ","), ("。", "."), ("：", ":"), ("；", ";"), ("！", "!"), ("？", "?"),
            ("戶", "户"), ("讀", "读"), ("執", "执"), ("顯", "显"), ("處", "处"), ("隊", "队"), ("復", "复"), ("發", "发"), ("動", "动"), ("經", "经"),
        ):
            t = t.replace(a, b)
        return re.sub(r"\s+", "", t)

    folded_in = _fold_echo(text)
    if len(folded_in) >= 5 and re.search(
        r"(?:已读回执|非客户已|客服微信界面显示|智能体可恢复接待|已受理经理回复|禁止自动重发)",
        folded_in,
    ):
        recent_out = list(
            (
                await session.execute(
                    select(WeChatCsOperatorMessage)
                    .where(
                        WeChatCsOperatorMessage.subscription_id == subscription_id,
                        WeChatCsOperatorMessage.direction == "outbound",
                    )
                    .order_by(WeChatCsOperatorMessage.created_at.desc())
                    .limit(10)
                )
            ).scalars().all()
        )
        for row in recent_out:
            ts = _as_utc(row.created_at)
            if ts is not None and ts < cutoff:
                continue
            folded_out = _fold_echo(row.content_text or "")
            if folded_out and (folded_out.endswith(folded_in) or folded_in in folded_out):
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
    if (sub.channel_type or "device_wechat") != "device_wechat":
        return False, "CHANNEL_NOT_ENABLED", "当前通道不支持人工微信中继", None
    sub_exp = _as_utc(sub.expires_at)
    if sub.status != "active" or (sub_exp is not None and sub_exp < utcnow()):
        return False, "SUBSCRIPTION_INACTIVE", "当前客服订阅已暂停或过期", None

    cfg = get_operator_relay_config(sub)
    if not cfg["enabled"] or cfg["binding_state"] != "bound":
        return False, "OPERATOR_RELAY_DISABLED", "人工微信中继未启用或操作员未绑定", None

    op_id = str(relay_auth.get("operator_id") or "").strip()
    handle_code = str(relay_auth.get("handle_code") or "").strip()
    eff_conf = str(relay_auth.get("identity_confidence") or "unverified").strip()
    if not op_id or op_id != cfg["operator_id"]:
        return False, "OPERATOR_IDENTITY_MISMATCH", "发送操作员与当前绑定操作员不一致", None

    if eff_conf == "verified_device":
        if cfg["identity_confidence"] != "verified_device" or not cfg.get("stable_contact_id_verified"):
            return False, "BINDING_NOT_DEVICE_VERIFIED", "绑定操作员未通过真机稳定联系人核验", None
    elif eff_conf == "simulated":
        if not cfg["allow_simulated_identity"] or settings.is_prod:
            return False, "SIMULATED_IDENTITY_FORBIDDEN", "模拟身份禁止用于非演练发送", None
    else:
        return False, "OPERATOR_IDENTITY_UNVERIFIED", "缺少已核验的操作员身份", None

    if relay_auth.get("binding_version") is not None and int(relay_auth["binding_version"]) != int(sub.binding_version or 1):
        return False, "BINDING_VERSION_MISMATCH", "账号绑定版本已变更，旧短号作废", None
    if relay_auth.get("relay_binding_version") is not None and int(relay_auth["relay_binding_version"]) != int(cfg["relay_binding_version"]):
        return False, "RELAY_BINDING_MISMATCH", "操作员绑定版本已变更，旧短号作废", None
    if relay_auth.get("takeover_version") is not None and int(relay_auth["takeover_version"]) != int(cust.takeover_version or 0):
        return False, "TAKEOVER_VERSION_MISMATCH", "接管版本已变更，旧短号作废", None

    if not cust.human_takeover:
        return False, "NOT_IN_TAKEOVER", "目标客户已不在人工接管状态，旧中继发送已失效", None

    expected_owner = f"human:{op_id}"
    if (cust.assigned_owner or "").strip() != expected_owner:
        return False, "TAKEOVER_OWNER_MISMATCH", f"当前接管归属({cust.assigned_owner})并非该绑定操作员({expected_owner})", None

    cust_has_verified_stable = bool(
        cust.stable_contact_verified
        and (cust.stable_contact_id or "").strip()
        and int(cust.stable_contact_binding_version or 0) == int(sub.binding_version or 1)
    )
    dup_cust, match_cnt = await check_duplicate_customer_name(
        session, subscription_id=sub.id, customer_name=cust.customer_name
    )
    if dup_cust and not cust_has_verified_stable:
        return False, "AMBIGUOUS_CUSTOMER_RECORD", f"库内存在 {match_cnt} 条同名客户记录且缺少已核实微信号，已阻断发送", None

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


def _is_regional_indicator(cp: int) -> bool:
    return 0x1F1E6 <= cp <= 0x1F1FF


def _is_cluster_extender(ch: str) -> bool:
    cp = ord(ch)
    if 0xFE00 <= cp <= 0xFE0F or 0xE0100 <= cp <= 0xE01EF:
        return True
    if 0x1F3FB <= cp <= 0x1F3FF or cp == 0x20E3:
        return True
    if 0xE0020 <= cp <= 0xE007F:
        return True
    return unicodedata.category(ch) in ("Mn", "Mc", "Me")


def _split_grapheme_clusters(text: str) -> list[str]:
    if not text:
        return []
    clusters: list[str] = []
    n = len(text)
    i = 0
    while i < n:
        ch = text[i]
        if ch == "\r" and i + 1 < n and text[i + 1] == "\n":
            clusters.append("\r\n")
            i += 2
            continue
        buf = [ch]
        i += 1
        if _is_regional_indicator(ord(ch)):
            if i < n and _is_regional_indicator(ord(text[i])):
                buf.append(text[i])
                i += 1
            while i < n and _is_cluster_extender(text[i]):
                buf.append(text[i])
                i += 1
            clusters.append("".join(buf))
            continue
        while i < n:
            nxt = text[i]
            if nxt == "\u200d":
                buf.append(nxt)
                i += 1
                if i < n:
                    buf.append(text[i])
                    i += 1
                    while i < n and _is_cluster_extender(text[i]):
                        buf.append(text[i])
                        i += 1
                continue
            if _is_cluster_extender(nxt):
                buf.append(nxt)
                i += 1
                continue
            break
        clusters.append("".join(buf))
    return clusters


def _truncate_utf16_emoji_safe(text: str, max_units: int, suffix: str = "") -> str:
    if max_units <= 0:
        return ""
    if _utf16_unit_len(text) <= max_units:
        return text
    suf_units = _utf16_unit_len(suffix)
    if suf_units > max_units:
        return ""
    limit = max_units - suf_units
    kept: list[str] = []
    used = 0
    for cl in _split_grapheme_clusters(text):
        cl_units = _utf16_unit_len(cl)
        if used + cl_units > limit:
            break
        kept.append(cl)
        used += cl_units
    return f"{''.join(kept)}{suffix}"


def _take_utf16_prefix_emoji_safe(clusters: list[str], start_idx: int, max_units: int) -> tuple[str, int]:
    if max_units <= 0 or start_idx >= len(clusters):
        return "", start_idx
    used = 0
    end_idx = start_idx
    while end_idx < len(clusters):
        cl_units = _utf16_unit_len(clusters[end_idx])
        if used + cl_units > max_units:
            break
        used += cl_units
        end_idx += 1
    return "".join(clusters[start_idx:end_idx]), end_idx


def _redacted_receipt_customer_name(customer_name: str | None) -> str:
    return redact_sensitive_text(customer_name or "") or "客户"


def _fit_redacted_utf16_text(
    text: str,
    max_units: int = _OPERATOR_RECEIPT_MAX_UTF16_UNITS,
    suffix: str = "…",
) -> str:
    redacted = redact_sensitive_text(text)
    limit = max(0, int(max_units))
    if _utf16_unit_len(redacted) <= limit:
        return redacted
    budget = limit
    while budget >= 0:
        cand = _truncate_utf16_emoji_safe(redacted, budget, suffix)
        cand_redacted = redact_sensitive_text(cand)
        if _utf16_unit_len(cand_redacted) <= limit:
            return cand_redacted
        budget -= 1
    return ""


def _fit_operator_receipt_with_name(prefix: str, name: str, suffix: str) -> str:
    display_name = redact_sensitive_text(name or "")
    avail = max(0, _OPERATOR_RECEIPT_MAX_UTF16_UNITS - _utf16_unit_len(prefix) - _utf16_unit_len(suffix))
    while avail >= 0:
        cand = f"{prefix}{_truncate_utf16_emoji_safe(display_name, avail, '…')}{suffix}"
        cand_redacted = redact_sensitive_text(cand)
        if _utf16_unit_len(cand_redacted) <= _OPERATOR_RECEIPT_MAX_UTF16_UNITS:
            return cand_redacted
        avail -= 1
    return _fit_redacted_utf16_text(f"{prefix}{suffix}")


def _format_history_gap_line(gaps: list[str]) -> str:
    labels: list[str] = []
    for g in gaps:
        lbl = _HISTORY_GAP_LABELS.get(g, g)
        if lbl and lbl not in labels:
            labels.append(lbl)
    summary = "/".join(labels) if labels else "非全量"
    return _truncate_utf16_emoji_safe(
        f"缺口说明: 仅已收录脱敏记录(不含{summary})",
        64,
        "…",
    )


def _build_history_chrome(
    handle_code: str,
    customer_name: str,
    gaps: list[str],
    *,
    page: int,
    total_pages: int,
    total_messages: int,
    max_units: int = _OPERATOR_RECEIPT_MAX_UTF16_UNITS,
) -> tuple[str, str, str, int]:
    gap_line = _format_history_gap_line(gaps)
    footer = f"发送「记录 {handle_code} {page + 1}」查看下一页" if page < total_pages else ""
    fixed_non_header = (
        1
        + _utf16_unit_len(gap_line)
        + 1
        + ((1 + _utf16_unit_len(footer)) if footer else 0)
    )
    header_tpl_prefix = f"[{handle_code}] 「"
    header_tpl_suffix = f"」记录（第 {page}/{total_pages} 页，共 {total_messages} 条）"
    min_body_units = min(96, max(48, max_units // 2))
    max_header_units = max(
        _utf16_unit_len(header_tpl_prefix) + _utf16_unit_len(header_tpl_suffix) + 4,
        max_units - fixed_non_header - min_body_units,
    )
    max_name_units = max(
        0,
        max_header_units - _utf16_unit_len(header_tpl_prefix) - _utf16_unit_len(header_tpl_suffix),
    )
    display_name = _redacted_receipt_customer_name(customer_name)
    header = redact_sensitive_text(
        f"{header_tpl_prefix}{_truncate_utf16_emoji_safe(display_name, max_name_units, '…')}{header_tpl_suffix}"
    )
    while max_name_units > 0 and _utf16_unit_len(header) > max_header_units:
        max_name_units -= 1
        header = redact_sensitive_text(
            f"{header_tpl_prefix}{_truncate_utf16_emoji_safe(display_name, max_name_units, '…')}{header_tpl_suffix}"
        )
    body_budget = max_units - _utf16_unit_len(header) - fixed_non_header
    return header, gap_line, footer, body_budget


def _paginate_history_messages(
    messages: list[dict[str, Any]],
    *,
    handle_code: str,
    customer_name: str,
    gaps: list[str],
    eff_page_size: int,
    max_units: int = _OPERATOR_RECEIPT_MAX_UTF16_UNITS,
) -> list[list[dict[str, Any]]]:
    if not messages:
        return [[]]
    total_messages = len(messages)
    est_total_pages = 1
    pages: list[list[dict[str, Any]]] = []
    for _ in range(8):
        pages = []
        page_num = 1
        cur_items: list[dict[str, Any]] = []
        cur_used = 0
        cur_distinct = 0
        _, _, _, cur_budget = _build_history_chrome(
            handle_code,
            customer_name,
            gaps,
            page=page_num,
            total_pages=max(page_num, est_total_pages),
            total_messages=total_messages,
            max_units=max_units,
        )

        def _flush_page() -> None:
            nonlocal page_num, cur_items, cur_used, cur_distinct, cur_budget
            pages.append(cur_items)
            page_num += 1
            cur_items = []
            cur_used = 0
            cur_distinct = 0
            _, _, _, cur_budget = _build_history_chrome(
                handle_code,
                customer_name,
                gaps,
                page=page_num,
                total_pages=max(page_num, est_total_pages),
                total_messages=total_messages,
                max_units=max_units,
            )

        for item in messages:
            tag = "客户" if "inbound" in str(item.get("direction") or "") else ("客服" if item.get("direction") == "outbound" else "可见")
            raw_txt = str(item.get("text") or "")
            clusters = _split_grapheme_clusters(raw_txt)
            pos = 0
            started_here = False
            if cur_distinct >= eff_page_size and cur_items:
                _flush_page()
            while True:
                continued = started_here
                prefix = f"- {tag}(续): " if continued else f"- {tag}: "
                prefix_units = _utf16_unit_len(prefix)
                sep_units = 1 if cur_items else 0
                avail = cur_budget - cur_used - sep_units - prefix_units
                if not clusters:
                    if avail < 0 and cur_items:
                        _flush_page()
                        continue
                    cur_items.append({**item, "text": "", "continued": continued})
                    cur_used += sep_units + prefix_units
                    cur_distinct += 1
                    break
                if cur_items and (avail <= 0 or (avail < 12 and _utf16_unit_len("".join(clusters[pos:])) > avail)):
                    _flush_page()
                    continue
                chunk_budget = avail
                chunk_text, next_pos = _take_utf16_prefix_emoji_safe(clusters, pos, chunk_budget)
                while (
                    chunk_budget > 0
                    and next_pos > pos
                    and _utf16_unit_len(redact_sensitive_text(f"{prefix}{chunk_text}")) > prefix_units + avail
                ):
                    chunk_budget -= 1
                    chunk_text, next_pos = _take_utf16_prefix_emoji_safe(clusters, pos, chunk_budget)
                if next_pos == pos:
                    if cur_items:
                        _flush_page()
                        continue
                    single_cluster = clusters[pos]
                    if avail > 0 and _utf16_unit_len(single_cluster) > avail:
                        cp_parts: list[str] = []
                        cp_used = 0
                        for ch in single_cluster:
                            cu = _utf16_unit_len(ch)
                            if cp_parts and cp_used + cu > avail:
                                break
                            cp_parts.append(ch)
                            cp_used += cu
                        chunk_text = "".join(cp_parts)
                        rem_cluster = single_cluster[len(chunk_text) :]
                        if rem_cluster:
                            clusters = clusters[:pos] + [rem_cluster] + clusters[pos + 1 :]
                            next_pos = pos
                        else:
                            next_pos = pos + 1
                    else:
                        chunk_text = single_cluster
                        next_pos = pos + 1
                cur_items.append({**item, "text": chunk_text, "continued": continued})
                cur_used += sep_units + _utf16_unit_len(redact_sensitive_text(f"{prefix}{chunk_text}"))
                if not started_here:
                    cur_distinct += 1
                started_here = True
                pos = next_pos
                if pos >= len(clusters):
                    break
                _flush_page()
        if cur_items:
            pages.append(cur_items)
        if len(pages) == est_total_pages:
            break
        est_total_pages = len(pages)
    return pages


async def build_customer_history_report(
    session: AsyncSession,
    *,
    sub: ServiceSubscription,
    cust: WeChatCsCustomer,
    visible_messages: list[dict[str, str]] | None = None,
    limit: int = 100,
    page: int = 1,
    page_size: int = 6,
    handle_code: str = "",
    max_utf16_units: int = _OPERATOR_RECEIPT_MAX_UTF16_UNITS,
) -> dict[str, Any]:
    """
    Returns an honest, source-annotated, safely paginated customer history summary.
    Explicitly declares `coverage="partial"` and lists known gaps — NEVER claims
    TouchLink holds 100% of WeChat server-side history!
    """
    dup_cust, _ = await check_duplicate_customer_name(
        session, subscription_id=sub.id, customer_name=cust.customer_name
    )
    if (cust.stable_contact_id or "").strip() or dup_cust:
        cust_filter = WeChatCsInboundEvent.customer_id == cust.id
    else:
        cust_filter = or_(
            WeChatCsInboundEvent.customer_id == cust.id,
            and_(
                WeChatCsInboundEvent.customer_id == "",
                WeChatCsInboundEvent.customer_name == cust.customer_name,
            ),
        )
    events = list(
        (
            await session.execute(
                select(WeChatCsInboundEvent)
                .where(
                    WeChatCsInboundEvent.subscription_id == sub.id,
                    cust_filter,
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
    if len(events) >= limit:
        gaps.append("older_events_beyond_window")

    eff_page_size = max(1, min(int(page_size), 10))
    eff_max_units = min(int(max_utf16_units), _OPERATOR_RECEIPT_MAX_UTF16_UNITS)
    eff_handle = (handle_code or "").strip() or "000000"
    pages = _paginate_history_messages(
        messages,
        handle_code=eff_handle,
        customer_name=cust.customer_name,
        gaps=gaps,
        eff_page_size=eff_page_size,
        max_units=eff_max_units,
    )
    total_messages = len(messages)
    total_pages = max(1, len(pages))
    safe_page = max(1, min(int(page), total_pages))
    page_messages = pages[safe_page - 1]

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
        "page": safe_page,
        "page_size": eff_page_size,
        "total_pages": total_pages,
        "total_messages": total_messages,
        "has_prev": safe_page > 1,
        "has_next": safe_page < total_pages,
        "page_messages": page_messages,
        "messages": messages,
    }


def _format_history_receipt(
    handle_code: str,
    report: dict[str, Any],
    *,
    max_chars: int = _OPERATOR_RECEIPT_MAX_UTF16_UNITS,
) -> str:
    eff_max = min(int(max_chars), _OPERATOR_RECEIPT_MAX_UTF16_UNITS)
    page = int(report.get("page") or 1)
    total_pages = int(report.get("total_pages") or 1)
    total_messages = int(report.get("total_messages") or len(report.get("messages") or []))
    items = report.get("page_messages")
    if items is None:
        items = (report.get("messages") or [])[-6:]

    header, gap_line, footer, _ = _build_history_chrome(
        handle_code,
        str(report.get("customer_name") or ""),
        list(report.get("gaps") or []),
        page=page,
        total_pages=total_pages,
        total_messages=total_messages,
        max_units=eff_max,
    )

    lines = [header, gap_line]
    footer_units = (_utf16_unit_len(footer) + 1) if footer else 0
    used_units = _utf16_unit_len(header) + 1 + _utf16_unit_len(gap_line)
    if not items:
        empty_line = "（暂无已持久化消息）"
        if used_units + 1 + _utf16_unit_len(empty_line) + footer_units <= eff_max:
            lines.append(empty_line)
    else:
        for item in items:
            tag = "客户" if "inbound" in str(item.get("direction") or "") else ("客服" if item.get("direction") == "outbound" else "可见")
            prefix = f"- {tag}(续): " if item.get("continued") else f"- {tag}: "
            entry = f"{prefix}{str(item.get('text') or '')}"
            rem = eff_max - used_units - 1 - footer_units
            if rem < _utf16_unit_len(prefix):
                break
            entry_redacted = redact_sensitive_text(entry)
            if _utf16_unit_len(entry_redacted) > rem:
                entry_redacted = _fit_redacted_utf16_text(entry, rem, "…")
                if not entry_redacted:
                    break
            lines.append(entry_redacted)
            used_units += 1 + _utf16_unit_len(entry_redacted)
    if footer:
        lines.append(footer)
    return "\n".join(lines)


async def issue_operator_pairing(
    session: AsyncSession,
    *,
    sub: ServiceSubscription,
    ws_hub,
    expected_operator_display_name: str = "",
    expected_operator_wechat_id: str = "",
    ttl_sec: int = 600,
) -> tuple[WeChatCsOperatorPairing, str, dict[str, Any]]:
    """Issues a short-lived, single-use pairing code for manager WeChat verification."""
    cfg = get_operator_relay_config(sub)
    if not cfg["enabled"]:
        raise ValueError("OPERATOR_RELAY_DISABLED: 人工微信中继功能默认关闭，请先开启实验开关")
    if (sub.channel_type or "device_wechat") != "device_wechat":
        raise ValueError("CHANNEL_NOT_ENABLED: 当前通道不支持客户经理功能")
    sub_exp = _as_utc(sub.expires_at)
    if sub.status != "active" or (sub_exp is not None and sub_exp < utcnow()):
        raise ValueError("SUBSCRIPTION_INACTIVE: 当前客服订阅已暂停或过期")
    owner = await session.get(User, sub.user_id)
    if owner is None or owner.status != "active":
        raise ValueError("USER_INACTIVE: 当前账号状态异常")
    dev_id = (sub.bound_device_id or "").strip()
    if not dev_id:
        raise ValueError("DEVICE_UNBOUND: 请先为客服订阅绑定专属安卓设备后再生成经理配对码")
    dev = await session.get(Device, dev_id)
    if dev is not None:
        owner_ok = dev.owner_user_id in (None, sub.user_id)
        tenant_ok = bool(sub.tenant_id and dev.tenant_id == sub.tenant_id)
        if not (owner_ok or tenant_ok):
            raise ValueError("DEVICE_OWNERSHIP_MISMATCH: 绑定设备归属校验失败")
    from app.services.wechat_cs_channel import evaluate_device_verification_capability

    cap = evaluate_device_verification_capability(dev, ws_hub, sub)

    now = utcnow()
    old_rows = list(
        (
            await session.execute(
                select(WeChatCsOperatorPairing).where(
                    WeChatCsOperatorPairing.subscription_id == sub.id,
                    WeChatCsOperatorPairing.status.in_(("pending", "device_verified", "blocked_unverified")),
                )
            )
        ).scalars().all()
    )
    for r in old_rows:
        r.status = "invalidated"
        r.updated_at = now

    raw_code = "".join(secrets.choice("ABCDEFGHJKLMNPQRSTUVWXYZ23456789") for _ in range(6))
    masked = f"{raw_code[:2]}**{raw_code[-2:]}"
    row = WeChatCsOperatorPairing(
        subscription_id=sub.id,
        user_id=sub.user_id,
        code_hash=hash_secret(raw_code),
        pairing_code_masked=masked,
        binding_version=int(sub.binding_version or 1),
        relay_binding_version=int(cfg["relay_binding_version"]),
        expected_operator_display_name=(expected_operator_display_name or "").strip(),
        expected_operator_wechat_id=(expected_operator_wechat_id or "").strip(),
        status="pending",
        verification_gap="；".join(cap["gaps"]) if cap["gaps"] else "",
        expires_at=now + timedelta(seconds=max(60, min(int(ttl_sec), 3600))),
    )
    session.add(row)
    await session.flush()
    return row, raw_code, cap


async def get_latest_operator_pairing(
    session: AsyncSession,
    *,
    subscription_id: str,
) -> WeChatCsOperatorPairing | None:
    return (
        await session.execute(
            select(WeChatCsOperatorPairing)
            .where(WeChatCsOperatorPairing.subscription_id == subscription_id)
            .order_by(WeChatCsOperatorPairing.created_at.desc())
            .limit(1)
        )
    ).scalar_one_or_none()


async def send_restricted_operator_notice(
    db,
    ws_hub,
    *,
    sub_id: str,
    kind: str,
    text: str,
    client_request_id: str,
    handle_code: str = "",
    deliver_to_device: bool = True,
) -> dict[str, Any]:
    """
    Restricted operator notice delivery.
    NEVER accepts arbitrary recipient wxid/name in input!
    - `binding_test_notice`: addressed ONLY to the `device_verified` pairing's verified contact.
    - `handoff_notice` / `customer_followup`: addressed ONLY to the confirmed `bound` operator on the subscription.
    Deduplicates by `(subscription_id, client_request_id)` BEFORE touching the device!
    """
    clean_req_id = (client_request_id or "").strip()
    clean_hc = (handle_code or "").strip()
    if not clean_req_id:
        raise ValueError("CLIENT_REQUEST_ID_REQUIRED: 缺少幂等请求编号")

    async with db.session_factory() as session:
        sub = await session.get(ServiceSubscription, sub_id)
        if sub is None:
            raise ValueError("SUBSCRIPTION_NOT_FOUND")
        if (sub.channel_type or "device_wechat") != "device_wechat":
            raise ValueError("CHANNEL_NOT_ENABLED: 当前通道不支持客户经理功能")
        sub_exp = _as_utc(sub.expires_at)
        if sub.status != "active" or (sub_exp is not None and sub_exp < utcnow()):
            raise ValueError("SUBSCRIPTION_INACTIVE: 当前客服订阅已暂停或过期")
        owner = await session.get(User, sub.user_id)
        if owner is None or owner.status != "active":
            raise ValueError("USER_INACTIVE: 当前账号状态异常")
        cfg = get_operator_relay_config(sub)
        if not cfg["enabled"]:
            raise ValueError("OPERATOR_RELAY_DISABLED: 人工微信中继功能默认关闭")

        existing = (
            await session.execute(
                select(WeChatCsOperatorMessage)
                .where(
                    WeChatCsOperatorMessage.subscription_id == sub.id,
                    WeChatCsOperatorMessage.direction == "outbound",
                    WeChatCsOperatorMessage.source_msg_id == clean_req_id,
                )
                .order_by(WeChatCsOperatorMessage.created_at.desc())
                .limit(1)
            )
        ).scalar_one_or_none()
        upgrade_recorded_msg_id = ""
        if existing is not None:
            if existing.delivery_status in ("ui_displayed", "unknown", "needs_review", "pending_delivery") or (
                existing.delivery_status == "recorded" and not deliver_to_device
            ):
                return {
                    "ok": existing.delivery_status in ("recorded", "ui_displayed"),
                    "idempotent_replay": True,
                    "id": existing.id,
                    "handle_code": (existing.handle_code or "").strip(),
                    "text": existing.content_text,
                    "delivery_status": existing.delivery_status,
                    "delivered_to_wechat_ui": existing.delivery_status == "ui_displayed",
                    "retry_allowed": existing.delivery_status in ("recorded", "failed"),
                    "error_code": str((existing.meta_json or {}).get("error_code") or ""),
                    "needs_review": existing.delivery_status == "needs_review",
                }
            if existing.delivery_status == "recorded" and deliver_to_device:
                upgrade_recorded_msg_id = existing.id

        if kind == "binding_test_notice":
            if not deliver_to_device:
                raise ValueError("DEVICE_DELIVERY_REQUIRED: 配对测试提醒必须向绑定设备真实投递")
            pairing = await get_latest_operator_pairing(session, subscription_id=sub.id)
            if pairing is None or pairing.status != "device_verified":
                raise ValueError("PAIRING_NOT_DEVICE_VERIFIED: 尚未完成经理微信配对及设备端联系人核验，禁止发送测试提醒")
            p_exp = _as_utc(pairing.expires_at)
            if p_exp is not None and p_exp < utcnow():
                pairing.status = "expired"
                pairing.updated_at = utcnow()
                await session.commit()
                raise ValueError("PAIRING_EXPIRED: 经理配对已过期，请重新发起配对")
            if int(pairing.binding_version or 1) != int(sub.binding_version or 1):
                raise ValueError("BINDING_VERSION_CHANGED: 客服设备/微信绑定已变更，旧配对已失效")
            if int(getattr(pairing, "relay_binding_version", 1) or 1) != int(cfg["relay_binding_version"]):
                raise ValueError("RELAY_BINDING_MISMATCH: 客户经理配置已变更，旧配对已失效")
            if (pairing.observed_device_id or "").strip() and (pairing.observed_device_id or "").strip() != (sub.bound_device_id or "").strip():
                raise ValueError("DEVICE_MISMATCH: 配对核验设备与当前客服绑定设备不一致")
            if (pairing.observed_clone_slot or "").strip() != (sub.wechat_clone_slot or "primary").strip():
                raise ValueError("ACCOUNT_SLOT_MISMATCH: 配对核验槽位与当前客服槽位不一致")
            if pairing.observed_identity_confidence == "simulated" and (not cfg["allow_simulated_identity"] or settings.is_prod):
                raise ValueError("SIMULATED_IDENTITY_FORBIDDEN: 当前不允许使用模拟设备身份发送测试提醒")
            target_display_name = pairing.observed_sender_name or pairing.observed_sender_wechat_id
            target_op_id = cfg["operator_id"] or f"op_{pairing.id}"
            pairing_id = pairing.id
        else:
            if cfg["binding_state"] != "bound" or not cfg["operator_id"]:
                raise ValueError("OPERATOR_UNBOUND: 人工微信尚未完成核验并确认测试提醒实收")
            if cfg["identity_confidence"] == "unverified":
                raise ValueError("OPERATOR_IDENTITY_UNVERIFIED: 人工微信身份未核验")
            if cfg["identity_confidence"] == "simulated" and (not cfg["allow_simulated_identity"] or settings.is_prod):
                raise ValueError("SIMULATED_IDENTITY_FORBIDDEN: 生产或非演练配置下禁止模拟放行")
            target_display_name = cfg["operator_display_name"]
            target_op_id = cfg["operator_id"]
            pairing_id = ""
            if clean_hc:
                hc_row = (
                    await session.execute(
                        select(WeChatCsRelaySession).where(
                            WeChatCsRelaySession.subscription_id == sub.id,
                            func.trim(WeChatCsRelaySession.handle_code) == clean_hc,
                        ).limit(1)
                    )
                ).scalar_one_or_none()
                if hc_row is not None and hc_row.status == "cancelled_pending":
                    raise ValueError(f"HANDLE_CANCELLED_PENDING: 短号 {clean_hc} 已撤销，不可再发送提醒")

    receipt = await send_operator_receipt(
        db,
        ws_hub,
        sub=sub,
        operator_id=target_op_id,
        handle_code=clean_hc,
        text=text,
        deliver_to_device=deliver_to_device,
        receipt_source_msg_id=clean_req_id,
        operator_chat_name_override=target_display_name,
        expected_binding_version=int(sub.binding_version or 1),
        expected_relay_binding_version=int(cfg["relay_binding_version"]),
        expected_device_id=(sub.bound_device_id or "").strip(),
        allow_device_verified_pairing=(kind == "binding_test_notice"),
        reject_cancelled_pending=(kind in ("handoff_notice", "customer_followup") and bool(clean_hc)),
        upgrade_recorded_msg_id=upgrade_recorded_msg_id,
    )
    if pairing_id:
        async with db.session_factory() as session:
            fresh_sub = await session.get(ServiceSubscription, sub.id)
            p = await session.get(WeChatCsOperatorPairing, pairing_id)
            if (
                fresh_sub is not None
                and p is not None
                and p.status == "device_verified"
                and int(p.binding_version or 1) == int(fresh_sub.binding_version or 1)
                and int(getattr(p, "relay_binding_version", 1) or 1) == int(get_operator_relay_config(fresh_sub)["relay_binding_version"])
            ):
                p.test_notice_id = str(receipt["id"])
                p.test_notice_status = str(receipt["delivery_status"])
                p.updated_at = utcnow()
                await session.commit()
    return {
        "ok": receipt["delivery_status"] in ("recorded", "ui_displayed"),
        "idempotent_replay": bool(receipt.get("idempotent_replay", False)),
        **receipt,
    }


async def confirm_operator_pairing(
    session: AsyncSession,
    *,
    sub: ServiceSubscription,
    pairing_id: str,
    admin_confirmed_receipt: bool = False,
    allow_simulated_identity: bool = False,
) -> tuple[WeChatCsOperatorPairing, dict[str, Any], int]:
    """
    Promotes a `device_verified` pairing to `confirmed` and activates `operator_relay.binding_state = 'bound'`
    ONLY after a customer-data-free test notice has been delivered/confirmed.
    """
    cfg = get_operator_relay_config(sub)
    if not cfg["enabled"]:
        raise ValueError("OPERATOR_RELAY_DISABLED: 人工微信中继功能默认关闭")
    if (sub.channel_type or "device_wechat") != "device_wechat":
        raise ValueError("CHANNEL_NOT_ENABLED: 当前通道不支持客户经理功能")
    sub_exp = _as_utc(sub.expires_at)
    if sub.status != "active" or (sub_exp is not None and sub_exp < utcnow()):
        raise ValueError("SUBSCRIPTION_INACTIVE: 当前客服订阅已暂停或过期")
    owner = await session.get(User, sub.user_id)
    if owner is None or owner.status != "active":
        raise ValueError("USER_INACTIVE: 当前账号状态异常")
    sub_dev = (sub.bound_device_id or "").strip()
    if not sub_dev:
        raise ValueError("DEVICE_UNBOUND: 当前客服实例未绑定专属设备，禁止确认配对")
    dev = await session.get(Device, sub_dev)
    if dev is None:
        if settings.is_prod:
            raise ValueError("DEVICE_NOT_FOUND: 绑定设备不存在或已下线，禁止确认配对")
    else:
        tenant_ok = bool(sub.tenant_id and dev.tenant_id == sub.tenant_id)
        if settings.is_prod:
            if dev.owner_user_id is not None:
                owner_ok = dev.owner_user_id == sub.user_id and (not (dev.tenant_id and sub.tenant_id) or tenant_ok)
            else:
                owner_ok = tenant_ok
            if not owner_ok:
                raise ValueError("DEVICE_OWNERSHIP_MISMATCH: 生产环境绑定设备必须存在且已归属当前账号或团队")
        else:
            if dev.owner_user_id is not None:
                owner_ok = dev.owner_user_id == sub.user_id or tenant_ok
            else:
                owner_ok = not dev.tenant_id or tenant_ok
            if not owner_ok:
                raise ValueError("DEVICE_OWNERSHIP_MISMATCH: 绑定设备归属校验失败")

    row = await session.get(WeChatCsOperatorPairing, pairing_id)
    if row is None or row.subscription_id != sub.id:
        raise ValueError("PAIRING_NOT_FOUND")
    if row.status == "confirmed":
        if (
            cfg["binding_state"] == "bound"
            and cfg["operator_wechat_id"] == row.observed_sender_wechat_id
            and int(row.binding_version or 1) == int(sub.binding_version or 1)
            and int(getattr(row, "relay_binding_version", 1) or 1) + 1 == int(cfg["relay_binding_version"])
        ):
            if admin_confirmed_receipt is not True:
                raise ValueError("TEST_NOTICE_NOT_CONFIRMED: 需要管理员明确确认经理已实收测试提醒")
            return row, cfg, 0
        raise ValueError("PAIRING_INVALIDATED: 经理账号或绑定状态已变更，旧配对记录已作废，请重新配对")
    if row.status != "device_verified":
        raise ValueError(f"PAIRING_NOT_VERIFIED: 当前配对状态为 {row.status}，{row.verification_gap or '尚未完成设备联系人核验'}")
    exp_at = _as_utc(row.expires_at)
    if exp_at is not None and exp_at < utcnow():
        raise ValueError("PAIRING_EXPIRED: 经理配对已过期，请重新发起配对")
    if int(row.binding_version or 1) != int(sub.binding_version or 1):
        raise ValueError("BINDING_VERSION_CHANGED: 客服设备/微信绑定已变更，旧配对已失效，请重新配对")
    if int(getattr(row, "relay_binding_version", 1) or 1) != int(cfg["relay_binding_version"]):
        raise ValueError("PAIRING_INVALIDATED: 客户经理配置已变更，旧配对已失效，请重新配对")
    if (row.observed_device_id or "").strip() and (row.observed_device_id or "").strip() != sub_dev:
        raise ValueError("DEVICE_MISMATCH: 配对核验设备与当前客服绑定设备不一致")
    if row.verified_at is None:
        raise ValueError("PAIRING_NOT_VERIFIED: 缺少设备联系人核验时间记录")
    if not row.test_notice_id or not row.test_notice_status or row.test_notice_status == "none":
        raise ValueError("TEST_NOTICE_REQUIRED: 请先向已核实经理私聊发送无客户数据测试提醒")
    if row.test_notice_status not in ("ui_displayed", "unknown"):
        raise ValueError(f"TEST_NOTICE_FAILED: 当前测试提醒状态为 {row.test_notice_status}，通知未成功发送，禁止确认配对")
    if admin_confirmed_receipt is not True:
        raise ValueError("TEST_NOTICE_NOT_CONFIRMED: 需要管理员明确确认经理已实收测试提醒")
    if row.observed_identity_confidence == "unverified":
        raise ValueError("OPERATOR_IDENTITY_UNVERIFIED: 缺少设备可信联系人身份，禁止放行")
    if row.observed_identity_confidence == "verified_device":
        from app.services.wechat_cs_channel import is_simulated_device

        if is_simulated_device(dev, None, sub_dev):
            raise ValueError("SIMULATED_IDENTITY_FORBIDDEN: 模拟测试设备禁止以真机已核验身份确认")
        if not (row.observed_stable_contact_key or "").strip() or row.observed_sender_wechat_id != row.observed_stable_contact_key:
            raise ValueError("STABLE_CONTACT_EVIDENCE_MISSING: 缺少与设备实证一致的经理稳定微信号，禁止放行")
        if (row.observed_clone_slot or "").strip() != (sub.wechat_clone_slot or "primary").strip():
            raise ValueError("ACCOUNT_SLOT_MISMATCH: 经理核验槽位与客服当前槽位不一致")
        if (row.observed_device_id or "").strip() != sub_dev:
            raise ValueError("DEVICE_MISMATCH: 真机核验缺少匹配的绑定设备记录")
        sub_wxid = (sub.wechat_id or "").strip()
        if not sub_wxid:
            raise ValueError("WECHAT_ID_UNCONFIGURED: 客服订阅尚未绑定主微信号，禁止确认配对")
        if row.observed_sender_wechat_id == sub_wxid:
            raise ValueError("CONTACT_IS_SELF_ACCOUNT: 经理微信号不能与客服自身微信号相同")
    elif row.observed_identity_confidence == "simulated":
        if settings.is_prod or not (cfg["allow_simulated_identity"] or allow_simulated_identity):
            raise ValueError("SIMULATED_IDENTITY_FORBIDDEN: 非显式隔离演练配置下严禁模拟身份放行")
    else:
        raise ValueError("OPERATOR_IDENTITY_UNVERIFIED: 缺少有效联系人核验等级，禁止放行")

    now = utcnow()
    row.status = "confirmed"
    row.confirmed_at = now
    row.updated_at = now
    op_id = f"op_{row.observed_sender_wechat_id or row.id}"
    cur = get_operator_relay_config(sub)
    updated = dict(cur)
    updated["enabled"] = True
    updated["operator_id"] = op_id
    updated["operator_display_name"] = row.observed_sender_name or row.expected_operator_display_name or op_id
    updated["operator_wechat_id"] = row.observed_sender_wechat_id
    updated["binding_state"] = "bound"
    updated["identity_confidence"] = row.observed_identity_confidence
    updated["stable_contact_id_verified"] = row.observed_identity_confidence == "verified_device"
    updated["allow_simulated_identity"] = bool(allow_simulated_identity) if row.observed_identity_confidence == "simulated" else bool(cur["allow_simulated_identity"])
    updated["relay_binding_version"] = int(cur["relay_binding_version"]) + 1
    updated["quote_routing_enabled"] = False
    invalidated = await invalidate_relay_handles_for_binding(
        session,
        subscription_id=sub.id,
        reason="已完成新经理微信配对确认，旧短号句柄作废",
    )
    channel_cfg = dict(sub.channel_config_json or {})
    channel_cfg["operator_relay"] = updated
    prev_perm = channel_cfg.get("permanent_verifications")
    if isinstance(prev_perm, dict):
        contacts_map = {
            k: v
            for k, v in dict(prev_perm.get("contacts") or {}).items()
            if not (isinstance(v, dict) and v.get("live_role") == "operator")
        }
        updated_perm = dict(prev_perm)
        updated_perm["contacts"] = contacts_map
        channel_cfg["permanent_verifications"] = updated_perm
    sub.channel_config_json = channel_cfg
    sub.updated_at = now
    await session.flush()
    return row, updated, invalidated


def _active_pairing_contact_proofs(
    ws_hub,
    device_id: str,
    *,
    subscription_id: str,
    binding_version: int,
    verified_wechat_id: str,
    stable_contact_id: str,
    contact_display_name: str,
) -> set[str]:
    sess = ws_hub.get_session(device_id) if (ws_hub is not None and device_id) else None
    if sess is None or not getattr(sess, "registered", False) or getattr(sess, "closed", False):
        return set()
    now_utc = utcnow()
    out: set[str] = set()
    for item in (getattr(sess, "wechat_contact_verifications", None) or {}).values():
        raw_exp = item.get("expires_at")
        exp_at = _as_utc(raw_exp) if isinstance(raw_exp, datetime) else None
        unexpired = raw_exp is None or (exp_at is not None and exp_at > now_utc)
        if (
            item.get("device_id") == device_id
            and item.get("subscription_id") == subscription_id
            and int(item.get("binding_version") or 0) == int(binding_version)
            and item.get("verified_wechat_id") == verified_wechat_id
            and item.get("wechat_clone_slot") == "primary"
            and item.get("live_role") == "operator"
            and item.get("stable_contact_id") == stable_contact_id
            and item.get("contact_display_name") == contact_display_name
            and unexpired
        ):
            proof = str(item.get("source_proof") or "").strip()
            if proof:
                out.add(proof)
    return out


async def resolve_pairing_test_notice_mode(
    db,
    ws_hub,
    *,
    sub_id: str,
    device_id: str,
    pairing_id: str,
) -> str:
    """Resolve open-chat strategy for an in-progress pairing `binding_test_notice`:
    - `'prepare'`: active OCR (`media_projection_contact_profile`) pairing session on a
      prepare-capable device (reuses verified OCR window via `prepareFromVerifiedOcrSession`
      without re-emitting `WECHAT_CONTACT_VERIFIED` or calling `open_app`).
    - `'legacy_open'`: simulated pairing, active `a11y_contact_profile` pairing, or legacy
      non-prepare a11y device (Android `WeChatPrivateChatPreparer` only supports pre-bound
      session reuse for `media_projection_contact_profile`).
    - `'fail_closed'`: OCR pairing without prepare capability, or prepare-capable device
      whose pairing contact verification session expired/disconnected (never falls back to
      `open_app`).
    """
    clean_pairing = (pairing_id or "").strip()
    if not sub_id or not device_id or not clean_pairing:
        return "fail_closed"
    async with db.session_factory() as session:
        sub = await session.get(ServiceSubscription, sub_id)
        if not _is_primary_sub_ready(sub, device_id):
            return "fail_closed"
        dev = await session.get(Device, device_id)
        pairing = await session.get(WeChatCsOperatorPairing, clean_pairing)
        if pairing is None or pairing.subscription_id != sub.id or pairing.status != "device_verified":
            return "fail_closed"
        p_exp = _as_utc(pairing.expires_at)
        if p_exp is None or p_exp <= utcnow():
            return "fail_closed"
        bv = int(sub.binding_version or 1)
        cfg = get_operator_relay_config(sub)
        if not bool(cfg.get("enabled")):
            return "fail_closed"
        rbv = int(cfg.get("relay_binding_version") or 1)
        if int(pairing.binding_version or 1) != bv or int(getattr(pairing, "relay_binding_version", 1) or 1) != rbv:
            return "fail_closed"
        if (pairing.observed_device_id or "").strip() != device_id or (pairing.observed_clone_slot or "").strip() != "primary":
            return "fail_closed"

        id_conf = (pairing.observed_identity_confidence or "").strip()
        if id_conf == "simulated" or _is_simulated_device(dev, ws_hub, device_id):
            return "legacy_open" if bool(cfg.get("allow_simulated_identity")) else "fail_closed"
        if id_conf != "verified_device":
            return "fail_closed"

        sub_wxid = (sub.wechat_id or "").strip()
        obs_wxid = (pairing.observed_sender_wechat_id or "").strip()
        op_stable = (pairing.observed_stable_contact_key or "").strip()
        if not obs_wxid or not op_stable or obs_wxid != op_stable:
            return "fail_closed"
        if not is_valid_wechat_id(op_stable) or op_stable == sub_wxid:
            return "fail_closed"

        sender_name = (pairing.observed_sender_name or "").strip()
        if not sender_name or re.search(r"[\(（]\d+[\)）]$", sender_name):
            return "fail_closed"

        has_prepare_cap = device_has_verified_chat_prepare_capability(dev, ws_hub, device_id)
        sess = ws_hub.get_session(device_id) if ws_hub is not None else None
        supports_managed_profile = bool(getattr(sess, "supports_wechat_managed_profile", False))
        proofs = _active_pairing_contact_proofs(
            ws_hub,
            device_id,
            subscription_id=sub.id,
            binding_version=bv,
            verified_wechat_id=sub_wxid,
            stable_contact_id=op_stable,
            contact_display_name=sender_name,
        )
        if "media_projection_contact_profile" in proofs:
            if has_prepare_cap:
                return "prepare"
            return "fail_closed" if supports_managed_profile else "legacy_open"
        if "a11y_contact_profile" in proofs:
            return "legacy_open"
        return "fail_closed" if has_prepare_cap else "legacy_open"


async def should_prepare_pairing_test_notice_chat(
    db,
    ws_hub,
    *,
    sub_id: str,
    device_id: str,
    pairing_id: str,
) -> bool:
    return (
        await resolve_pairing_test_notice_mode(
            db,
            ws_hub,
            sub_id=sub_id,
            device_id=device_id,
            pairing_id=pairing_id,
        )
        == "prepare"
    )


async def _check_operator_receipt_guard(
    session: AsyncSession,
    ws_hub,
    *,
    sub_id: str,
    operator_id: str,
    operator_chat_name_override: str,
    expected_binding_version: int | None,
    expected_relay_binding_version: int | None,
    expected_device_id: str,
    allow_device_verified_pairing: bool,
    expected_pairing_id: str = "",
    handle_code: str = "",
    reject_cancelled_pending: bool = False,
    forward_customer_id: str = "",
    forward_version: int | None = None,
) -> tuple[str, dict[str, Any]]:
    from app.services.wechat_cs_channel import (
        device_has_contact_profile_capability,
        validate_bound_device_for_sub,
    )

    fresh_sub = await session.get(ServiceSubscription, sub_id)
    if fresh_sub is None or fresh_sub.status != "active":
        return "SUBSCRIPTION_INACTIVE", {}
    sub_exp = _as_utc(fresh_sub.expires_at)
    if sub_exp is not None and sub_exp < utcnow():
        return "SUBSCRIPTION_INACTIVE", {}
    owner = await session.get(User, fresh_sub.user_id)
    if owner is None or owner.status != "active":
        return "USER_INACTIVE", {}
    if (fresh_sub.channel_type or "device_wechat") != "device_wechat":
        return "CHANNEL_NOT_ENABLED", {}

    fresh_cfg = get_operator_relay_config(fresh_sub)
    if not fresh_cfg["enabled"]:
        return "OPERATOR_RELAY_DISABLED", {}
    if expected_binding_version is not None and int(fresh_sub.binding_version or 1) != int(expected_binding_version):
        return "BINDING_VERSION_MISMATCH", {}
    if expected_relay_binding_version is not None and int(fresh_cfg["relay_binding_version"]) != int(expected_relay_binding_version):
        return "RELAY_BINDING_MISMATCH", {}
    if expected_device_id and (fresh_sub.bound_device_id or "").strip() != expected_device_id.strip():
        return "DEVICE_MISMATCH", {}
    if forward_customer_id:
        active = await find_active_relay_handle_for_customer(session, sub=fresh_sub, customer_id=forward_customer_id)
        if active is None or active.handle_code != handle_code or active.takeover_version != forward_version:
            return "STALE_HANDLE", {}
    if reject_cancelled_pending and (handle_code or "").strip():
        clean_guard_hc = handle_code.strip()
        hc_row = (
            await session.execute(
                select(WeChatCsRelaySession).where(
                    WeChatCsRelaySession.subscription_id == fresh_sub.id,
                    func.trim(WeChatCsRelaySession.handle_code) == clean_guard_hc,
                ).limit(1)
            )
        ).scalar_one_or_none()
        if hc_row is not None and hc_row.status == "cancelled_pending":
            return "HANDLE_CANCELLED_PENDING", {}

    op_chat_name = ""
    op_stable_id = ""
    require_verified_op = False
    pairing_id_out = ""
    if allow_device_verified_pairing:
        pairing = await get_latest_operator_pairing(session, subscription_id=fresh_sub.id)
        if pairing is None or pairing.status != "device_verified":
            return "PAIRING_NOT_DEVICE_VERIFIED", {}
        if expected_pairing_id and pairing.id != expected_pairing_id:
            return "PAIRING_INVALIDATED", {}
        p_exp = _as_utc(pairing.expires_at)
        if p_exp is not None and p_exp < utcnow():
            return "PAIRING_EXPIRED", {}
        if int(pairing.binding_version or 1) != int(fresh_sub.binding_version or 1):
            return "BINDING_VERSION_MISMATCH", {}
        if int(getattr(pairing, "relay_binding_version", 1) or 1) != int(fresh_cfg["relay_binding_version"]):
            return "RELAY_BINDING_MISMATCH", {}
        if (pairing.observed_device_id or "").strip() and (pairing.observed_device_id or "").strip() != (fresh_sub.bound_device_id or "").strip():
            return "DEVICE_MISMATCH", {}
        if (pairing.observed_clone_slot or "").strip() != (fresh_sub.wechat_clone_slot or "primary").strip():
            return "ACCOUNT_SLOT_MISMATCH", {}
        if pairing.observed_identity_confidence == "unverified":
            return "OPERATOR_IDENTITY_UNVERIFIED", {}
        if pairing.observed_identity_confidence == "simulated" and (not fresh_cfg["allow_simulated_identity"] or settings.is_prod):
            return "SIMULATED_IDENTITY_FORBIDDEN", {}
        if pairing.observed_identity_confidence not in ("verified_device", "simulated"):
            return "OPERATOR_IDENTITY_UNVERIFIED", {}
        pairing_id_out = pairing.id
        op_chat_name = (pairing.observed_sender_name or pairing.observed_sender_wechat_id or operator_chat_name_override).strip()
        op_stable_id = (pairing.observed_stable_contact_key or pairing.observed_sender_wechat_id or "").strip()
        if pairing.observed_identity_confidence == "verified_device":
            if not (fresh_sub.wechat_id or "").strip():
                return "WECHAT_ID_UNCONFIGURED", {}
            if op_stable_id == (fresh_sub.wechat_id or "").strip():
                return "CONTACT_IS_SELF_ACCOUNT", {}
        require_verified_op = (
            pairing.observed_identity_confidence == "verified_device"
            or bool((fresh_sub.channel_config_json or {}).get("strict_stable_contact_outbound"))
            or settings.is_prod
        )
    else:
        if fresh_cfg["binding_state"] != "bound" or not fresh_cfg["operator_id"]:
            return "OPERATOR_UNBOUND", {}
        if operator_id and operator_id != fresh_cfg["operator_id"]:
            return "OPERATOR_IDENTITY_MISMATCH", {}
        if fresh_cfg["identity_confidence"] == "unverified":
            return "OPERATOR_IDENTITY_UNVERIFIED", {}
        if fresh_cfg["identity_confidence"] == "simulated" and (not fresh_cfg["allow_simulated_identity"] or settings.is_prod):
            return "SIMULATED_IDENTITY_FORBIDDEN", {}
        if fresh_cfg["identity_confidence"] not in ("verified_device", "simulated"):
            return "OPERATOR_IDENTITY_UNVERIFIED", {}
        if fresh_cfg["identity_confidence"] == "verified_device" and not fresh_cfg.get("stable_contact_id_verified"):
            return "STABLE_CONTACT_ID_UNKNOWN", {}
        op_chat_name = (fresh_cfg["operator_display_name"] or "").strip()
        op_stable_id = (fresh_cfg["operator_wechat_id"] or "").strip()
        require_verified_op = (
            fresh_cfg["identity_confidence"] == "verified_device"
            or bool((fresh_sub.channel_config_json or {}).get("strict_stable_contact_outbound"))
            or settings.is_prod
        )

    if not op_chat_name:
        return "OPERATOR_CHAT_UNBOUND", {}

    dev_row = await session.get(Device, fresh_sub.bound_device_id) if fresh_sub.bound_device_id else None
    if device_has_contact_profile_capability(dev_row, ws_hub, fresh_sub.bound_device_id or ""):
        require_verified_op = True
    if require_verified_op and not op_stable_id:
        return "STABLE_CONTACT_ID_UNKNOWN", {}

    dev_ok, dev_code, _ = await validate_bound_device_for_sub(
        session, ws_hub, fresh_sub, require_identity=True
    )
    if not dev_ok:
        return dev_code, {}

    dup_cust = (
        await session.execute(
            select(WeChatCsCustomer.id)
            .where(
                WeChatCsCustomer.subscription_id == fresh_sub.id,
                func.lower(WeChatCsCustomer.customer_name) == op_chat_name.lower(),
            )
            .limit(1)
        )
    ).scalar_one_or_none()
    if dup_cust is not None:
        return "OPERATOR_CUSTOMER_NAME_COLLISION", {}

    return "", {
        "op_chat_name": op_chat_name,
        "op_stable_id": op_stable_id,
        "require_verified_op": require_verified_op,
        "dev_id": (fresh_sub.bound_device_id or "").strip(),
        "clone_slot": fresh_sub.wechat_clone_slot or "primary",
        "exp_wxid": fresh_sub.wechat_id or "",
        "exp_wxname": fresh_sub.wechat_account_name or "",
        "binding_version": int(fresh_sub.binding_version or 1),
        "relay_binding_version": int(fresh_cfg["relay_binding_version"]),
        "operator_id": fresh_cfg["operator_id"],
        "pairing_id": pairing_id_out,
    }


def _verify_operator_pre_tap_snapshot(
    pre_tap_dict: dict[str, Any],
    *,
    ws_hub,
    device_id: str,
    subscription_id: str,
    binding_version: int,
    clone_slot: str,
    exp_wxid: str,
    exp_wxname: str,
    op_chat_name: str,
    op_stable_id: str,
    require_verified_op: bool,
    used_verified_prepare: bool,
    contact_verification_id: str = "",
    expected_ws_session_id: str = "",
) -> str:
    if not isinstance(pre_tap_dict, dict):
        return "PRE_SEND_TARGET_MISMATCH"
    pre_win_source = str(pre_tap_dict.get("wechat_window_source") or "").strip().lower()
    pre_block_code = str(pre_tap_dict.get("block_error_code") or "").strip()
    if (
        pre_win_source == "dual_app_chooser"
        or pre_block_code in {"DUAL_APP_CHOOSER_ACTIVE", "DUAL_APP_CHOOSER_VISIBLE", "DUAL_WECHAT_CHOOSER_BLOCKED"}
        or is_system_dual_app_chooser(pre_tap_dict, clone_slot=clone_slot or "primary")
    ):
        return "DUAL_APP_CHOOSER_VISIBLE"
    if not pre_tap_dict or not isinstance(pre_tap_dict.get("nodes"), list) or not pre_tap_dict.get("nodes"):
        return "PRE_SEND_TARGET_MISMATCH"
    if used_verified_prepare:
        hub_ok, hub_code, _, _ = verify_hub_contact_credential(
            ws_hub,
            device_id=device_id,
            expected_ws_session_id=expected_ws_session_id,
            contact_verification_id=contact_verification_id,
            subscription_id=subscription_id,
            binding_version=binding_version,
            verified_wechat_id=exp_wxid,
            stable_contact_id=op_stable_id,
            display_name=op_chat_name,
            role="operator",
        )
        if not hub_ok:
            return hub_code
        snap_ok, snap_code, _ = verify_prepared_chat_snapshot(
            pre_tap_dict,
            ws_hub=ws_hub,
            device_id=device_id,
            subscription_id=subscription_id,
            binding_version=binding_version,
            verified_wechat_id=exp_wxid,
            expected_wechat_account_name=exp_wxname,
            stable_contact_id=op_stable_id,
            display_name=op_chat_name,
            role="operator",
            contact_verification_id=contact_verification_id,
            expected_ws_session_id=expected_ws_session_id,
        )
        if not snap_ok:
            return snap_code
        return ""

    pre_pkg = str(pre_tap_dict.get("pkg") or pre_tap_dict.get("package") or "").strip()
    if pre_pkg != WECHAT_PACKAGE:
        return "PRE_SEND_TARGET_MISMATCH"
    if pre_tap_dict.get("is_group") is True:
        return "GROUP_CHAT_FORBIDDEN"
    try:
        _assert_obs_matches_bound_wechat(
            pre_tap_dict,
            expected_clone_slot=clone_slot,
            expected_wechat_id=exp_wxid,
            expected_wechat_account_name=exp_wxname,
        )
    except RuntimeError as acc_exc:
        acc_msg = str(acc_exc)
        if ws_hub is not None and (
            acc_msg.startswith("IN_APP_ACCOUNT_SWITCHED:") or acc_msg.startswith("CLONE_SLOT_MISMATCH:")
        ):
            ws_hub.clear_wechat_verifications(device_id)
        if ":" in acc_msg:
            return acc_msg.split(":", 1)[0].strip() or "PRE_SEND_TARGET_MISMATCH"
        return "PRE_SEND_TARGET_MISMATCH"

    raw_roles = [
        str(pre_tap_dict.get(k) or "").strip().lower()
        for k in ("role", "live_role", "contact_role", "chat_role")
        if str(pre_tap_dict.get(k) or "").strip()
    ]
    norm_roles = {"operator" if r in ("manager", "operator") else r for r in raw_roles}
    if len(norm_roles) > 1 or (norm_roles and norm_roles != {"operator"}):
        return "CONTACT_ROLE_MISMATCH"

    pre_title_ok, detected_title = verify_chat_title(
        pre_tap_dict, op_chat_name, exact_only=require_verified_op
    )
    if not pre_title_ok:
        return "PRE_SEND_TARGET_MISMATCH"
    if _GROUP_TITLE_SUFFIX_RE.search(detected_title or ""):
        return "GROUP_CHAT_FORBIDDEN"

    if require_verified_op:
        pre_obs_verified = pre_tap_dict.get("stable_contact_id_verified") is True
        pre_obs_stable = str(pre_tap_dict.get("verified_stable_contact_id") or "").strip()
        if not pre_obs_verified or pre_obs_stable != op_stable_id:
            return "STABLE_CONTACT_MISMATCH" if pre_obs_stable else "STABLE_CONTACT_UNVERIFIED"
    return ""


_IDEMPOTENT_OUTBOUND_STATUSES = ("ui_displayed", "recorded", "unknown", "needs_review", "pending_delivery")


def _serialize_idempotent_receipt(existing: WeChatCsOperatorMessage) -> dict[str, Any]:
    return {
        "id": existing.id,
        "handle_code": (existing.handle_code or "").strip(),
        "text": existing.content_text,
        "delivery_status": existing.delivery_status,
        "delivered_to_wechat_ui": existing.delivery_status == "ui_displayed",
        "retry_allowed": existing.delivery_status in ("recorded", "failed"),
        "error_code": str((existing.meta_json or {}).get("error_code") or ""),
        "needs_review": existing.delivery_status == "needs_review",
        "idempotent_replay": True,
    }


async def _find_existing_outbound_receipt(
    session: AsyncSession,
    *,
    sub_id: str,
    source_msg_id: str,
    include_failed: bool = False,
) -> WeChatCsOperatorMessage | None:
    if not source_msg_id:
        return None
    statuses = (*_IDEMPOTENT_OUTBOUND_STATUSES, "failed") if include_failed else _IDEMPOTENT_OUTBOUND_STATUSES
    return (
        await session.execute(
            select(WeChatCsOperatorMessage)
            .where(
                WeChatCsOperatorMessage.subscription_id == sub_id,
                WeChatCsOperatorMessage.direction == "outbound",
                WeChatCsOperatorMessage.source_msg_id == source_msg_id,
                WeChatCsOperatorMessage.delivery_status.in_(statuses),
            )
            .order_by(
                case((WeChatCsOperatorMessage.delivery_status == "failed", 1), else_=0).asc(),
                WeChatCsOperatorMessage.created_at.desc(),
            )
            .limit(1)
        )
    ).scalar_one_or_none()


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
    operator_chat_name_override: str = "",
    expected_binding_version: int | None = None,
    expected_relay_binding_version: int | None = None,
    expected_device_id: str = "",
    allow_device_verified_pairing: bool = False,
    reject_cancelled_pending: bool = False,
    upgrade_recorded_msg_id: str = "",
    allow_retry_failed: bool = False,
    forward_customer_id: str = "",
    forward_version: int | None = None,
) -> dict[str, Any]:
    """
    Records an internal system receipt / forwarded customer notice addressed to the bound
    operator private chat (`WeChatCsOperatorMessage`). Never touches `WeChatCsCustomer`
    or customer `WeChatCsInboundEvent`!
    When `deliver_to_device=True`, re-verifies fresh DB authorization, binding versions,
    device ownership/online state, idempotency, and customer-name collision BEFORE sending,
    reserving a `pending_delivery` row under the subscription lock prior to any device RPC.
    """
    clean_src = (receipt_source_msg_id or "").strip()
    clean_handle = (handle_code or "").strip()
    redacted = redact_sensitive_text(text)
    digest = normalize_message_digest(text)

    async with _receipt_serial_lock(sub.id, clean_src):
        retryable_existing_id: str | None = None
        if clean_src:
            async with db.session_factory() as session:
                existing = await _find_existing_outbound_receipt(
                    session,
                    sub_id=sub.id,
                    source_msg_id=clean_src,
                    include_failed=allow_retry_failed,
                )
                if existing is not None:
                    can_upgrade_recorded = (
                        upgrade_recorded_msg_id
                        and deliver_to_device
                        and existing.id == upgrade_recorded_msg_id
                        and existing.delivery_status == "recorded"
                    )
                    can_retry_failed = (
                        allow_retry_failed
                        and deliver_to_device
                        and existing.delivery_status in ("recorded", "failed")
                    )
                    if can_upgrade_recorded or can_retry_failed:
                        retryable_existing_id = existing.id
                    else:
                        return _serialize_idempotent_receipt(existing)

        delivery_status = "recorded"
        error_code = ""
        op_chat_name = ""
        dev_id = ""
        clone_slot = "primary"
        exp_wxid = ""
        exp_wxname = ""
        op_stable_id = ""
        require_verified_op = False
        receipt_verification: dict[str, Any] = {}
        reserved_msg_id: str | None = None

        if deliver_to_device:
            from app.services.wechat_cs_channel import smart_open_customer_chat

            async with db.session_factory() as session:
                guard_err, guard_ctx = await _check_operator_receipt_guard(
                    session,
                    ws_hub,
                    sub_id=sub.id,
                    operator_id=operator_id,
                    operator_chat_name_override=operator_chat_name_override,
                    expected_binding_version=expected_binding_version,
                    expected_relay_binding_version=expected_relay_binding_version,
                    expected_device_id=expected_device_id,
                    allow_device_verified_pairing=allow_device_verified_pairing,
                    handle_code=clean_handle,
                    reject_cancelled_pending=reject_cancelled_pending,
                    forward_customer_id=forward_customer_id, forward_version=forward_version,
                )
            if guard_err == "HANDLE_CANCELLED_PENDING":
                raise ValueError(f"HANDLE_CANCELLED_PENDING: 短号 {clean_handle} 已撤销，不可再发送提醒")
            if guard_err:
                delivery_status = "failed"
                error_code = guard_err
                if retryable_existing_id is not None:
                    reserved_msg_id = retryable_existing_id
            elif _utf16_unit_len(redacted) >= _UI_TREE_MAX_UTF16_UNITS:
                delivery_status = "failed"
                error_code = "OP_RECEIPT_TOO_LONG_UNVERIFIABLE"
                if retryable_existing_id is not None:
                    reserved_msg_id = retryable_existing_id
            else:
                op_tap_sent = False
                op_outcome_verified = False
                op_chat_name = guard_ctx["op_chat_name"]
                op_stable_id = guard_ctx["op_stable_id"]
                require_verified_op = guard_ctx["require_verified_op"]
                dev_id = guard_ctx["dev_id"]
                clone_slot = guard_ctx["clone_slot"]
                exp_wxid = guard_ctx["exp_wxid"]
                exp_wxname = guard_ctx["exp_wxname"]
                eff_expected_bv = (
                    expected_binding_version if expected_binding_version is not None else guard_ctx["binding_version"]
                )
                eff_expected_rv = (
                    expected_relay_binding_version
                    if expected_relay_binding_version is not None
                    else guard_ctx["relay_binding_version"]
                )
                eff_expected_dev = expected_device_id or dev_id
                eff_expected_op_id = operator_id or guard_ctx["operator_id"]
                eff_expected_pairing_id = str(guard_ctx.get("pairing_id") or "")

                async def _recheck_receipt_guard() -> tuple[str, dict[str, Any]]:
                    async with db.session_factory() as session:
                        return await _check_operator_receipt_guard(
                            session,
                            ws_hub,
                            sub_id=sub.id,
                            operator_id=eff_expected_op_id,
                            operator_chat_name_override=operator_chat_name_override,
                            expected_binding_version=eff_expected_bv,
                            expected_relay_binding_version=eff_expected_rv,
                            expected_device_id=eff_expected_dev,
                            allow_device_verified_pairing=allow_device_verified_pairing,
                            expected_pairing_id=eff_expected_pairing_id,
                            handle_code=clean_handle,
                            reject_cancelled_pending=reject_cancelled_pending,
                            forward_customer_id=forward_customer_id, forward_version=forward_version,
                        )

                try:
                    async with device_exec_lock.serial_hold(dev_id, f"op_receipt:{sub.id}:{clean_handle or 'sys'}"):
                        pre_open_err = ""
                        pre_open_ctx: dict[str, Any] = {}
                        async with _locked_subscription_session(db, sub.id) as (session, _locked_sub):
                            existing_locked = await _find_existing_outbound_receipt(
                                session,
                                sub_id=sub.id,
                                source_msg_id=clean_src,
                                include_failed=allow_retry_failed,
                            )
                            upgrading_existing: WeChatCsOperatorMessage | None = None
                            if existing_locked is not None:
                                can_upgrade_locked = (
                                    (
                                        upgrade_recorded_msg_id
                                        and deliver_to_device
                                        and existing_locked.id == upgrade_recorded_msg_id
                                        and existing_locked.delivery_status == "recorded"
                                    )
                                    or (
                                        allow_retry_failed
                                        and deliver_to_device
                                        and existing_locked.delivery_status in ("recorded", "failed")
                                    )
                                )
                                if can_upgrade_locked:
                                    upgrading_existing = existing_locked
                                else:
                                    return _serialize_idempotent_receipt(existing_locked)
                            pre_open_err, pre_open_ctx = await _check_operator_receipt_guard(
                                session,
                                ws_hub,
                                sub_id=sub.id,
                                operator_id=eff_expected_op_id,
                                operator_chat_name_override=operator_chat_name_override,
                                expected_binding_version=eff_expected_bv,
                                expected_relay_binding_version=eff_expected_rv,
                                expected_device_id=eff_expected_dev,
                                allow_device_verified_pairing=allow_device_verified_pairing,
                                expected_pairing_id=eff_expected_pairing_id,
                                handle_code=clean_handle,
                                reject_cancelled_pending=reject_cancelled_pending,
                                forward_customer_id=forward_customer_id, forward_version=forward_version,
                            )
                            if pre_open_err == "HANDLE_CANCELLED_PENDING":
                                raise ValueError(
                                    f"HANDLE_CANCELLED_PENDING: 短号 {clean_handle} 已撤销，不可再发送提醒"
                                )
                            if pre_open_err:
                                delivery_status = "failed"
                                error_code = pre_open_err
                                op_outcome_verified = True
                                if upgrading_existing is not None:
                                    reserved_msg_id = upgrading_existing.id
                            else:
                                op_chat_name = pre_open_ctx["op_chat_name"]
                                op_stable_id = pre_open_ctx["op_stable_id"]
                                require_verified_op = pre_open_ctx["require_verified_op"]
                                clone_slot = pre_open_ctx["clone_slot"]
                                exp_wxid = pre_open_ctx["exp_wxid"]
                                exp_wxname = pre_open_ctx["exp_wxname"]
                                if upgrading_existing is not None:
                                    upgrading_existing.delivery_status = "pending_delivery"
                                    upgrading_existing.content_text = redacted
                                    upgrading_existing.message_digest = digest
                                    upgrading_existing.meta_json = {
                                        **dict(upgrading_existing.meta_json or {}),
                                        "error_code": "",
                                        "deliver_to_device": True,
                                        "reserved_before_rpc": True,
                                        "upgraded_from_recorded": True,
                                        "binding_version": int(pre_open_ctx["binding_version"]),
                                        "relay_binding_version": int(pre_open_ctx["relay_binding_version"]),
                                    }
                                    await session.commit()
                                    reserved_msg_id = upgrading_existing.id
                                else:
                                    reserved_msg = WeChatCsOperatorMessage(
                                        subscription_id=sub.id,
                                        user_id=sub.user_id,
                                        direction="outbound",
                                        operator_id=operator_id,
                                        handle_code=clean_handle,
                                        source_msg_id=clean_src,
                                        message_digest=digest,
                                        content_text=redacted,
                                        delivery_status="pending_delivery",
                                        meta_json={
                                            "error_code": "",
                                            "deliver_to_device": True,
                                            "reserved_before_rpc": True,
                                            "binding_version": int(pre_open_ctx["binding_version"]),
                                            "relay_binding_version": int(pre_open_ctx["relay_binding_version"]),
                                        },
                                    )
                                    session.add(reserved_msg)
                                    await session.commit()
                                    reserved_msg_id = reserved_msg.id

                        if not pre_open_err:
                            used_verified_prepare = False
                            prep_meta: dict[str, Any] = {}
                            prep_ws_session_id = ""
                            pairing_prepare_mode = (
                                await resolve_pairing_test_notice_mode(
                                    db,
                                    ws_hub,
                                    sub_id=sub.id,
                                    device_id=dev_id,
                                    pairing_id=eff_expected_pairing_id,
                                )
                                if (allow_device_verified_pairing and eff_expected_pairing_id)
                                else ""
                            )
                            use_pairing_prepare = pairing_prepare_mode == "prepare"
                            if use_pairing_prepare or (
                                not allow_device_verified_pairing
                                and await should_prepare_operator_chat(
                                    db,
                                    ws_hub,
                                    sub_id=sub.id,
                                    device_id=dev_id,
                                    allow_device_verified_pairing=allow_device_verified_pairing,
                                )
                            ):
                                used_verified_prepare = True
                                ok_open, open_code, _, chat_obs = await prepare_verified_private_chat(
                                    ws_hub,
                                    device_id=dev_id,
                                    subscription_id=sub.id,
                                    binding_version=int(pre_open_ctx["binding_version"]),
                                    verified_wechat_id=exp_wxid,
                                    expected_wechat_account_name=exp_wxname,
                                    stable_contact_id=op_stable_id,
                                    display_name=op_chat_name,
                                    role="operator",
                                    meta_out=prep_meta,
                                )
                                cur_sess = ws_hub.get_session(dev_id) if ws_hub is not None else None
                                prep_ws_session_id = getattr(cur_sess, "ws_session_id", "") if cur_sess is not None else ""
                            elif allow_device_verified_pairing and pairing_prepare_mode != "legacy_open":
                                logger.warning(
                                    "binding_test_notice controlled prepare ineligible; failing closed device=%s sub=%s pairing=%s",
                                    dev_id,
                                    sub.id,
                                    eff_expected_pairing_id,
                                )
                                ok_open, open_code, chat_obs = (
                                    False,
                                    "PAIRING_PREPARE_INELIGIBLE",
                                    {},
                                )
                            else:
                                ok_open, open_code, _, chat_obs = await smart_open_customer_chat(
                                    ws_hub,
                                    dev_id,
                                    clone_slot,
                                    op_chat_name,
                                    expected_wechat_id=exp_wxid,
                                    expected_wechat_account_name=exp_wxname,
                                    expected_stable_contact_id=op_stable_id,
                                    require_verified_stable_contact=require_verified_op,
                                )
                            if not ok_open:
                                delivery_status = "failed"
                                error_code = open_code
                                op_outcome_verified = True
                            else:
                                pre_tap_err, pre_tap_ctx = await _recheck_receipt_guard()
                                if pre_tap_err:
                                    delivery_status = "failed"
                                    error_code = pre_tap_err
                                    op_outcome_verified = True
                                elif isinstance(chat_obs, dict) and chat_obs.get("is_group") is True:
                                    delivery_status = "failed"
                                    error_code = "GROUP_CHAT_FORBIDDEN"
                                    op_outcome_verified = True
                                else:
                                    pre_input_state = inspect_chat_input_state(chat_obs)
                                    if pre_input_state["has_draft"]:
                                        delivery_status = "needs_review"
                                        error_code = "OPERATOR_INPUT_DRAFT_PRESENT"
                                        op_outcome_verified = True
                                    elif pre_input_state["input_count"] != 1 or pre_input_state["input_pos"] is None:
                                        delivery_status = "failed"
                                        error_code = "CHAT_INPUT_TARGET_UNCONFIRMED"
                                        receipt_verification["input_target_verified"] = False
                                        op_outcome_verified = True
                                    else:
                                        op_stable_id = pre_tap_ctx["op_stable_id"]
                                        require_verified_op = pre_tap_ctx["require_verified_op"]
                                        input_pos = pre_input_state["input_pos"]
                                        receipt_verification["input_target_verified"] = True
                                        set_act: dict[str, Any] = {
                                            "type": "set_text",
                                            "x": input_pos[0],
                                            "y": input_pos[1],
                                            "text": redacted,
                                            "clear_first": False,
                                            "submit": False,
                                        }
                                        if require_verified_op and op_stable_id:
                                            set_act["expected_stable_contact_id"] = op_stable_id
                                            set_act["require_verified_stable_contact"] = True
                                        set_res = await ws_hub.call_rpc(
                                            dev_id,
                                            "action.exec",
                                            {
                                                "action": set_act,
                                                "executor": "auto",
                                                "fallback": "esp32",
                                                "humanize": "stealth",
                                            },
                                        )
                                        if set_res.get("ok") is not True:
                                            delivery_status = "failed"
                                            error_code = str(set_res.get("error_code") or "OP_RECEIPT_SET_TEXT_FAILED")
                                            op_outcome_verified = True
                                        else:
                                            await asyncio.sleep(0.4)
                                            tap_guard_err, tap_guard_ctx = await _recheck_receipt_guard()
                                            if tap_guard_err:
                                                delivery_status = "failed"
                                                error_code = tap_guard_err
                                                op_outcome_verified = True
                                            else:
                                                pre_tap_raw = await ws_hub.call_rpc(
                                                    dev_id,
                                                    "observe.snapshot",
                                                    {
                                                        "include_tree": True,
                                                        "include_screenshot": False,
                                                        "som_overlay": False,
                                                        "max_nodes": 120,
                                                        **(
                                                            {"purpose": "verified_send_chat"}
                                                            if (used_verified_prepare or require_verified_op)
                                                            else {}
                                                        ),
                                                    },
                                                )
                                                pre_tap_obs = unwrap_observation(pre_tap_raw)
                                                pre_tap_dict = pre_tap_obs if isinstance(pre_tap_obs, dict) else {}
                                                op_chat_name = tap_guard_ctx["op_chat_name"]
                                                op_stable_id = tap_guard_ctx["op_stable_id"]
                                                require_verified_op = tap_guard_ctx["require_verified_op"]
                                                clone_slot = tap_guard_ctx["clone_slot"]
                                                exp_wxid = tap_guard_ctx["exp_wxid"]
                                                exp_wxname = tap_guard_ctx["exp_wxname"]
                                                pre_tap_err_code = (
                                                    "PRE_SEND_TARGET_MISMATCH"
                                                    if isinstance(pre_tap_raw, dict) and pre_tap_raw.get("ok") is False
                                                    else _verify_operator_pre_tap_snapshot(
                                                        pre_tap_dict,
                                                        ws_hub=ws_hub,
                                                        device_id=dev_id,
                                                        subscription_id=sub.id,
                                                        binding_version=int(tap_guard_ctx["binding_version"]),
                                                        clone_slot=clone_slot,
                                                        exp_wxid=exp_wxid,
                                                        exp_wxname=exp_wxname,
                                                        op_chat_name=op_chat_name,
                                                        op_stable_id=op_stable_id,
                                                        require_verified_op=require_verified_op,
                                                        used_verified_prepare=used_verified_prepare,
                                                        contact_verification_id=str(prep_meta.get("contact_verification_id") or ""),
                                                        expected_ws_session_id=prep_ws_session_id,
                                                    )
                                                )
                                                if pre_tap_err_code:
                                                    delivery_status = "failed"
                                                    error_code = pre_tap_err_code
                                                    receipt_verification["pre_tap_target_verified"] = False
                                                    op_outcome_verified = True
                                                else:
                                                    pre_tap_state = inspect_chat_input_state(pre_tap_dict)
                                                    if pre_tap_state["input_count"] != 1 or pre_tap_state["send_count"] != 1 or pre_tap_state["send_pos"] is None:
                                                        delivery_status = "failed"
                                                        error_code = "PRE_SEND_TARGET_UNCONFIRMED"
                                                        receipt_verification["pre_tap_target_verified"] = False
                                                        op_outcome_verified = True
                                                    else:
                                                        actual_input_text = pre_tap_state["input_text"]
                                                        text_matches = (
                                                            _utf16_unit_len(redacted) < _UI_TREE_MAX_UTF16_UNITS
                                                            and _utf16_unit_len(actual_input_text) < _UI_TREE_MAX_UTF16_UNITS
                                                            and actual_input_text == redacted
                                                        )
                                                        if not text_matches:
                                                            delivery_status = "failed"
                                                            error_code = "PRE_SEND_INPUT_TEXT_MISMATCH"
                                                            receipt_verification["pre_tap_target_verified"] = True
                                                            receipt_verification["pre_tap_text_verified"] = False
                                                            op_outcome_verified = True
                                                        else:
                                                            final_guard_err, final_guard_ctx = await _recheck_receipt_guard()
                                                            if final_guard_err:
                                                                delivery_status = "failed"
                                                                error_code = final_guard_err
                                                                op_outcome_verified = True
                                                            else:
                                                                op_stable_id = final_guard_ctx["op_stable_id"]
                                                                require_verified_op = final_guard_ctx["require_verified_op"]
                                                                send_pos = pre_tap_state["send_pos"]
                                                                receipt_verification["pre_tap_target_verified"] = True
                                                                receipt_verification["pre_tap_text_verified"] = True
                                                                op_tap_sent = True
                                                                tap_act: dict[str, Any] = {"type": "tap", "x": send_pos[0], "y": send_pos[1]}
                                                                if require_verified_op and op_stable_id:
                                                                    tap_act["expected_stable_contact_id"] = op_stable_id
                                                                    tap_act["require_verified_stable_contact"] = True
                                                                try:
                                                                    tap_res = await ws_hub.call_rpc(
                                                                        dev_id,
                                                                        "action.exec",
                                                                        {
                                                                            "action": tap_act,
                                                                            "executor": "auto",
                                                                            "fallback": "esp32",
                                                                            "humanize": "stealth",
                                                                            "return_observe": True,
                                                                            **(
                                                                                {"purpose": "verified_send_chat"}
                                                                                if (used_verified_prepare or require_verified_op)
                                                                                else {}
                                                                            ),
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
                                                                        if (used_verified_prepare or require_verified_op) and (
                                                                            not isinstance(post_obs, dict)
                                                                            or not (post_obs.get("nodes") or [])
                                                                        ):
                                                                            try:
                                                                                snap_after = await ws_hub.call_rpc(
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
                                                                                post_obs = unwrap_observation(snap_after)
                                                                            except RpcCallError:
                                                                                post_obs = {}
                                                                        verdict, _ = verify_message_displayed_in_chat(
                                                                            post_obs if isinstance(post_obs, dict) else {}, redacted
                                                                        )
                                                                        delivery_status = "ui_displayed" if verdict == "ui_displayed" else ("failed" if verdict == "failed" else "unknown")
                                                                        if delivery_status == "unknown":
                                                                            error_code = "OP_RECEIPT_VERIFY_INCONCLUSIVE"
                            op_outcome_verified = True
                except asyncio.CancelledError:
                    if not op_outcome_verified:
                        if op_tap_sent:
                            delivery_status = "unknown"
                            error_code = "OP_RECEIPT_SEND_UNKNOWN"
                        else:
                            delivery_status = "failed"
                            error_code = "WS_DISCONNECTED"

                    async def _persist_cancelled_receipt() -> None:
                        cancel_meta = {
                            "error_code": error_code,
                            "deliver_to_device": deliver_to_device,
                            **receipt_verification,
                        }
                        async with db.session_factory() as session:
                            if reserved_msg_id is not None:
                                row = await session.get(WeChatCsOperatorMessage, reserved_msg_id)
                                if row is not None:
                                    row.delivery_status = delivery_status
                                    row.meta_json = {**dict(row.meta_json or {}), **cancel_meta}
                                    await session.commit()
                                    return
                            session.add(
                                WeChatCsOperatorMessage(
                                    subscription_id=sub.id,
                                    user_id=sub.user_id,
                                    direction="outbound",
                                    operator_id=operator_id,
                                    handle_code=clean_handle,
                                    source_msg_id=clean_src,
                                    message_digest=digest,
                                    content_text=redacted,
                                    delivery_status=delivery_status,
                                    meta_json=cancel_meta,
                                )
                            )
                            await session.commit()

                    persist_task = asyncio.ensure_future(_persist_cancelled_receipt())
                    try:
                        await asyncio.shield(persist_task)
                    except asyncio.CancelledError:
                        await persist_task
                    raise
                except RuntimeError as exc:
                    delivery_status = "unknown" if op_tap_sent else "failed"
                    msg_err = str(exc)
                    error_code = msg_err.split(":", 1)[0].strip() if ":" in msg_err else "DEVICE_BUSY"
                except RpcCallError:
                    delivery_status = "unknown" if op_tap_sent else "failed"
                    error_code = "OP_RECEIPT_SEND_UNKNOWN" if op_tap_sent else "DEVICE_RPC_ERROR"
                except Exception as exc:
                    if isinstance(exc, ValueError) and str(exc).startswith("HANDLE_CANCELLED_PENDING:"):
                        raise
                    delivery_status = "unknown" if op_tap_sent else "failed"
                    error_code = "OP_RECEIPT_SEND_UNKNOWN" if op_tap_sent else "DEVICE_EXEC_ERROR"

        meta_payload: dict[str, Any] = {
            "error_code": error_code,
            "deliver_to_device": deliver_to_device,
            **receipt_verification,
        }
        if delivery_status == "needs_review":
            meta_payload["needs_review"] = True
            meta_payload["draft_detected"] = True

        if reserved_msg_id is not None:
            async with db.session_factory() as session:
                row = await session.get(WeChatCsOperatorMessage, reserved_msg_id)
                if row is None:
                    raise RuntimeError(f"Reserved operator message {reserved_msg_id} missing")
                row.delivery_status = delivery_status
                row.meta_json = {**dict(row.meta_json or {}), **meta_payload}
                await session.commit()
                return {
                    "id": row.id,
                    "handle_code": clean_handle,
                    "text": redacted,
                    "delivery_status": delivery_status,
                    "delivered_to_wechat_ui": delivery_status == "ui_displayed",
                    "retry_allowed": delivery_status in ("recorded", "failed"),
                    "error_code": error_code,
                    "needs_review": delivery_status == "needs_review",
                    "idempotent_replay": False,
                }

        if reject_cancelled_pending and clean_handle:
            async with _locked_subscription_session(db, sub.id) as (session, _locked_sub):
                existing_locked = await _find_existing_outbound_receipt(
                    session,
                    sub_id=sub.id,
                    source_msg_id=clean_src,
                )
                if existing_locked is not None:
                    return _serialize_idempotent_receipt(existing_locked)
                hc_stmt = (
                    select(WeChatCsRelaySession)
                    .where(
                        WeChatCsRelaySession.subscription_id == sub.id,
                        func.trim(WeChatCsRelaySession.handle_code) == clean_handle,
                    )
                    .execution_options(populate_existing=True)
                    .limit(1)
                )
                if db.engine.dialect.name != "sqlite":
                    hc_stmt = hc_stmt.with_for_update()
                hc_row = (await session.execute(hc_stmt)).scalar_one_or_none()
                if hc_row is not None and hc_row.status == "cancelled_pending":
                    raise ValueError(f"HANDLE_CANCELLED_PENDING: 短号 {clean_handle} 已撤销，不可再发送提醒")
                msg = WeChatCsOperatorMessage(
                    subscription_id=sub.id,
                    user_id=sub.user_id,
                    direction="outbound",
                    operator_id=operator_id,
                    handle_code=clean_handle,
                    source_msg_id=clean_src,
                    message_digest=digest,
                    content_text=redacted,
                    delivery_status=delivery_status,
                    meta_json=meta_payload,
                )
                session.add(msg)
                await session.commit()
                return {
                    "id": msg.id,
                    "handle_code": clean_handle,
                    "text": redacted,
                    "delivery_status": delivery_status,
                    "delivered_to_wechat_ui": delivery_status == "ui_displayed",
                    "retry_allowed": delivery_status in ("recorded", "failed"),
                    "error_code": error_code,
                    "needs_review": delivery_status == "needs_review",
                    "idempotent_replay": False,
                }

        async with db.session_factory() as session:
            msg = WeChatCsOperatorMessage(
                subscription_id=sub.id,
                user_id=sub.user_id,
                direction="outbound",
                operator_id=operator_id,
                handle_code=clean_handle,
                source_msg_id=clean_src,
                message_digest=digest,
                content_text=redacted,
                delivery_status=delivery_status,
                meta_json=meta_payload,
            )
            session.add(msg)
            await session.commit()
            return {
                "id": msg.id,
                "handle_code": clean_handle,
                "text": redacted,
                "delivery_status": delivery_status,
                "delivered_to_wechat_ui": delivery_status == "ui_displayed",
                "retry_allowed": delivery_status in ("recorded", "failed"),
                "error_code": error_code,
                "needs_review": delivery_status == "needs_review",
                "idempotent_replay": False,
            }


def _format_operator_inbound_notice(
    handle_code: str,
    customer_name: str,
    inbound_seq: int,
    incoming_text: str,
) -> str:
    display_name = _redacted_receipt_customer_name(customer_name)
    redacted_body = redact_sensitive_text(incoming_text)
    full_text = redact_sensitive_text(
        f"[{handle_code}] 客户「{display_name}」新消息(#{inbound_seq}): {redacted_body}"
    )
    if _utf16_unit_len(full_text) <= _OPERATOR_RECEIPT_MAX_UTF16_UNITS:
        return full_text
    suffix = f"…（超长摘要，发「记录 {handle_code}」查全文）"
    prefix_a = f"[{handle_code}] 客户「"
    prefix_b = f"」新消息摘要(#{inbound_seq}): "
    max_name_units = max(
        4,
        min(
            24,
            _OPERATOR_RECEIPT_MAX_UTF16_UNITS
            - _utf16_unit_len(prefix_a)
            - _utf16_unit_len(prefix_b)
            - _utf16_unit_len(suffix)
            - 24,
        ),
    )
    prefix = redact_sensitive_text(
        f"{prefix_a}{_truncate_utf16_emoji_safe(display_name, max_name_units, '…')}{prefix_b}"
    )
    while max_name_units > 0 and _utf16_unit_len(prefix) > _utf16_unit_len(prefix_a) + _utf16_unit_len(prefix_b) + max_name_units:
        max_name_units -= 1
        prefix = redact_sensitive_text(
            f"{prefix_a}{_truncate_utf16_emoji_safe(display_name, max_name_units, '…')}{prefix_b}"
        )
    body_budget = max(
        0,
        _OPERATOR_RECEIPT_MAX_UTF16_UNITS - _utf16_unit_len(prefix) - _utf16_unit_len(suffix),
    )
    while body_budget >= 0:
        preview = _truncate_utf16_emoji_safe(redacted_body, body_budget)
        cand = redact_sensitive_text(f"{prefix}{preview}{suffix}")
        if _utf16_unit_len(cand) <= _OPERATOR_RECEIPT_MAX_UTF16_UNITS:
            return cand
        body_budget -= 1
    return _fit_redacted_utf16_text(f"{prefix}{suffix}")


def _pending_forwards():
    event = WeChatCsInboundEvent
    return select(event).where(
        event.event_type == "inbound_message",
        event.meta_json["forward_status"].as_string() == "pending",
    )


async def cancel_customer_forwards(session, sub_id: str, customer_id: str = "") -> None:
    query = _pending_forwards().where(WeChatCsInboundEvent.subscription_id == sub_id)
    if customer_id:
        query = query.where(WeChatCsInboundEvent.customer_id == customer_id)
    for ev in (await session.scalars(query.with_for_update())).all():
        ev.meta_json = {**ev.meta_json, "forward_status": "cancelled"}


async def retry_customer_forward(db, ws_hub, event_id: str) -> None:
    # Both duplicate reports and the background loop can wake the same pending event.
    async with _receipt_serial_lock("forward-event", event_id):
        await _deliver_pending_forward(db, ws_hub, event_id)


async def _deliver_pending_forward(db, ws_hub, event_id: str) -> None:
    """Recover from a lost ACK or interrupted worker using the original event, never a replay payload."""
    async with db.session_factory() as session:
        ev = await session.get(WeChatCsInboundEvent, event_id)
        if ev is None or ev.meta_json.get("forward_status") != "pending":
            return
        meta = ev.meta_json
    try:
        receipt = await forward_customer_inbound_to_operator(
            db, ws_hub, sub_id=ev.subscription_id, customer_id=ev.customer_id,
            customer_name=ev.customer_name, incoming_text=ev.content_text, inbound_seq=ev.seq,
            deliver_to_device=True, expected_handle=meta["forward_handle"],
            expected_takeover=meta["takeover_version"], expected_binding=ev.binding_version,
            expected_relay=meta["forward_relay_version"],
        )
    except Exception as exc:
        logger.warning("Operator forward interrupted event=%s type=%s", event_id, type(exc).__name__)
        receipt = None
    outcome = (receipt or {}).get("delivery_status")
    # The durable pending_delivery reservation is made before any device RPC.
    # A crash at that point requires review, never a second tap.
    status = "unknown" if outcome == "pending_delivery" else outcome
    if status not in ("ui_displayed", "unknown", "needs_review", "cancelled"):
        status = "pending"
    async with db.session_factory() as session:
        current = await session.scalar(_pending_forwards().where(
            WeChatCsInboundEvent.id == event_id
        ).with_for_update())
        if current is not None:
            attempts = int(current.meta_json.get("forward_attempts", 0)) + 1
            current.meta_json = {
                **current.meta_json, "forward_status": status, "forward_attempts": attempts,
                "forward_retry_at": int(utcnow().timestamp()) + min(300, 10 * attempts),
            }
            await session.commit()


async def retry_pending_customer_forwards(db, ws_hub) -> None:
    event = WeChatCsInboundEvent
    due = event.meta_json["forward_retry_at"].as_integer()
    async with db.session_factory() as session:
        ids = (await session.scalars(
            _pending_forwards().with_only_columns(event.id)
            .where(or_(due.is_(None), due <= int(utcnow().timestamp())))
            .order_by(event.created_at).limit(8)
        )).all()
    for event_id in ids:
        await retry_customer_forward(db, ws_hub, event_id)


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
    expected_handle: str = "",
    expected_takeover: int | None = None,
    expected_binding: int | None = None,
    expected_relay: int | None = None,
) -> dict[str, Any] | None:
    """Forwards a newly captured message from a taken-over customer to the bound operator."""
    async with db.session_factory() as session:
        sub = await session.get(ServiceSubscription, sub_id)
        if sub is None or sub.status != "active":
            return {"delivery_status": "cancelled"} if expected_handle else None
        cfg = get_operator_relay_config(sub)
        if not cfg["enabled"] or cfg["binding_state"] != "bound":
            return {"delivery_status": "cancelled"} if expected_handle else None
        handle = await find_active_relay_handle_for_customer(session, sub=sub, customer_id=customer_id)
        if handle is None:
            return {"delivery_status": "cancelled"} if expected_handle else None
        if expected_handle and (
            handle.handle_code != expected_handle or handle.takeover_version != expected_takeover
            or handle.binding_version != expected_binding or handle.relay_binding_version != expected_relay
        ):
            return {"delivery_status": "cancelled"}
        relay_text = _format_operator_inbound_notice(
            handle.handle_code,
            customer_name,
            inbound_seq,
            incoming_text,
        )
        op_id = handle.operator_id
        h_code = handle.handle_code
        exp_bv = int(sub.binding_version or 1)
        exp_rv = int(cfg["relay_binding_version"])
        exp_dev = (sub.bound_device_id or "").strip()

    return await send_operator_receipt(
        db,
        ws_hub,
        sub=sub,
        operator_id=op_id,
        handle_code=h_code,
        text=relay_text,
        deliver_to_device=deliver_to_device,
        receipt_source_msg_id=f"fwd:{sub_id}:{h_code}:{inbound_seq}",
        expected_binding_version=exp_bv,
        expected_relay_binding_version=exp_rv,
        expected_device_id=exp_dev,
        allow_retry_failed=bool(deliver_to_device and expected_handle),
        forward_customer_id=customer_id,
        forward_version=handle.takeover_version,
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
    stable_contact_id: str = "",
    stable_contact_id_verified: bool = False,
    identity_confidence: str = "unverified",
    from_authenticated_device_ws: bool = False,
    is_self_echo: bool = False,
    is_quote_reply: bool = False,
    quoted_msg_id: str = "",
    quoted_sender_account: str = "",
    expected_sticky_handle_code: str = "",
    deliver_receipt_to_device: bool = False,
    dispatcher=None,
    webhooks=None,
    ack_callback=None,
) -> dict[str, Any]:
    from app.services.wechat_cs_channel import (
        append_channel_event,
        apply_customer_takeover_or_release,
        execute_idempotent_outbound_send,
    )

    clean_text = text or ""
    post_commit_result: dict[str, Any] | None = None
    post_commit_receipt_kwargs: dict[str, Any] | None = None
    async with _locked_subscription_session(db, sub_id) as (session, sub):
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
        if parse_pairing_code(clean_text) is None and not from_authenticated_device_ws and (identity_confidence == "verified_device" or stable_contact_id_verified):
            return {
                "ok": False,
                "status": "rejected",
                "command_kind": "unauthorized",
                "error_code": "DEVICE_WS_EVIDENCE_REQUIRED",
                "detail": "真机核验身份证据仅允许通过已认证设备 WebSocket 上报，拒绝通用注入",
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

        clean_src_msg = (source_msg_id or "").strip()
        dedupe_cond = WeChatCsOperatorCommand.dedupe_key == eff_dedupe
        if clean_src_msg:
            dedupe_cond = or_(
                WeChatCsOperatorCommand.dedupe_key == eff_dedupe,
                WeChatCsOperatorCommand.source_msg_id == clean_src_msg,
            )
        existing = (
            await session.execute(
                select(WeChatCsOperatorCommand).where(
                    WeChatCsOperatorCommand.subscription_id == sub.id,
                    dedupe_cond,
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

        # 2.5 Time-limited single-use pairing code interception (NEVER enters customer queue!)
        pairing_code = parse_pairing_code(clean_text)
        if pairing_code is not None:
            now = utcnow()
            from app.services.wechat_cs_channel import evaluate_device_verification_capability

            pending_rows = list(
                (
                    await session.execute(
                        select(WeChatCsOperatorPairing)
                        .where(
                            WeChatCsOperatorPairing.subscription_id == sub.id,
                            WeChatCsOperatorPairing.status == "pending",
                        )
                        .order_by(WeChatCsOperatorPairing.created_at.desc())
                    )
                ).scalars().all()
            )
            matched_pair: WeChatCsOperatorPairing | None = None
            code_digest = hash_secret(pairing_code)
            for cand in pending_rows:
                exp_at = _as_utc(cand.expires_at)
                if exp_at is not None and exp_at < now:
                    cand.status = "expired"
                    cand.updated_at = now
                    continue
                if constant_time_equals(cand.code_hash, code_digest):
                    matched_pair = cand
                    break

            if matched_pair is None:
                resp = "一次性配对码无效或已过期，请勿使用旧配对码"
                cmd_row = await _save_cmd(
                    command_kind="pairing",
                    status="rejected",
                    error_code="PAIRING_CODE_INVALID",
                    response_text=resp,
                    eff_conf="unverified",
                )
                await session.commit()
                return {
                    "ok": False,
                    "status": "rejected",
                    "command_kind": "pairing",
                    "error_code": "PAIRING_CODE_INVALID",
                    "detail": resp,
                    "command": serialize_operator_command(cmd_row),
                }

            sub_dev = (sub.bound_device_id or "").strip()
            sub_slot = (sub.wechat_clone_slot or "primary").strip()
            clean_slot = (clone_slot or "").strip()
            dev_row = await session.get(Device, sub_dev) if sub_dev else None
            cap = evaluate_device_verification_capability(dev_row, ws_hub, sub)

            gap_err = ""
            gap_code = ""
            if not sub_dev or (device_id and device_id.strip() != sub_dev):
                gap_code = "DEVICE_MISMATCH"
                gap_err = f"配对消息来源设备（{device_id or '未知'}）与订阅绑定设备（{sub_dev or '未绑定'}）不匹配"
            elif not clean_slot or clean_slot != sub_slot:
                gap_code = "ACCOUNT_SLOT_MISMATCH"
                gap_err = f"配对消息微信槽位（{clean_slot or '缺失'}）与客服绑定槽位（{sub_slot}）不匹配（禁止跨分身配对）"

            if gap_code:
                cmd_row = await _save_cmd(
                    command_kind="pairing",
                    status="rejected",
                    error_code=gap_code,
                    response_text=gap_err,
                    eff_conf="unverified",
                    meta={"pairing_id": matched_pair.id},
                )
                await session.commit()
                return {
                    "ok": False,
                    "status": "rejected",
                    "command_kind": "pairing",
                    "error_code": gap_code,
                    "detail": gap_err,
                    "pairing": serialize_operator_pairing(matched_pair),
                    "command": serialize_operator_command(cmd_row),
                }

            if not cap["device_online"]:
                gap_code = "DEVICE_OFFLINE"
                gap_err = "绑定手机未在线连接 WebSocket，禁止通过纯 HTTP 自报完成配对核验"
            elif not cap["supports_stable_contact_id"] or not cap["supports_clone_slot_isolation"]:
                gap_code = "DEVICE_CAPABILITY_MISSING"
                gap_err = "；".join(cap["gaps"]) or "设备不具备稳定联系人与主分身隔离核验能力"
            elif not (stable_contact_id or "").strip():
                gap_code = "STABLE_CONTACT_EVIDENCE_MISSING"
                gap_err = "仅有微信昵称或一次性配对码，缺少设备上报的稳定联系人证据（stable_contact_id），保持未核实"
            elif matched_pair.expected_operator_wechat_id and (sender_wechat_id or "").strip() != matched_pair.expected_operator_wechat_id:
                gap_code = "OPERATOR_IDENTITY_MISMATCH"
                gap_err = "发送者微信号与管理员预设经理微信号不一致"

            eff_pair_conf = "unverified"
            if not gap_code:
                if cap["is_simulated_device"]:
                    if settings.is_prod or not cfg["allow_simulated_identity"] or identity_confidence == "verified_device" or stable_contact_id_verified:
                        gap_code = "SIMULATED_IDENTITY_FORBIDDEN"
                        gap_err = "模拟设备不得在非显式演练配置下伪装为真机核验"
                    else:
                        eff_pair_conf = "simulated"
                elif not from_authenticated_device_ws or not stable_contact_id_verified:
                    gap_code = "DEVICE_WS_EVIDENCE_REQUIRED"
                    gap_err = "真机配对核验必须经由已认证设备 WS 的个人资料页实证上报"
                else:
                    eff_pair_conf = "verified_device"

            matched_pair.observed_sender_name = (sender_display_name or "").strip()
            matched_pair.observed_sender_wechat_id = (sender_wechat_id or "").strip()
            matched_pair.observed_stable_contact_key = (stable_contact_id or "").strip()
            matched_pair.observed_device_id = (device_id or sub_dev).strip()
            matched_pair.observed_clone_slot = clean_slot
            matched_pair.observed_identity_confidence = eff_pair_conf
            matched_pair.updated_at = now

            if gap_code:
                matched_pair.status = "blocked_unverified"
                matched_pair.verification_gap = gap_err
                cmd_row = await _save_cmd(
                    command_kind="pairing",
                    status="blocked",
                    error_code=gap_code,
                    response_text=gap_err,
                    eff_conf="unverified",
                    meta={"pairing_id": matched_pair.id, "verification_gap": gap_err},
                )
                await session.commit()
                return {
                    "ok": False,
                    "status": "blocked",
                    "command_kind": "pairing",
                    "error_code": gap_code,
                    "detail": gap_err,
                    "pairing": serialize_operator_pairing(matched_pair),
                    "command": serialize_operator_command(cmd_row),
                }

            matched_pair.status = "device_verified"
            matched_pair.verification_gap = ""
            matched_pair.verified_at = now
            resp = f"配对指令已核验联系人证据（待管理员发送无客户数据测试提醒并确认实收，当前不可接管）"
            cmd_row = await _save_cmd(
                command_kind="pairing",
                status="executed",
                response_text=resp,
                eff_conf=eff_pair_conf,
                meta={"pairing_id": matched_pair.id, "stable_contact_id": matched_pair.observed_stable_contact_key},
            )
            await session.commit()
            return {
                "ok": True,
                "status": "executed",
                "command_kind": "pairing",
                "response_text": resp,
                "pairing": serialize_operator_pairing(matched_pair),
                "command": serialize_operator_command(cmd_row),
            }

        # 3. Strict operator identity verification (BEFORE trusting any command or handle!)
        id_ok, id_err, id_detail, eff_conf = verify_operator_identity(
            sub,
            sender_display_name=sender_display_name,
            sender_wechat_id=sender_wechat_id,
            device_id=device_id,
            clone_slot=clone_slot,
            identity_confidence=identity_confidence,
            stable_contact_id=stable_contact_id,
            stable_contact_id_verified=stable_contact_id_verified,
            from_authenticated_device_ws=from_authenticated_device_ws,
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

        async def _commit_cmd_or_dedupe(cmd_row: WeChatCsOperatorCommand) -> dict[str, Any] | None:
            try:
                await session.commit()
                return None
            except IntegrityError:
                await session.rollback()
                winner = (
                    await session.execute(
                        select(WeChatCsOperatorCommand)
                        .where(
                            WeChatCsOperatorCommand.subscription_id == sub.id,
                            WeChatCsOperatorCommand.dedupe_key == eff_dedupe,
                        )
                        .limit(1)
                    )
                ).scalar_one_or_none()
                if winner is not None:
                    return {
                        "ok": winner.status in ("executed", "ui_displayed"),
                        "deduplicated": True,
                        "status": "deduplicated",
                        "command_kind": winner.command_kind,
                        "error_code": winner.error_code,
                        "response_text": winner.response_text,
                        "command": serialize_operator_command(winner),
                    }
                raise

        def _queue_post_commit_receipt(
            pre_res: dict[str, Any],
            *,
            receipt_handle_code: str,
            receipt_text: str,
            receipt_source_suffix: str,
        ) -> None:
            nonlocal post_commit_result, post_commit_receipt_kwargs
            post_commit_result = pre_res
            post_commit_receipt_kwargs = {
                "sub": sub,
                "operator_id": cfg["operator_id"],
                "handle_code": receipt_handle_code,
                "text": receipt_text,
                "deliver_to_device": deliver_receipt_to_device,
                "receipt_source_msg_id": f"rcpt:{eff_dedupe}:{receipt_source_suffix}",
                "expected_binding_version": int(sub.binding_version or 1),
                "expected_relay_binding_version": int(cfg["relay_binding_version"]),
                "expected_device_id": (sub.bound_device_id or "").strip(),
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
            dup_res = await _commit_cmd_or_dedupe(cmd_row)
            if dup_res is not None:
                return dup_res
            _queue_post_commit_receipt(
                {
                    "ok": False,
                    "status": "blocked",
                    "command_kind": "quote_blocked",
                    "error_code": q_err,
                    "detail": q_detail,
                    "missing_evidence": q_missing,
                    "real_device_verification_required": True,
                    "command": serialize_operator_command(cmd_row),
                },
                receipt_handle_code="",
                receipt_text=q_detail,
                receipt_source_suffix="quote_blocked",
            )
        else:
            # 5. Strict short-code command parsing (optional sticky single-active-handle reply when enabled)
            parsed = parse_operator_command(clean_text)
            kind = parsed["kind"]
            handle_code = parsed["handle_code"]
            body = parsed["body"]
            implicit_active_handle = False
            ambiguous_active_codes: list[str] = []
            sticky_mismatch_resp = ""
            clean_expected_sticky = _normalize_operator_command_glyphs(expected_sticky_handle_code or "").strip()
            if (
                kind == "bare_text_blocked"
                and settings.wechat_cs_sticky_operator_relay
                and eff_conf == "verified_device"
                and clean_text.strip()
            ):
                active_rows = list(
                    (
                        await session.execute(
                            select(WeChatCsRelaySession).where(
                                WeChatCsRelaySession.subscription_id == sub.id,
                                WeChatCsRelaySession.operator_id == cfg["operator_id"],
                                WeChatCsRelaySession.status == "active_takeover",
                                WeChatCsRelaySession.binding_version == int(sub.binding_version or 1),
                                WeChatCsRelaySession.relay_binding_version == int(cfg["relay_binding_version"]),
                            )
                        )
                    ).scalars().all()
                )
                now_sticky = utcnow()
                live_active = [
                    r for r in active_rows
                    if _as_utc(r.expires_at) is None or _as_utc(r.expires_at) >= now_sticky
                ]
                if len(live_active) == 1:
                    live_code = str(live_active[0].handle_code)
                    if not clean_expected_sticky:
                        sticky_mismatch_resp = f"未识别画面短号，已阻断自动发送，请使用「回 {live_code} 正文」确认。"
                    elif clean_expected_sticky != live_code:
                        sticky_mismatch_resp = (
                            f"当前活动接管短号已变更为 {live_code}（与画面短号 {clean_expected_sticky} 不一致），"
                            f"为防串单已阻断自动发送，请使用「回 {live_code} 正文」确认。"
                        )
                    else:
                        kind = "reply"
                        handle_code = live_code
                        body = clean_text.strip()
                        implicit_active_handle = True
                elif len(live_active) >= 2:
                    ambiguous_active_codes = sorted({str(r.handle_code) for r in live_active})

            if kind in ("bare_text_blocked", "unknown_command"):
                if sticky_mismatch_resp:
                    err_code = "STICKY_HANDLE_MISMATCH"
                    resp = sticky_mismatch_resp
                elif ambiguous_active_codes:
                    err_code = "AMBIGUOUS_ACTIVE_HANDLES"
                    codes_label = "、".join(ambiguous_active_codes)
                    resp = f"当前您同时接管了多个会话（{codes_label}），请用「回 {ambiguous_active_codes[0]} 正文」指定回复对象，避免发错客户。"
                else:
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
                dup_res = await _commit_cmd_or_dedupe(cmd_row)
                if dup_res is not None:
                    return dup_res
                _queue_post_commit_receipt(
                    {
                        "ok": False,
                        "status": "blocked",
                        "command_kind": kind,
                        "error_code": err_code,
                        "detail": resp,
                        "command": serialize_operator_command(cmd_row),
                    },
                    receipt_handle_code="",
                    receipt_text=resp,
                    receipt_source_suffix=kind,
                )
            else:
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
                was_active_before_expiry = handle.status == "active_takeover"
                if exp is not None and exp < utcnow() and handle.status in ("pending_takeover", "active_takeover"):
                    handle.status = "expired"
                    handle.closed_at = utcnow()
                # A pending pause also increments takeover_version. Only an executed takeover
                # for this exact handle and binding proves prior acceptance after expiry.
                if kind == "release" and handle.status == "expired" and not was_active_before_expiry:
                    cmd = WeChatCsOperatorCommand
                    was_active_before_expiry = (await session.scalar(select(cmd.id).where(
                        cmd.subscription_id == sub.id, cmd.customer_id == handle.customer_id,
                        cmd.handle_code == handle.handle_code, cmd.command_kind == "takeover",
                        cmd.status == "executed", cmd.binding_version == handle.binding_version,
                        cmd.relay_binding_version == handle.relay_binding_version,
                        cmd.takeover_version == handle.takeover_version,
                    ).limit(1))) is not None
                allow_expired_active_release = (
                    kind == "release"
                    and handle.status == "expired"
                    and was_active_before_expiry
                    and (handle.operator_id or "").strip() == cfg["operator_id"]
                )
                if handle.status not in ("pending_takeover", "active_takeover") and not allow_expired_active_release:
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

                cust_has_verified_stable = bool(
                    cust.stable_contact_verified
                    and (cust.stable_contact_id or "").strip()
                    and int(cust.stable_contact_binding_version or 0) == int(sub.binding_version or 1)
                )
                dup_cust, match_cnt = await check_duplicate_customer_name(
                    session, subscription_id=sub.id, customer_name=handle.customer_name
                )
                if dup_cust and not cust_has_verified_stable:
                    resp = f"库内存在 {match_cnt} 条同名客户「{handle.customer_name}」且缺少已核实微信号，为防误发已阻断"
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

                # 7. Execute specific short-code command
                if kind == "takeover":
                    if handle.status == "active_takeover" and cust.human_takeover and cust.assigned_owner == f"human:{cfg['operator_id']}":
                        resp = _fit_operator_receipt_with_name(
                            f"[{handle_code}] 客户「",
                            cust.customer_name,
                            f"」已处于您的人工接管中（v{cust.takeover_version}）",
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
                            meta={"idempotent_takeover": True, "real_device_verified": eff_conf == "verified_device"},
                        )
                        dup_res = await _commit_cmd_or_dedupe(cmd_row)
                        if dup_res is not None:
                            return dup_res
                        _queue_post_commit_receipt(
                            {
                                "ok": True,
                                "status": "executed",
                                "command_kind": "takeover",
                                "response_text": resp,
                                "handle": serialize_relay_session(handle),
                                "command": serialize_operator_command(cmd_row),
                            },
                            receipt_handle_code=handle_code,
                            receipt_text=resp,
                            receipt_source_suffix="takeover",
                        )
                    else:
                        cust, cancelled_cnt, tk_ev = await apply_customer_takeover_or_release(
                            session,
                            sub=sub,
                            customer_name=cust.customer_name,
                            customer_id=cust.id,
                            enabled=True,
                            reason=f"王经理微信原生私聊接管({handle_code})",
                            operator=cfg["operator_id"],
                            actor="human_operator_relay",
                            is_group=bool(cust.is_group),
                        )
                        in_flight_cnt = int((tk_ev.meta_json or {}).get("in_flight_accepted_count") or 0)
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
                                "relay_binding_version": int(cfg["relay_binding_version"]),
                                "cancelled_queued_count": cancelled_cnt,
                                "in_flight_accepted_count": in_flight_cnt,
                                "identity_confidence": eff_conf,
                                "real_device_verified": eff_conf == "verified_device",
                                "wechat_clone_slot": sub.wechat_clone_slot or "primary",
                                "stable_contact_id": (stable_contact_id or cfg["operator_wechat_id"]).strip() if eff_conf == "verified_device" else "",
                                "stable_contact_id_verified": bool(eff_conf == "verified_device" and stable_contact_id_verified),
                            },
                        )
                        inflight_note = f"，另有 {in_flight_cnt} 条AI回复已发往设备执行中" if in_flight_cnt > 0 else ""
                        resp = _fit_operator_receipt_with_name(
                            f"[{handle_code}] 已接管客户「",
                            cust.customer_name,
                            f"」（已取消排队AI回复 {cancelled_cnt} 条{inflight_note}）。发送「记录 {handle_code}」查摘要，「回 {handle_code} 正文」直发，「交还 {handle_code}」交回。",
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
                        dup_res = await _commit_cmd_or_dedupe(cmd_row)
                        if dup_res is not None:
                            return dup_res
                        _queue_post_commit_receipt(
                            {
                                "ok": True,
                                "status": "executed",
                                "command_kind": "takeover",
                                "cancelled_queued_count": cancelled_cnt,
                                "response_text": resp,
                                "handle": serialize_relay_session(handle),
                                "command": serialize_operator_command(cmd_row),
                            },
                            receipt_handle_code=handle_code,
                            receipt_text=resp,
                            receipt_source_suffix="takeover",
                        )
                elif kind == "history":
                    req_page = int(parsed.get("page") or 1)
                    report = await build_customer_history_report(
                        session, sub=sub, cust=cust, page=req_page, handle_code=handle_code
                    )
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
                            "page": report["page"],
                            "total_pages": report["total_pages"],
                            "total_messages": report["total_messages"],
                            "real_device_verified": eff_conf == "verified_device",
                        },
                    )
                    dup_res = await _commit_cmd_or_dedupe(cmd_row)
                    if dup_res is not None:
                        return dup_res
                    _queue_post_commit_receipt(
                        {
                            "ok": True,
                            "status": "executed",
                            "command_kind": "history",
                            "history": report,
                            "response_text": resp,
                            "command": serialize_operator_command(cmd_row),
                        },
                        receipt_handle_code=handle_code,
                        receipt_text=resp,
                        receipt_source_suffix=f"history:p{report['page']}",
                    )
                elif kind == "release":
                    releasing_expired_active = handle.status == "expired"
                    if (
                        handle.status not in ("active_takeover", "expired")
                        or not cust.human_takeover
                        or cust.assigned_owner != f"human:{cfg['operator_id']}"
                        or int(handle.takeover_version or 0) != int(cust.takeover_version or 0)
                    ):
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
                        dup_res = await _commit_cmd_or_dedupe(cmd_row)
                        if dup_res is not None:
                            return dup_res
                        return {"ok": False, "status": "stale", "command_kind": "release", "error_code": "TAKEOVER_VERSION_MISMATCH", "detail": resp, "command": serialize_operator_command(cmd_row)}

                    cust, _, _ = await apply_customer_takeover_or_release(
                        session,
                        sub=sub,
                        customer_name=cust.customer_name,
                        customer_id=cust.id,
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
                            "relay_binding_version": int(cfg["relay_binding_version"]),
                            "expired_active_release": bool(releasing_expired_active),
                            "identity_confidence": eff_conf,
                            "real_device_verified": eff_conf == "verified_device",
                            "wechat_clone_slot": sub.wechat_clone_slot or "primary",
                            "stable_contact_id": (stable_contact_id or cfg["operator_wechat_id"]).strip() if eff_conf == "verified_device" else "",
                            "stable_contact_id_verified": bool(eff_conf == "verified_device" and stable_contact_id_verified),
                        },
                    )
                    resp = _fit_operator_receipt_with_name(
                        f"[{handle_code}] 已交还客户「",
                        cust.customer_name,
                        f"」，短号 {handle_code} 已作废，智能体可恢复接待。",
                    )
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
                    dup_res = await _commit_cmd_or_dedupe(cmd_row)
                    if dup_res is not None:
                        return dup_res
                    _queue_post_commit_receipt(
                        {
                            "ok": True,
                            "status": "executed",
                            "command_kind": "release",
                            "response_text": resp,
                            "handle": serialize_relay_session(handle),
                            "command": serialize_operator_command(cmd_row),
                        },
                        receipt_handle_code=handle_code,
                        receipt_text=resp,
                        receipt_source_suffix="release",
                    )
                else:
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
                    target_cust_stable_id = (cust.stable_contact_id or "").strip() if cust.stable_contact_verified else ""
                    exp_bv = int(sub.binding_version or 1)
                    exp_tv = int(cust.takeover_version or 0)
                    relay_auth = {
                        "operator_id": cfg["operator_id"],
                        "handle_code": handle_code,
                        "identity_confidence": eff_conf,
                        "stable_contact_id": (stable_contact_id or cfg["operator_wechat_id"]).strip(),
                        "stable_contact_id_verified": bool(eff_conf == "verified_device" and cfg.get("stable_contact_id_verified")),
                        "binding_version": exp_bv,
                        "relay_binding_version": int(cfg["relay_binding_version"]),
                        "takeover_version": exp_tv,
                    }

    async def _persist_command_receipt_outcome(
        *,
        target_sub_id: str,
        cmd_id: str,
        command_kind: str,
        business_status: str,
        receipt_handle_code: str,
        customer_id: str,
        customer_name: str,
        operator_id_val: str,
        operator_wechat_id_val: str,
        binding_ver: int,
        relay_binding_ver: int,
        takeover_ver: int,
        outbound_id_val: str,
        receipt_payload: dict[str, Any],
        idempotent_takeover: bool = False,
    ) -> dict[str, Any] | None:
        r_status = str(receipt_payload.get("delivery_status") or "")
        r_err = str(receipt_payload.get("error_code") or "")
        r_id = str(receipt_payload.get("id") or "")
        r_ui = bool(receipt_payload.get("delivered_to_wechat_ui", r_status == "ui_displayed"))
        r_retry = bool(receipt_payload.get("retry_allowed", r_status in ("recorded", "failed")))
        updated_cmd_dict: dict[str, Any] | None = None
        async with _locked_subscription_session(db, target_sub_id) as (r_session, r_sub):
            if cmd_id:
                cmd_obj = await r_session.get(WeChatCsOperatorCommand, cmd_id)
                if cmd_obj is not None:
                    cmd_obj.meta_json = {
                        **dict(cmd_obj.meta_json or {}),
                        "business_status": business_status,
                        "receipt_id": r_id,
                        "receipt_delivery_status": r_status,
                        "receipt_error_code": r_err,
                        "receipt_delivered_to_ui": r_ui,
                    }
                    updated_cmd_dict = serialize_operator_command(cmd_obj)
            if r_sub is not None and command_kind in ("takeover", "history", "reply", "release") and receipt_handle_code:
                await append_channel_event(
                    r_session,
                    sub=r_sub,
                    event_type="operator_relay_status",
                    customer_name=customer_name,
                    customer_id=customer_id,
                    direction="system",
                    content_text=f"经理{command_kind}指令回执状态：{r_status}",
                    meta_json={
                        "action": "receipt_status",
                        "command_kind": command_kind,
                        "business_status": business_status,
                        "handle_code": receipt_handle_code,
                        "operator_id": operator_id_val,
                        "operator_wechat_id": operator_wechat_id_val,
                        "binding_version": binding_ver,
                        "relay_binding_version": relay_binding_ver,
                        "takeover_version": takeover_ver,
                        "outbound_id": outbound_id_val,
                        "receipt_id": r_id,
                        "receipt_delivery_status": r_status,
                        "receipt_error_code": r_err,
                        "delivered_to_wechat_ui": r_ui,
                        "retry_allowed": r_retry,
                        "idempotent_takeover": idempotent_takeover,
                    },
                )
            await r_session.commit()
        return updated_cmd_dict

    if post_commit_result is not None:
        if ack_callback is not None:
            await ack_callback(post_commit_result)
        assert post_commit_receipt_kwargs is not None
        receipt = await send_operator_receipt(
            db,
            ws_hub,
            **post_commit_receipt_kwargs,
        )
        cmd_dict = post_commit_result.get("command") if isinstance(post_commit_result.get("command"), dict) else {}
        cmd_kind_val = str(post_commit_result.get("command_kind") or "")
        biz_status_val = str(post_commit_result.get("status") or "")
        cmd_meta_dict = cmd_dict.get("meta") if isinstance(cmd_dict.get("meta"), dict) else {}
        updated_cmd = await _persist_command_receipt_outcome(
            target_sub_id=sub_id,
            cmd_id=str(cmd_dict.get("id") or ""),
            command_kind=cmd_kind_val,
            business_status=biz_status_val,
            receipt_handle_code=str(post_commit_receipt_kwargs.get("handle_code") or ""),
            customer_id=str(cmd_dict.get("customer_id") or ""),
            customer_name=str(cmd_dict.get("customer_name") or ""),
            operator_id_val=str(post_commit_receipt_kwargs.get("operator_id") or ""),
            operator_wechat_id_val=(stable_contact_id or sender_wechat_id or "").strip(),
            binding_ver=int(post_commit_receipt_kwargs.get("expected_binding_version") or 1),
            relay_binding_ver=int(post_commit_receipt_kwargs.get("expected_relay_binding_version") or 1),
            takeover_ver=int(cmd_dict.get("takeover_version") or 0),
            outbound_id_val=str(cmd_dict.get("outbound_id") or ""),
            receipt_payload=receipt,
            idempotent_takeover=bool(cmd_meta_dict.get("idempotent_takeover", False)),
        )
        return {
            **post_commit_result,
            **({"command": updated_cmd} if updated_cmd is not None else {}),
            "business_status": biz_status_val,
            "notification_status": receipt["delivery_status"],
            "notification_error_code": receipt["error_code"],
            "notification_delivered": bool(receipt.get("delivered_to_wechat_ui", receipt["delivery_status"] == "ui_displayed")),
            "receipt": receipt,
        }

    if ack_callback is not None:
        await ack_callback(
            {
                "ok": True,
                "status": "accepted",
                "command_kind": "reply",
                "handle_code": handle_code,
                "customer_id": target_cust_id,
                "customer_name": target_cust_name,
                "response_text": _fit_operator_receipt_with_name(
                    f"[{handle_code}] 已受理经理回复，正在向客户「",
                    target_cust_name,
                    "」发送",
                ),
            }
        )

    try:
        send_res = await execute_idempotent_outbound_send(
            db,
            ws_hub,
            sub=target_sub,
            customer_name=target_cust_name,
            customer_id=target_cust_id,
            stable_contact_id=target_cust_stable_id,
            reply_text=body,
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
    except asyncio.CancelledError:
        async def _persist_cancelled_reply_cmd() -> None:
            async with db.session_factory() as session:
                fresh_sub = await session.get(ServiceSubscription, target_sub.id)
                out_row = (
                    await session.execute(
                        select(WeChatCsOutboundMessage)
                        .where(
                            WeChatCsOutboundMessage.subscription_id == target_sub.id,
                            WeChatCsOutboundMessage.client_request_id == f"relay:{eff_dedupe}",
                        )
                        .limit(1)
                    )
                ).scalar_one_or_none()
                out_status = str(out_row.status if out_row is not None else "failed")
                err_code = str(out_row.error_code if out_row is not None else "WS_DISCONNECTED")
                out_id = str(out_row.id if out_row is not None else "")
                deliv_conf = str(out_row.delivery_confidence if out_row is not None else "failed")
                cmd_status = (
                    "ui_displayed"
                    if out_status == "ui_displayed"
                    else ("send_unknown" if out_status == "unknown" else ("stale" if out_status in ("cancelled_stale", "cancelled_takeover") else "failed"))
                )
                resp_txt = (
                    f"[{handle_code}] 正文已在客服微信界面显示（非客户已读回执）"
                    if out_status == "ui_displayed"
                    else (
                        f"[{handle_code}] 发送结果未知（禁止自动重发，请先核查手机界面）"
                        if out_status == "unknown"
                        else f"[{handle_code}] 发送未完成：{err_code or out_status}"
                    )
                )
                if fresh_sub is not None:
                    session.add(
                        WeChatCsOperatorCommand(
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
                            response_text=redact_sensitive_text(resp_txt),
                            meta_json={
                                "outbound_status": out_status,
                                "delivery_confidence": deliv_conf,
                                "retry_allowed": False,
                                "real_device_verified": eff_conf == "verified_device",
                            },
                        )
                    )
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
                    try:
                        await session.commit()
                    except IntegrityError:
                        await session.rollback()

        persist_task = asyncio.ensure_future(_persist_cancelled_reply_cmd())
        try:
            await asyncio.shield(persist_task)
        except asyncio.CancelledError:
            await persist_task
        raise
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
            else _fit_redacted_utf16_text(
                f"[{handle_code}] 发送未完成：{err_code or out_status} {send_res.get('error_detail') or ''}".strip(),
                _OPERATOR_RECEIPT_MAX_UTF16_UNITS,
                "…",
            )
        )
    )

    if send_res.get("idempotent_replay"):
        async with db.session_factory() as session:
            existing_cmd = (
                await session.execute(
                    select(WeChatCsOperatorCommand)
                    .where(
                        WeChatCsOperatorCommand.subscription_id == target_sub.id,
                        WeChatCsOperatorCommand.dedupe_key == eff_dedupe,
                    )
                    .limit(1)
                )
            ).scalar_one_or_none()
            if existing_cmd is not None:
                return {
                    "ok": existing_cmd.status in ("executed", "ui_displayed"),
                    "deduplicated": True,
                    "status": "deduplicated",
                    "command_kind": existing_cmd.command_kind,
                    "error_code": existing_cmd.error_code,
                    "response_text": existing_cmd.response_text,
                    "outbound": out,
                    "command": serialize_operator_command(existing_cmd),
                }

    serialized_cmd = None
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
            await append_channel_event(
                session,
                sub=fresh_sub,
                event_type="operator_relay_status",
                customer_name=target_cust_name,
                customer_id=target_cust_id,
                direction="outbound",
                content_text=body if out_status == "ui_displayed" else "",
                meta_json={
                    "action": "reply",
                    "handle_code": handle_code,
                    "operator_id": relay_auth["operator_id"],
                    "binding_version": exp_bv,
                    "relay_binding_version": int(relay_auth["relay_binding_version"]),
                    "takeover_version": exp_tv,
                    "identity_confidence": eff_conf,
                    "outbound_id": out_id,
                    "client_request_id": f"relay:{eff_dedupe}",
                    "outbound_status": out_status,
                    "delivery_confidence": out.get("delivery_confidence", ""),
                    "error_code": err_code,
                    "real_device_verified": eff_conf == "verified_device",
                    "wechat_clone_slot": fresh_sub.wechat_clone_slot or "primary",
                    "stable_contact_id": relay_auth.get("stable_contact_id", ""),
                    "stable_contact_id_verified": bool(relay_auth.get("stable_contact_id_verified")),
                },
            )
            try:
                await session.commit()
            except IntegrityError:
                await session.rollback()
                winner = (
                    await session.execute(
                        select(WeChatCsOperatorCommand)
                        .where(
                            WeChatCsOperatorCommand.subscription_id == fresh_sub.id,
                            WeChatCsOperatorCommand.dedupe_key == eff_dedupe,
                        )
                        .limit(1)
                    )
                ).scalar_one_or_none()
                if winner is not None:
                    return {
                        "ok": winner.status in ("executed", "ui_displayed"),
                        "deduplicated": True,
                        "status": "deduplicated",
                        "command_kind": winner.command_kind,
                        "error_code": winner.error_code,
                        "response_text": winner.response_text,
                        "outbound": out,
                        "command": serialize_operator_command(winner),
                    }
                raise
            serialized_cmd = serialize_operator_command(cmd_row)

    receipt = await send_operator_receipt(
        db,
        ws_hub,
        sub=target_sub,
        operator_id=relay_auth["operator_id"],
        handle_code=handle_code,
        text=resp,
        deliver_to_device=deliver_receipt_to_device,
        receipt_source_msg_id=f"rcpt:{eff_dedupe}:reply",
        expected_binding_version=exp_bv,
        expected_relay_binding_version=int(relay_auth["relay_binding_version"]),
        expected_device_id=(target_sub.bound_device_id or "").strip(),
    )
    updated_reply_cmd = await _persist_command_receipt_outcome(
        target_sub_id=target_sub.id,
        cmd_id=str((serialized_cmd or {}).get("id") or ""),
        command_kind="reply",
        business_status=cmd_status,
        receipt_handle_code=handle_code,
        customer_id=target_cust_id,
        customer_name=target_cust_name,
        operator_id_val=str(relay_auth["operator_id"]),
        operator_wechat_id_val=str(relay_auth.get("stable_contact_id") or sender_wechat_id or "").strip(),
        binding_ver=exp_bv,
        relay_binding_ver=int(relay_auth["relay_binding_version"]),
        takeover_ver=exp_tv,
        outbound_id_val=out_id,
        receipt_payload=receipt,
        idempotent_takeover=False,
    )
    return {
        "ok": bool(send_res.get("ok")),
        "status": cmd_status,
        "business_status": cmd_status,
        "command_kind": "reply",
        "error_code": err_code,
        "detail": send_res.get("error_detail") or "",
        "response_text": resp,
        "outbound": out,
        "notification_status": receipt["delivery_status"],
        "notification_error_code": receipt["error_code"],
        "notification_delivered": bool(receipt.get("delivered_to_wechat_ui", receipt["delivery_status"] == "ui_displayed")),
        "receipt": receipt,
        "command": updated_reply_cmd or serialized_cmd,
    }


async def record_device_operator_command_event(
    db,
    ws_hub,
    *,
    device_id: str,
    payload: dict[str, Any],
    dispatcher=None,
    webhooks=None,
) -> dict[str, Any]:
    from app.services.wechat_cs_channel import (
        CONTACT_PROFILE_PROOF_TO_LIVE_PROOF,
        is_simulated_device,
        is_valid_wechat_id,
        validate_screen_consent_and_source_mode,
    )

    def _op_cmd_reject(code: str, detail: str) -> dict[str, Any]:
        logger.warning("WECHAT_OPERATOR_COMMAND rejected device=%s error_code=%s", device_id, code)
        return {
            "ok": False,
            "status": "rejected",
            "error_code": code,
            "detail": detail,
        }

    clone_slot = str(payload.get("clone_slot") or payload.get("wechat_clone_slot") or "").strip().lower()
    raw_uid = payload.get("android_user_id")
    android_uid = int(raw_uid) if isinstance(raw_uid, (int, float)) or (isinstance(raw_uid, str) and raw_uid.strip().isdigit()) else 0
    is_clone = bool(payload.get("is_clone", False))
    if clone_slot != "primary" or android_uid > 0 or is_clone:
        return _op_cmd_reject("CLONE_SLOT_FORBIDDEN", "分身或非主用户槽位(u999)严禁执行经理中继命令")

    source_proof = str(payload.get("source_proof") or "").strip()
    if source_proof not in CONTACT_PROFILE_PROOF_TO_LIVE_PROOF:
        return _op_cmd_reject(
            "INVALID_SOURCE_PROOF",
            "真机经理命令必须携带有效的联系人资料页实证 (a11y_contact_profile 或 media_projection_contact_profile)",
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
        return _op_cmd_reject(consent_code, consent_detail)

    stable_id = str(payload.get("stable_contact_id") or "").strip()
    if payload.get("stable_contact_id_verified") is not True or not is_valid_wechat_id(stable_id):
        return _op_cmd_reject("STABLE_CONTACT_ID_UNKNOWN", "缺少已核实经理稳定微信号，未知状态阻止执行")

    verified_wxid = str(payload.get("verified_wechat_id") or "").strip()
    if not verified_wxid:
        return _op_cmd_reject("WECHAT_PRIMARY_UNVERIFIED", "缺少主微信(u0)「我」页微信号核验凭证")

    sess = ws_hub.get_session(device_id) if ws_hub is not None else None
    if sess is None or not sess.registered:
        return _op_cmd_reject("DEVICE_OFFLINE", "设备未通过已认证 WebSocket 注册，拒绝经理命令")

    async with db.session_factory() as session:
        dev_row = await session.get(Device, device_id)
        if is_simulated_device(dev_row, ws_hub, device_id):
            return _op_cmd_reject("SIMULATED_IDENTITY_FORBIDDEN", "模拟测试设备禁止上报真机已核验经理命令")
        subs = list(
            (
                await session.execute(
                    select(ServiceSubscription).where(
                        ServiceSubscription.service_code == "wechat_cs",
                        ServiceSubscription.status == "active",
                        ServiceSubscription.channel_type == "device_wechat",
                        ServiceSubscription.bound_device_id == device_id,
                    )
                )
            ).scalars().all()
        )
        matched = [s for s in subs if (s.wechat_clone_slot or "primary") == "primary"]
        if not matched:
            return _op_cmd_reject("DEVICE_SUBSCRIPTION_NOT_FOUND", f"未找到绑定设备 {device_id} (primary) 的有效客服订阅")
        sub = matched[0]
        if (sub.wechat_id or "").strip() != verified_wxid:
            return _op_cmd_reject("IN_APP_ACCOUNT_SWITCHED", "设备核验主微信号与绑定客服微信号不符")

    return await handle_operator_message_event(
        db,
        ws_hub,
        sub_id=sub.id,
        text=str(payload.get("text") or ""),
        sender_display_name=str(payload.get("contact_display_name") or payload.get("sender_display_name") or ""),
        sender_wechat_id=stable_id,
        device_id=device_id,
        clone_slot="primary",
        source_msg_id=str(payload.get("source_msg_id") or ""),
        dedupe_key=str(payload.get("dedupe_key") or ""),
        stable_contact_id=stable_id,
        stable_contact_id_verified=True,
        identity_confidence="verified_device",
        from_authenticated_device_ws=True,
        is_self_echo=bool(payload.get("is_self_echo", False)),
        is_quote_reply=bool(payload.get("is_quote_reply", False)),
        quoted_msg_id=str(payload.get("quoted_msg_id") or ""),
        quoted_sender_account=str(payload.get("quoted_sender_account") or ""),
        deliver_receipt_to_device=bool(payload.get("deliver_receipt_to_device", True)),
        dispatcher=dispatcher,
        webhooks=webhooks,
    )


async def resolve_device_operator_reply_handle(
    db,
    ws_hub,
    *,
    device_id: str,
    payload: dict[str, Any],
) -> dict[str, Any]:
    from app.services.wechat_cs_channel import is_simulated_device, is_valid_wechat_id

    def _reject(code: str, detail: str) -> dict[str, Any]:
        logger.warning("WECHAT_OPERATOR_RESOLVE_HANDLE rejected device=%s error_code=%s", device_id, code)
        return {
            "ok": False,
            "accepted": False,
            "error_code": code,
            "error_detail": detail,
        }

    slot_val = str(payload.get("wechat_clone_slot") or payload.get("clone_slot") or "").strip().lower()
    raw_uid = payload.get("android_user_id")
    is_clone = bool(payload.get("is_clone", False))
    if slot_val != "primary" or type(raw_uid) is not int or raw_uid != 0 or is_clone:
        return _reject("CLONE_SLOT_FORBIDDEN", "分身或非主用户槽位(u999)严禁解析经理代回短号")

    sub_id = str(payload.get("subscription_id") or "").strip()
    raw_bv = payload.get("binding_version")
    verified_wxid = str(payload.get("verified_wechat_id") or "").strip()
    stable_id = str(payload.get("stable_contact_id") or "").strip()
    ctv_id = str(payload.get("contact_verification_id") or "").strip()
    clean_hc = str(payload.get("handle_code") or "").strip()
    if not sub_id or type(raw_bv) is not int or raw_bv <= 0:
        return _reject("BINDING_VERSION_REQUIRED", "缺少有效订阅号或绑定版本号")
    if not verified_wxid:
        return _reject("WECHAT_PRIMARY_UNVERIFIED", "缺少主微信核验微信号")
    if not is_valid_wechat_id(stable_id):
        return _reject("STABLE_CONTACT_EVIDENCE_MISSING", "缺少合法的经理稳定微信号")
    if not ctv_id:
        return _reject("CONTACT_VERIFICATION_REQUIRED", "缺少经理联系人核验凭证")
    if not re.fullmatch(r"\d{1,6}", clean_hc):
        return _reject("INVALID_HANDLE_CODE", "短号格式无效")

    sess = ws_hub.get_session(device_id) if ws_hub is not None else None
    if sess is None or not sess.registered:
        return _reject("DEVICE_OFFLINE", "设备未完成已认证 WebSocket 注册")

    cv = ws_hub.get_wechat_contact_verification(device_id, ctv_id, allow_superseded=False)
    if cv is None or cv.get("device_id") != device_id:
        return _reject("CONTACT_VERIFICATION_INVALID", "经理联系人核验会话不存在或已失效，请重新核验经理资料页")
    if cv.get("verified_wechat_id") != verified_wxid:
        ws_hub.clear_wechat_verifications(device_id, subscription_id=sub_id)
        return _reject("IN_APP_ACCOUNT_SWITCHED", "检测到主微信账号已切换，请重新核验")
    if int(cv.get("binding_version") or 0) != raw_bv:
        return _reject("BINDING_VERSION_MISMATCH", "绑定版本与经理核验凭证不匹配")
    if (
        cv.get("subscription_id") != sub_id
        or cv.get("wechat_clone_slot") != "primary"
        or cv.get("stable_contact_id") != stable_id
        or cv.get("live_role") != "operator"
    ):
        return _reject("CONTACT_VERIFICATION_MISMATCH", "当前核验联系人不是已核实的经理会话")

    async with db.session_factory() as session:
        dev_row = await session.get(Device, device_id)
        if is_simulated_device(dev_row, ws_hub, device_id):
            return _reject("SIMULATED_IDENTITY_FORBIDDEN", "模拟设备禁止解析真机经理代回短号")
        sub = await session.get(ServiceSubscription, sub_id)
        now = utcnow()
        sub_exp = _as_utc(sub.expires_at) if sub is not None else None
        if (
            sub is None
            or sub.service_code != "wechat_cs"
            or sub.status != "active"
            or (sub_exp is not None and sub_exp < now)
            or (sub.channel_type or "device_wechat") != "device_wechat"
            or (sub.bound_device_id or "").strip() != device_id
            or (sub.wechat_clone_slot or "primary") != "primary"
        ):
            return _reject("DEVICE_SUBSCRIPTION_NOT_FOUND", "当前绑定设备或订阅已变更")
        if (sub.wechat_id or "").strip() != verified_wxid:
            return _reject("IN_APP_ACCOUNT_SWITCHED", "当前主微信号与绑定客服微信号不符")
        if int(sub.binding_version or 1) != raw_bv:
            return _reject("BINDING_VERSION_MISMATCH", "客服实例绑定版本已变更")

        id_ok, id_err, id_detail, _ = verify_operator_identity(
            sub,
            sender_display_name=str(cv.get("contact_display_name") or ""),
            sender_wechat_id=stable_id,
            device_id=device_id,
            clone_slot="primary",
            identity_confidence="verified_device",
            stable_contact_id=stable_id,
            stable_contact_id_verified=True,
            from_authenticated_device_ws=True,
        )
        if not id_ok:
            return _reject(id_err, id_detail)

        cfg = get_operator_relay_config(sub)
        handle = (
            await session.execute(
                select(WeChatCsRelaySession)
                .where(
                    WeChatCsRelaySession.subscription_id == sub.id,
                    WeChatCsRelaySession.handle_code == clean_hc,
                )
                .limit(1)
            )
        ).scalar_one_or_none()
        if handle is None:
            return _reject("STALE_HANDLE", f"短号 {clean_hc} 不存在或已失效")
        h_exp = _as_utc(handle.expires_at)
        if h_exp is not None and h_exp < now:
            return _reject("STALE_HANDLE", f"短号 {clean_hc} 已过期，禁止代回")
        if int(handle.binding_version or 1) != int(sub.binding_version or 1) or int(handle.relay_binding_version or 1) != int(cfg["relay_binding_version"]):
            return _reject("BINDING_VERSION_MISMATCH", f"短号 {clean_hc} 绑定版本已失效")
        if handle.operator_id and handle.operator_id != cfg["operator_id"]:
            return _reject("HANDLE_OPERATOR_MISMATCH", f"短号 {clean_hc} 归属其他操作员")
        if handle.status == "pending_takeover":
            return _reject("NOT_IN_TAKEOVER", f"短号 {clean_hc} 尚未接管，请先执行「接管 {clean_hc}」")
        if handle.status != "active_takeover":
            return _reject("STALE_HANDLE", f"短号 {clean_hc} 已交还或作废，禁止继续代回")

        cust = await session.get(WeChatCsCustomer, handle.customer_id)
        if cust is None or not cust.human_takeover:
            return _reject("NOT_IN_TAKEOVER", f"短号 {clean_hc} 当前未处于人工接管状态")
        if int(handle.takeover_version or 0) != int(cust.takeover_version or 0):
            return _reject("TAKEOVER_VERSION_MISMATCH", f"短号 {clean_hc} 接管版本已变更，旧指令作废")

        cust_stable = (cust.stable_contact_id or "").strip()
        if not (
            cust.stable_contact_verified
            and cust_stable
            and int(cust.stable_contact_binding_version or 0) == int(sub.binding_version or 1)
        ):
            return _reject("CUSTOMER_STABLE_ID_UNVERIFIED", f"短号 {clean_hc} 对应客户缺少已核验微信号，无法跨会话代回")

        return {
            "ok": True,
            "accepted": True,
            "handle_code": clean_hc,
            "customer_id": cust.id,
            "customer_display_name": cust.customer_name,
            "customer_stable_contact_id": cust_stable,
            "takeover_version": int(cust.takeover_version or 0),
            "relay_binding_version": int(cfg["relay_binding_version"]),
        }
