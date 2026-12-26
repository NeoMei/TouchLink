from __future__ import annotations

import asyncio
import logging
import re
import time
from datetime import datetime, timezone
from typing import Any

from sqlalchemy import select

from app.db.models import (
    Device,
    ServiceSubscription,
    User,
    WeChatCsChannelGrant,
    WeChatCsCustomer,
    WeChatCsInboundEvent,
    WeChatCsOperatorPairing,
    utcnow,
)
from app.gateway.ws_hub import RpcCallError
from app.services.wechat_cs_engine import is_valid_wechat_id
from app.services.wechat_ui_locator import (
    device_exec_lock,
    is_system_dual_app_chooser,
    unwrap_observation,
    verify_chat_title,
)

logger = logging.getLogger("agent_server.wechat_verified_chat_prepare")

VERIFIED_CHAT_PREPARE_CAPABILITY = "wechat_verified_chat_prepare_v1"
VERIFIED_CHAT_FOLLOW_CAPABILITY = "wechat_verified_chat_follow_v1"
FOLLOW_NOTIFICATION_SOURCE_PROOF = "notification_listener_user_handle"
FOLLOW_WAKE_FRESHNESS_MS = 60_000
FOLLOW_WAKE_FUTURE_SKEW_MS = 30_000
FOLLOW_WAKE_CONNECT_SKEW_MS = 5_000
FOLLOW_WAKE_MAX_PENDING = 8
FOLLOW_WAKE_WINDOW_SEC = 60.0
FOLLOW_WAKE_MAX_PER_WINDOW = 10
FOLLOW_WAKE_SAME_TARGET_COOLDOWN_SEC = 2.0
WECHAT_PACKAGE = "com.tencent.mm"
VALID_CONTACT_PROFILE_PROOFS = {
    "a11y_contact_profile",
    "media_projection_contact_profile",
}
_SAFE_ERROR_CODE_RE = re.compile(r"^[A-Z][A-Z0-9_]{1,63}$")
_GROUP_TITLE_SUFFIX_RE = re.compile(r"[\(（]\d+[\)）]$")
_IDENTITY_OR_SLOT_INVALID_ERROR_CODES = frozenset(
    {
        "IN_APP_ACCOUNT_SWITCHED",
        "WECHAT_ACCOUNT_SWITCHED",
        "WECHAT_ACCOUNT_MISMATCH",
        "WECHAT_PRIMARY_UNVERIFIED",
        "WECHAT_LOGGED_OUT",
        "WECHAT_NOT_LOGGED_IN",
        "WECHAT_LOGIN_REQUIRED",
        "WECHAT_LOGIN_EXPIRED",
        "WECHAT_LOGIN_INVALID",
        "NOT_LOGGED_IN",
        "LOGGED_OUT",
        "LOGIN_REQUIRED",
        "LOGIN_EXPIRED",
        "ACCOUNT_LOGGED_OUT",
        "IDENTITY_UNKNOWN",
        "WECHAT_ID_UNCONFIGURED",
        "CLONE_SLOT_MISMATCH",
        "CLONE_SLOT_FORBIDDEN",
        "ACCOUNT_SLOT_MISSING",
        "ACCOUNT_SLOT_MISMATCH",
        "BINDING_VERSION_MISMATCH",
        "SUBSCRIPTION_MISMATCH",
        "DEVICE_SUBSCRIPTION_NOT_FOUND",
        "SUBSCRIPTION_INACTIVE",
        "SIMULATED_IDENTITY_FORBIDDEN",
    }
)


def _is_same_active_session(
    ws_hub,
    device_id: str,
    *,
    expected_ws_session_id: str = "",
    expected_session: Any = None,
) -> bool:
    if ws_hub is None or not device_id:
        return False
    cur_sess = ws_hub.get_session(device_id)
    if cur_sess is None or getattr(cur_sess, "closed", False):
        return False
    if expected_session is not None and cur_sess is not expected_session:
        return False
    if expected_ws_session_id and getattr(cur_sess, "ws_session_id", "") != expected_ws_session_id:
        return False
    return True


def _clear_bound_verifications(
    ws_hub,
    device_id: str,
    *,
    subscription_id: str,
    expected_ws_session_id: str = "",
    expected_session: Any = None,
    expected_binding_version: int = 0,
) -> None:
    if not subscription_id or not _is_same_active_session(
        ws_hub,
        device_id,
        expected_ws_session_id=expected_ws_session_id,
        expected_session=expected_session,
    ):
        return
    cur_sess = ws_hub.get_session(device_id)
    login_map = getattr(cur_sess, "wechat_login_verifications", None)
    if expected_binding_version > 0 and isinstance(login_map, dict):
        login_rec = login_map.get(subscription_id)
        if isinstance(login_rec, dict) and int(login_rec.get("binding_version") or 0) > expected_binding_version:
            return
    ws_hub.clear_wechat_verifications(device_id, subscription_id=subscription_id)


def _invalidate_contact_verification_for_session(
    ws_hub,
    device_id: str,
    contact_verification_id: str,
    *,
    expected_ws_session_id: str = "",
    expected_session: Any = None,
) -> None:
    if not contact_verification_id or not _is_same_active_session(
        ws_hub,
        device_id,
        expected_ws_session_id=expected_ws_session_id,
        expected_session=expected_session,
    ):
        return
    ws_hub.invalidate_wechat_contact_verification(device_id, contact_verification_id)


def _prep_response_invalidates_identity(
    prep_res: dict[str, Any],
    err_code: str,
    *,
    verified_wechat_id: str,
    expected_wechat_account_name: str,
) -> bool:
    if err_code in _IDENTITY_OR_SLOT_INVALID_ERROR_CODES:
        return True
    raw_slot = str(prep_res.get("active_clone_slot") or prep_res.get("clone_slot") or "").strip().lower()
    raw_uid = prep_res.get("android_user_id")
    android_uid = int(raw_uid) if isinstance(raw_uid, (int, float)) or (isinstance(raw_uid, str) and raw_uid.strip().isdigit()) else 0
    if bool(prep_res.get("is_clone", False)) or android_uid > 0 or (raw_slot and raw_slot != "primary"):
        return True
    obs_v_wxid = str(prep_res.get("verified_wechat_id") or "").strip()
    obs_logged_wxid = str(prep_res.get("logged_in_wechat_id") or "").strip()
    if (obs_v_wxid and obs_v_wxid != verified_wechat_id) or (obs_logged_wxid and obs_logged_wxid != verified_wechat_id):
        return True
    obs_wxname = str(prep_res.get("logged_in_wechat_account_name") or "").strip()
    exp_wxname = (expected_wechat_account_name or "").strip()
    if obs_wxname and exp_wxname and obs_wxname != exp_wxname:
        return True
    login_state = str(prep_res.get("wechat_login_state") or "").strip().lower()
    if login_state in ("unknown", "logged_out", "unverified", "invalid") or prep_res.get("logged_in") is False:
        return True
    return False


def _as_utc(dt: datetime | None) -> datetime | None:
    if dt is None:
        return None
    if dt.tzinfo is None:
        return dt.replace(tzinfo=timezone.utc)
    return dt


def _session_or_device_caps(dev: Device | None, ws_hub, device_id: str) -> set[str]:
    sess = ws_hub.get_session(device_id) if (ws_hub is not None and device_id) else None
    if sess is not None and getattr(sess, "registered", False):
        raw = list(getattr(sess, "capabilities", None) or [])
    else:
        raw = list(dev.capabilities or []) if (dev is not None and getattr(dev, "capabilities", None)) else []
    return {str(c).strip() for c in raw if str(c).strip()}


def _is_simulated_device(dev: Device | None, ws_hub, device_id: str) -> bool:
    sess = ws_hub.get_session(device_id) if (ws_hub is not None and device_id) else None
    sess_caps = {str(c).strip() for c in (getattr(sess, "capabilities", None) or [])} if sess is not None else set()
    dev_caps = {str(c).strip() for c in (getattr(dev, "capabilities", None) or [])} if dev is not None else set()
    return "simulated_test_device" in sess_caps or "simulated_test_device" in dev_caps


def _session_supported_methods(ws_hub, device_id: str) -> set[str]:
    sess = ws_hub.get_session(device_id) if (ws_hub is not None and device_id) else None
    if sess is None or not getattr(sess, "registered", False) or getattr(sess, "closed", False):
        return set()
    raw = list(getattr(sess, "supported_methods", None) or [])
    return {str(m).strip() for m in raw if str(m).strip()}


def device_has_verified_chat_prepare_capability(dev: Device | None, ws_hub, device_id: str) -> bool:
    if VERIFIED_CHAT_PREPARE_CAPABILITY in _session_or_device_caps(dev, ws_hub, device_id):
        return True
    if _is_simulated_device(dev, ws_hub, device_id):
        return False
    return "wechat.preparePrivateChat" in _session_supported_methods(ws_hub, device_id)


def _is_primary_sub_ready(sub: ServiceSubscription | None, device_id: str, now: datetime | None = None) -> bool:
    if sub is None or not device_id:
        return False
    cur = _as_utc(now) or utcnow()
    if sub.service_code != "wechat_cs" or (sub.channel_type or "device_wechat").strip() != "device_wechat":
        return False
    exp = _as_utc(sub.expires_at)
    if sub.status != "active" or (exp is not None and exp <= cur):
        return False
    if (sub.bound_device_id or "").strip() != device_id:
        return False
    if (sub.wechat_clone_slot or "primary").strip() != "primary":
        return False
    wxid = (sub.wechat_id or "").strip()
    if not is_valid_wechat_id(wxid):
        return False
    return True


def is_verified_customer_prepare_eligible(
    *,
    sub: ServiceSubscription | None,
    cust: WeChatCsCustomer | None,
    dev: Device | None,
    ws_hub,
    device_id: str,
    operator_wechat_id: str = "",
    now: datetime | None = None,
) -> bool:
    if not _is_primary_sub_ready(sub, device_id, now=now):
        return False
    if _is_simulated_device(dev, ws_hub, device_id):
        return False
    if not device_has_verified_chat_prepare_capability(dev, ws_hub, device_id):
        return False
    if cust is None or sub is None or cust.subscription_id != sub.id or bool(cust.is_group):
        return False
    if not bool(cust.stable_contact_verified):
        return False
    stable_id = (cust.stable_contact_id or "").strip()
    verified_wxid = (sub.wechat_id or "").strip()
    if not is_valid_wechat_id(stable_id) or stable_id == verified_wxid:
        return False
    if operator_wechat_id and stable_id == operator_wechat_id.strip():
        return False
    if int(cust.stable_contact_binding_version or 0) != int(sub.binding_version or 1):
        return False
    if not (cust.customer_name or "").strip():
        return False
    return True


def is_verified_operator_prepare_eligible(
    *,
    sub: ServiceSubscription | None,
    cfg: dict[str, Any] | None,
    dev: Device | None,
    ws_hub,
    device_id: str,
    allow_device_verified_pairing: bool = False,
    now: datetime | None = None,
) -> bool:
    if allow_device_verified_pairing:
        return False
    if not _is_primary_sub_ready(sub, device_id, now=now):
        return False
    if _is_simulated_device(dev, ws_hub, device_id):
        return False
    if not device_has_verified_chat_prepare_capability(dev, ws_hub, device_id):
        return False
    if not isinstance(cfg, dict) or not bool(cfg.get("enabled")):
        return False
    if str(cfg.get("binding_state") or "").strip() != "bound":
        return False
    if str(cfg.get("identity_confidence") or "").strip() != "verified_device":
        return False
    if not bool(cfg.get("stable_contact_id_verified")):
        return False
    op_stable = str(cfg.get("operator_wechat_id") or "").strip()
    verified_wxid = (sub.wechat_id or "").strip() if sub is not None else ""
    if not is_valid_wechat_id(op_stable) or op_stable == verified_wxid:
        return False
    if not str(cfg.get("operator_display_name") or "").strip():
        return False
    return True


async def resolve_customer_prepare_plan(
    db,
    ws_hub,
    *,
    sub_id: str,
    cust_id: str,
    device_id: str,
    expected_binding_version: int,
    require_verified_contact: bool,
) -> tuple[bool, dict[str, Any]]:
    if not require_verified_contact or not sub_id or not cust_id or not device_id:
        return False, {}
    from app.services.wechat_operator_relay import get_operator_relay_config

    async with db.session_factory() as session:
        sub = await session.get(ServiceSubscription, sub_id)
        cust = await session.get(WeChatCsCustomer, cust_id)
        dev = await session.get(Device, device_id)
        if sub is None or cust is None:
            return False, {}
        if int(sub.binding_version or 1) != int(expected_binding_version):
            return False, {}
        cfg = get_operator_relay_config(sub)
        op_wxid = str(cfg.get("operator_wechat_id") or "").strip() if (cfg.get("enabled") and cfg.get("binding_state") == "bound") else ""
        if not is_verified_customer_prepare_eligible(
            sub=sub,
            cust=cust,
            dev=dev,
            ws_hub=ws_hub,
            device_id=device_id,
            operator_wechat_id=op_wxid,
        ):
            return False, {}
        return True, {
            "device_id": device_id,
            "subscription_id": sub.id,
            "binding_version": int(sub.binding_version or 1),
            "verified_wechat_id": (sub.wechat_id or "").strip(),
            "expected_wechat_account_name": (sub.wechat_account_name or "").strip(),
            "stable_contact_id": (cust.stable_contact_id or "").strip(),
            "display_name": (cust.customer_name or "").strip(),
            "role": "customer",
        }


async def should_prepare_operator_chat(
    db,
    ws_hub,
    *,
    sub_id: str,
    device_id: str,
    allow_device_verified_pairing: bool = False,
) -> bool:
    if allow_device_verified_pairing or not sub_id or not device_id:
        return False
    from app.services.wechat_operator_relay import get_operator_relay_config

    async with db.session_factory() as session:
        sub = await session.get(ServiceSubscription, sub_id)
        dev = await session.get(Device, device_id)
        if sub is None:
            return False
        cfg = get_operator_relay_config(sub)
        return is_verified_operator_prepare_eligible(
            sub=sub,
            cfg=cfg,
            dev=dev,
            ws_hub=ws_hub,
            device_id=device_id,
            allow_device_verified_pairing=allow_device_verified_pairing,
        )


def verify_hub_contact_credential(
    ws_hub,
    *,
    device_id: str,
    expected_ws_session_id: str,
    contact_verification_id: str,
    subscription_id: str,
    binding_version: int,
    verified_wechat_id: str,
    stable_contact_id: str,
    display_name: str,
    role: str,
) -> tuple[bool, str, str, dict[str, Any]]:
    sess = ws_hub.get_session(device_id) if (ws_hub is not None and device_id) else None
    if sess is None or not getattr(sess, "registered", False) or getattr(sess, "closed", False):
        return False, "DEVICE_OFFLINE", "绑定设备离线或连接已断开，已阻断发送", {}
    if expected_ws_session_id and getattr(sess, "ws_session_id", "") != expected_ws_session_id:
        return False, "CONTACT_VERIFICATION_INVALID", "设备连接已重建，核验凭证已失效", {}

    ctv_id = (contact_verification_id or "").strip()
    if not ctv_id:
        return False, "CONTACT_VERIFICATION_REQUIRED", "设备未返回联系人核验会话凭证", {}

    cv = ws_hub.get_wechat_contact_verification(device_id, ctv_id)
    if cv is None:
        return False, "CONTACT_VERIFICATION_INVALID", "联系人核验凭证不存在、已过期或连接已重置", {}

    exp_at = _as_utc(cv.get("expires_at")) if isinstance(cv.get("expires_at"), datetime) else None
    sess_ws_id = expected_ws_session_id or getattr(sess, "ws_session_id", "")

    def _clear_bound() -> None:
        _clear_bound_verifications(
            ws_hub,
            device_id,
            subscription_id=subscription_id,
            expected_ws_session_id=sess_ws_id,
            expected_session=sess,
            expected_binding_version=int(binding_version),
        )

    if exp_at is None or exp_at <= datetime.now(timezone.utc):
        _invalidate_contact_verification_for_session(
            ws_hub,
            device_id,
            ctv_id,
            expected_ws_session_id=sess_ws_id,
            expected_session=sess,
        )
        return False, "CONTACT_VERIFICATION_EXPIRED", "联系人核验凭证已过期，已阻断发送", {}

    if cv.get("ws_session_id") != getattr(sess, "ws_session_id", "") or cv.get("device_id") != device_id:
        return False, "CONTACT_VERIFICATION_INVALID", "联系人核验凭证与当前连接或设备不匹配", {}

    if cv.get("wechat_clone_slot") != "primary":
        _clear_bound()
        return False, "CLONE_SLOT_FORBIDDEN", "联系人核验凭证非主微信槽位", {}

    if cv.get("subscription_id") != subscription_id:
        return False, "CONTACT_VERIFICATION_MISMATCH", "联系人核验凭证与当前客服实例不匹配", {}

    if cv.get("verified_wechat_id") != verified_wechat_id:
        _clear_bound()
        return False, "IN_APP_ACCOUNT_SWITCHED", "核验凭证主微信号与绑定主号不符，已清除会话核验", {}

    if int(cv.get("binding_version") or 0) != int(binding_version):
        _clear_bound()
        return False, "BINDING_VERSION_MISMATCH", "核验凭证绑定版本与当前版本不匹配", {}

    if cv.get("live_role") != role:
        return False, "CONTACT_ROLE_MISMATCH", "核验凭证角色与目标私聊角色不一致", {}

    if cv.get("stable_contact_id") != stable_contact_id:
        return False, "STABLE_CONTACT_MISMATCH", "核验凭证稳定微信号与目标联系人不一致", {}

    if cv.get("contact_display_name") != display_name:
        return False, "TITLE_MISMATCH", "核验凭证显示名与目标联系人不一致", {}

    if str(cv.get("source_proof") or "").strip() not in VALID_CONTACT_PROFILE_PROOFS:
        return False, "INVALID_SOURCE_PROOF", "核验凭证实证类型无效", {}

    return True, "", "", cv


def verify_prepared_chat_snapshot(
    obs_dict: dict[str, Any],
    *,
    ws_hub,
    device_id: str,
    subscription_id: str,
    binding_version: int,
    verified_wechat_id: str,
    expected_wechat_account_name: str,
    stable_contact_id: str,
    display_name: str,
    role: str,
    contact_verification_id: str,
    expected_ws_session_id: str = "",
    expected_session: Any = None,
) -> tuple[bool, str, str]:
    def _clear_bound() -> None:
        _clear_bound_verifications(
            ws_hub,
            device_id,
            subscription_id=subscription_id,
            expected_ws_session_id=expected_ws_session_id,
            expected_session=expected_session,
            expected_binding_version=int(binding_version),
        )

    def _invalidate_contact() -> None:
        _invalidate_contact_verification_for_session(
            ws_hub,
            device_id,
            contact_verification_id,
            expected_ws_session_id=expected_ws_session_id,
            expected_session=expected_session,
        )

    if not isinstance(obs_dict, dict):
        return False, "TITLE_MISSING", "切窗后未获取到有效界面节点，已阻断发送"

    win_source = str(obs_dict.get("wechat_window_source") or "").strip().lower()
    block_code = str(obs_dict.get("block_error_code") or "").strip()
    if (
        win_source == "dual_app_chooser"
        or block_code in {"DUAL_APP_CHOOSER_ACTIVE", "DUAL_APP_CHOOSER_VISIBLE", "DUAL_WECHAT_CHOOSER_BLOCKED"}
        or is_system_dual_app_chooser(obs_dict, clone_slot="primary")
    ):
        _invalidate_contact()
        return False, "DUAL_APP_CHOOSER_VISIBLE", "切窗后检测到系统分身应用选择器，禁止推断分身身份，已阻断发送"

    if win_source == "clone_b" or block_code in {
        "CLONE_SLOT_MISMATCH",
        "CLONE_WINDOW_FORBIDDEN",
        "CLONE_WECHAT_BLOCKED",
        "WECHAT_CLONE_BLOCKED",
    }:
        _clear_bound()
        return False, "CLONE_SLOT_MISMATCH", "切窗后检测到分身微信窗口，已阻断发送"

    if block_code == "IN_APP_ACCOUNT_SWITCHED":
        _clear_bound()
        return False, "IN_APP_ACCOUNT_SWITCHED", "切窗后检测到主微信号已切换，已阻断发送"

    if not isinstance(obs_dict.get("nodes"), list) or not obs_dict.get("nodes"):
        return False, "TITLE_MISSING", "切窗后未获取到有效界面节点，已阻断发送"

    obs_pkg = str(obs_dict.get("pkg") or obs_dict.get("package") or "").strip()
    if obs_pkg and obs_pkg != WECHAT_PACKAGE:
        return False, "WRONG_APP", "切窗后当前前台应用不是微信主程序，已阻断发送"

    if obs_dict.get("is_group") is True:
        _invalidate_contact()
        return False, "GROUP_CHAT_FORBIDDEN", "切窗后窗口为群聊，已阻断私聊发送"

    raw_slot = str(obs_dict.get("active_clone_slot") or obs_dict.get("clone_slot") or "").strip().lower()
    raw_uid = obs_dict.get("android_user_id")
    android_uid = int(raw_uid) if isinstance(raw_uid, (int, float)) or (isinstance(raw_uid, str) and raw_uid.strip().isdigit()) else 0
    is_clone = bool(obs_dict.get("is_clone", False))
    if is_clone or android_uid > 0 or (raw_slot and raw_slot != "primary"):
        _clear_bound()
        return False, "CLONE_SLOT_MISMATCH", "切窗后处于非主微信槽位，已阻断发送"
    if not raw_slot and "android_user_id" not in obs_dict:
        _clear_bound()
        return False, "ACCOUNT_SLOT_MISSING", "切窗后快照缺少主微信槽位标识，已阻断发送"

    obs_v_wxid = str(obs_dict.get("verified_wechat_id") or "").strip()
    obs_logged_wxid = str(obs_dict.get("logged_in_wechat_id") or "").strip()
    if (obs_v_wxid and obs_v_wxid != verified_wechat_id) or (obs_logged_wxid and obs_logged_wxid != verified_wechat_id):
        _clear_bound()
        return False, "IN_APP_ACCOUNT_SWITCHED", "切窗后检测到主微信号已切换，已阻断发送"
    obs_login_state = str(obs_dict.get("wechat_login_state") or "").strip().lower()
    if (
        obs_login_state in ("unknown", "logged_out", "unverified", "invalid")
        or obs_dict.get("logged_in") is False
        or (obs_v_wxid != verified_wechat_id and obs_logged_wxid != verified_wechat_id)
    ):
        _clear_bound()
        return False, "WECHAT_PRIMARY_UNVERIFIED", "切窗后快照缺少匹配的主微信账号实证，已阻断发送"

    obs_wxname = str(obs_dict.get("logged_in_wechat_account_name") or "").strip()
    exp_wxname = (expected_wechat_account_name or "").strip()
    if obs_wxname and exp_wxname and obs_wxname != exp_wxname:
        _clear_bound()
        return False, "IN_APP_ACCOUNT_SWITCHED", "切窗后检测到主微信昵称与绑定客服不符，已阻断发送"

    obs_sub = str(obs_dict.get("subscription_id") or "").strip()
    if obs_sub and obs_sub != subscription_id:
        _clear_bound()
        return False, "SUBSCRIPTION_MISMATCH", "切窗后快照订阅号与当前客服实例不一致"

    obs_bv = obs_dict.get("binding_version")
    if obs_bv is not None and int(obs_bv) != int(binding_version):
        _clear_bound()
        return False, "BINDING_VERSION_MISMATCH", "切窗后快照绑定版本与当前版本不一致"

    obs_ctv = str(obs_dict.get("contact_verification_id") or "").strip()
    if obs_ctv and obs_ctv != contact_verification_id:
        return False, "CONTACT_VERIFICATION_MISMATCH", "切窗后快照核验凭证与当前切换凭证不一致"

    if obs_dict.get("stable_contact_id_verified") is not True:
        _invalidate_contact()
        return False, "STABLE_CONTACT_UNVERIFIED", "切窗后快照未确认联系人稳定微信号"

    obs_v_stable = str(obs_dict.get("verified_stable_contact_id") or "").strip()
    obs_s_stable = str(obs_dict.get("stable_contact_id") or "").strip()
    if obs_v_stable and obs_s_stable and obs_v_stable != obs_s_stable:
        _invalidate_contact()
        return False, "STABLE_CONTACT_MISMATCH", "切窗后快照联系人稳定微信号冲突"
    obs_stable = obs_v_stable or obs_s_stable
    if not obs_stable:
        _invalidate_contact()
        return False, "STABLE_CONTACT_UNVERIFIED", "切窗后快照缺少联系人稳定微信号"
    if obs_stable != stable_contact_id:
        _invalidate_contact()
        return False, "STABLE_CONTACT_MISMATCH", "切窗后联系人稳定微信号与目标不一致，已阻断发送"

    raw_roles = [
        str(obs_dict.get(k) or "").strip().lower()
        for k in ("role", "live_role", "contact_role", "chat_role")
        if str(obs_dict.get(k) or "").strip()
    ]
    norm_roles = {"operator" if r in ("manager", "operator") else r for r in raw_roles}
    if len(norm_roles) > 1 or (norm_roles and norm_roles != {role}):
        _invalidate_contact()
        return False, "CONTACT_ROLE_MISMATCH", "切窗后快照角色与目标角色不一致，已阻断发送"

    verified_title, detected_title = verify_chat_title(obs_dict, display_name, exact_only=True)
    if not verified_title:
        _invalidate_contact()
        if not detected_title:
            return False, "TITLE_MISSING", "切窗后未读取到私聊顶部标题，已阻断发送"
        return False, "TITLE_MISMATCH", "切窗后私聊顶部标题与目标不一致，已阻断发送"
    if _GROUP_TITLE_SUFFIX_RE.search(detected_title):
        _invalidate_contact()
        return False, "GROUP_CHAT_FORBIDDEN", "切窗后标题疑似群聊，已阻断发送"

    return True, "", ""


async def prepare_verified_private_chat(
    ws_hub,
    *,
    device_id: str,
    subscription_id: str,
    binding_version: int,
    verified_wechat_id: str,
    expected_wechat_account_name: str = "",
    stable_contact_id: str,
    display_name: str,
    role: str,
    rpc_timeout: float = 35.0,
    meta_out: dict[str, Any] | None = None,
    resume_only: bool = False,
    expected_ws_session_id: str = "",
    expected_session: Any = None,
) -> tuple[bool, str, str, dict[str, Any]]:
    clean_role = (role or "").strip().lower()
    if clean_role not in ("customer", "operator"):
        return False, "INVALID_CONTACT_ROLE", "不支持的私聊准备角色", {}
    clean_sub = (subscription_id or "").strip()
    clean_wxid = (verified_wechat_id or "").strip()
    clean_stable = (stable_contact_id or "").strip()
    clean_name = (display_name or "").strip()
    bv = int(binding_version or 0)
    if not device_id or not clean_sub or bv <= 0 or not is_valid_wechat_id(clean_wxid) or not is_valid_wechat_id(clean_stable) or not clean_name:
        return False, "INVALID_PARAMS", "私聊核验准备参数不完整", {}

    async with device_exec_lock.ensure_serial_hold(device_id, f"prepare:{clean_sub}:{clean_role}"):
        if not _is_same_active_session(
            ws_hub,
            device_id,
            expected_ws_session_id=expected_ws_session_id,
            expected_session=expected_session,
        ):
            return False, "DEVICE_OFFLINE", "绑定设备离线，无法执行私聊切换核验", {}
        sess = ws_hub.get_session(device_id) if ws_hub is not None else None
        if sess is None or not getattr(sess, "registered", False) or getattr(sess, "closed", False):
            return False, "DEVICE_OFFLINE", "绑定设备离线，无法执行私聊切换核验", {}
        if resume_only and getattr(sess, "paused", False):
            return False, "DEVICE_PAUSED", "绑定设备已暂停，无法执行通知唤醒", {}

        caps = {str(c).strip() for c in (getattr(sess, "capabilities", None) or []) if str(c).strip()}
        methods = {str(m).strip() for m in (getattr(sess, "supported_methods", None) or []) if str(m).strip()}
        if "simulated_test_device" in caps:
            return False, "SIMULATED_IDENTITY_FORBIDDEN", "模拟测试设备禁止执行真机私聊核验切换", {}
        if VERIFIED_CHAT_PREPARE_CAPABILITY not in caps and "wechat.preparePrivateChat" not in methods:
            return False, "DEVICE_CAPABILITY_UNSUPPORTED", "设备未声明私聊切换核验能力", {}
        if resume_only and VERIFIED_CHAT_FOLLOW_CAPABILITY not in caps:
            return False, "DEVICE_CAPABILITY_UNSUPPORTED", "设备未声明已核验私聊通知唤醒能力", {}

        if getattr(sess, "follow_wake_last_target", None) != (clean_sub, clean_role, clean_stable):
            if hasattr(sess, "follow_wake_last_target"):
                sess.follow_wake_last_target = None
            if hasattr(sess, "follow_wake_last_at_mono"):
                sess.follow_wake_last_at_mono = 0.0

        expected_ws_session_id = getattr(sess, "ws_session_id", "")
        rpc_params: dict[str, Any] = {
            "subscription_id": clean_sub,
            "binding_version": bv,
            "verified_wechat_id": clean_wxid,
            "stable_contact_id": clean_stable,
            "display_name": clean_name,
            "role": clean_role,
        }
        if resume_only:
            rpc_params["resume_only"] = True
        try:
            prep_res = await ws_hub.call_rpc(
                device_id,
                "wechat.preparePrivateChat",
                rpc_params,
                timeout=rpc_timeout,
                session=sess,
            )
        except RpcCallError as exc:
            logger.warning(
                "wechat.preparePrivateChat RPC failed device=%s sub=%s role=%s exc_type=%s",
                device_id,
                clean_sub,
                clean_role,
                type(exc).__name__,
            )
            return False, "DEVICE_RPC_ERROR", "设备私聊准备通信异常，已阻断发送", {}

        if not isinstance(prep_res, dict):
            return False, "PREPARE_PRIVATE_CHAT_INVALID_RESPONSE", "设备私聊准备返回格式无效", {}
        if prep_res.get("ok") is not True:
            raw_code = str(prep_res.get("error_code") or "").strip()
            err_code = raw_code if _SAFE_ERROR_CODE_RE.match(raw_code) else "PREPARE_PRIVATE_CHAT_FAILED"
            if err_code in {"DUAL_APP_CHOOSER_ACTIVE", "DUAL_WECHAT_CHOOSER_BLOCKED"}:
                err_code = "DUAL_APP_CHOOSER_VISIBLE"
            if _prep_response_invalidates_identity(
                prep_res,
                err_code,
                verified_wechat_id=clean_wxid,
                expected_wechat_account_name=expected_wechat_account_name,
            ):
                _clear_bound_verifications(
                    ws_hub,
                    device_id,
                    subscription_id=clean_sub,
                    expected_ws_session_id=expected_ws_session_id,
                    expected_session=sess,
                    expected_binding_version=bv,
                )
            logger.warning(
                "wechat.preparePrivateChat rejected device=%s sub=%s role=%s error_code=%s",
                device_id,
                clean_sub,
                clean_role,
                err_code,
            )
            return False, err_code, "设备未能完成受控私聊切换核验，已阻断发送", {}

        ctv_id = str(prep_res.get("contact_verification_id") or "").strip()
        hub_ok, hub_code, hub_detail, _ = verify_hub_contact_credential(
            ws_hub,
            device_id=device_id,
            expected_ws_session_id=expected_ws_session_id,
            contact_verification_id=ctv_id,
            subscription_id=clean_sub,
            binding_version=bv,
            verified_wechat_id=clean_wxid,
            stable_contact_id=clean_stable,
            display_name=clean_name,
            role=clean_role,
        )
        if not hub_ok:
            logger.warning(
                "Hub credential verification failed device=%s sub=%s role=%s error_code=%s",
                device_id,
                clean_sub,
                clean_role,
                hub_code,
            )
            return False, hub_code, hub_detail, {}

        try:
            snap_raw = await ws_hub.call_rpc(
                device_id,
                "observe.snapshot",
                {"include_tree": True, "include_screenshot": False, "som_overlay": False, "max_nodes": 120,
                 "purpose": "verified_send_chat"},
                timeout=rpc_timeout,
                session=sess,
            )
        except RpcCallError as exc:
            logger.warning(
                "observe.snapshot after prepare failed device=%s sub=%s role=%s exc_type=%s",
                device_id,
                clean_sub,
                clean_role,
                type(exc).__name__,
            )
            return False, "DEVICE_RPC_ERROR", "切窗后界面快照通信异常，已阻断发送", {}

        hub_ok_after, hub_code_after, hub_detail_after, _ = verify_hub_contact_credential(
            ws_hub,
            device_id=device_id,
            expected_ws_session_id=expected_ws_session_id,
            contact_verification_id=ctv_id,
            subscription_id=clean_sub,
            binding_version=bv,
            verified_wechat_id=clean_wxid,
            stable_contact_id=clean_stable,
            display_name=clean_name,
            role=clean_role,
        )
        if not hub_ok_after:
            return False, hub_code_after, hub_detail_after, {}

        obs = unwrap_observation(snap_raw)
        obs_dict = obs if isinstance(obs, dict) else {}
        snap_ok, snap_code, snap_detail = verify_prepared_chat_snapshot(
            obs_dict,
            ws_hub=ws_hub,
            device_id=device_id,
            subscription_id=clean_sub,
            binding_version=bv,
            verified_wechat_id=clean_wxid,
            expected_wechat_account_name=expected_wechat_account_name,
            stable_contact_id=clean_stable,
            display_name=clean_name,
            role=clean_role,
            contact_verification_id=ctv_id,
            expected_ws_session_id=expected_ws_session_id,
            expected_session=sess,
        )
        if not snap_ok:
            logger.warning(
                "Prepared chat snapshot verification failed device=%s sub=%s role=%s error_code=%s",
                device_id,
                clean_sub,
                clean_role,
                snap_code,
            )
            return False, snap_code, snap_detail, obs_dict

        if meta_out is not None:
            meta_out["contact_verification_id"] = ctv_id
        return True, "", "", obs_dict


def _has_live_follow_and_prepare_caps(dev: Device | None, ws_hub, device_id: str) -> bool:
    if ws_hub is None or not device_id:
        return False
    sess = ws_hub.get_session(device_id)
    if sess is None or not getattr(sess, "registered", False) or getattr(sess, "closed", False):
        return False
    if getattr(sess, "paused", False):
        return False
    if _is_simulated_device(dev, ws_hub, device_id):
        return False
    sess_caps = {str(c).strip() for c in (getattr(sess, "capabilities", None) or []) if str(c).strip()}
    return VERIFIED_CHAT_PREPARE_CAPABILITY in sess_caps and VERIFIED_CHAT_FOLLOW_CAPABILITY in sess_caps


def _is_follow_notification_ts_fresh(
    ts_ms: Any,
    sess: Any,
    *,
    now_ms: int | None = None,
) -> bool:
    if type(ts_ms) is not int:
        return False
    if ts_ms <= 1_000_000_000_000:
        return False
    cur_ms = int(time.time() * 1000) if now_ms is None else now_ms
    if cur_ms - ts_ms > FOLLOW_WAKE_FRESHNESS_MS:
        return False
    if ts_ms > cur_ms + FOLLOW_WAKE_FUTURE_SKEW_MS:
        return False
    conn_dt = _as_utc(getattr(sess, "connected_at", None))
    if conn_dt is not None and ts_ms < int(conn_dt.timestamp() * 1000) - FOLLOW_WAKE_CONNECT_SKEW_MS:
        return False
    return True


def _is_fresh_primary_single_chat_notification(
    payload: dict[str, Any],
    sess: Any,
) -> tuple[bool, str, int]:
    pkg_val = payload.get("pkg")
    if not isinstance(pkg_val, str) or pkg_val.strip() != WECHAT_PACKAGE:
        return False, "", 0
    sp_val = payload.get("source_proof")
    if not isinstance(sp_val, str) or sp_val.strip() != FOLLOW_NOTIFICATION_SOURCE_PROOF:
        return False, "", 0
    if "is_clone" in payload and payload.get("is_clone") is not False:
        return False, "", 0
    raw_slot_val = payload.get("wechat_clone_slot")
    alt_slot_val = payload.get("clone_slot")
    raw_slot = raw_slot_val.strip().lower() if isinstance(raw_slot_val, str) else ""
    alt_slot = alt_slot_val.strip().lower() if isinstance(alt_slot_val, str) else ""
    if ("wechat_clone_slot" in payload and raw_slot != "primary") or ("clone_slot" in payload and alt_slot != "primary"):
        return False, "", 0
    if raw_slot != "primary" and alt_slot != "primary":
        return False, "", 0
    if "active_clone_slot" in payload:
        active_slot_val = payload.get("active_clone_slot")
        if not isinstance(active_slot_val, str) or active_slot_val.strip().lower() != "primary":
            return False, "", 0
    if "android_user_id" not in payload:
        return False, "", 0
    raw_uid = payload.get("android_user_id")
    if type(raw_uid) is not int or raw_uid != 0:
        return False, "", 0
    if "user_id" in payload and payload.get("user_id") is not None:
        raw_alt_uid = payload.get("user_id")
        if type(raw_alt_uid) is not int or raw_alt_uid != 0:
            return False, "", 0
    if payload.get("is_group") is not False:
        return False, "", 0
    if any(bool(payload.get(k)) for k in ("is_history", "history_backfill", "is_self_echo", "stale")):
        return False, "", 0
    if str(payload.get("identity_confidence") or "").strip().lower() == "simulated":
        return False, "", 0
    action_val = payload.get("action")
    if isinstance(action_val, str) and action_val.strip().lower() in ("removed", "cancel", "cancelled", "cleared"):
        return False, "", 0
    raw_ts = payload.get("ts_ms")
    if not _is_follow_notification_ts_fresh(raw_ts, sess):
        return False, "", 0
    title_val = payload.get("title")
    clean_title = title_val.strip() if isinstance(title_val, str) else ""
    if not clean_title or clean_title in ("微信", "WeChat") or _GROUP_TITLE_SUFFIX_RE.search(clean_title):
        return False, "", 0
    return True, clean_title, raw_ts


async def _has_valid_superbots_grant(
    session,
    sub: ServiceSubscription,
    dev: Device | None,
    *,
    now: datetime,
) -> bool:
    from app.services.wechat_cs_superbots import (
        _grant_matches_subscription,
        _validate_superbots_device,
    )

    grant = (
        await session.execute(
            select(WeChatCsChannelGrant)
            .where(
                WeChatCsChannelGrant.subscription_id == sub.id,
                WeChatCsChannelGrant.revoked_at.is_(None),
                WeChatCsChannelGrant.active_subscription_id == sub.id,
                WeChatCsChannelGrant.provider == "superbots",
            )
            .limit(1)
        )
    ).scalar_one_or_none()
    if grant is None:
        return False
    ok, _ = _grant_matches_subscription(grant, sub, now=now)
    if not ok:
        return False
    user = await session.get(User, grant.user_id)
    if user is None or user.status != "active":
        return False
    valid_dev, err_code, _ = await _validate_superbots_device(session, user=user, sub=sub)
    if dev is None or valid_dev is None or err_code or valid_dev.id != dev.id:
        return False
    return True


async def _resolve_verified_follow_target(
    db,
    ws_hub,
    *,
    device_id: str,
    clean_title: str,
    expected_sub_id: str = "",
    expected_role: str = "",
    expected_stable_contact_id: str = "",
    expected_binding_version: int = 0,
    expected_session: Any = None,
    expected_ws_session_id: str = "",
) -> dict[str, Any] | None:
    from app.services.wechat_operator_relay import get_operator_relay_config

    if not device_id or not clean_title:
        return None
    if not _is_same_active_session(
        ws_hub,
        device_id,
        expected_ws_session_id=expected_ws_session_id,
        expected_session=expected_session,
    ):
        return None
    async with db.session_factory() as session:
        dev = await session.get(Device, device_id)
        if dev is None or dev.status == "paused" or not _has_live_follow_and_prepare_caps(dev, ws_hub, device_id):
            return None
        subs = list(
            (
                await session.execute(
                    select(ServiceSubscription).where(
                        ServiceSubscription.service_code == "wechat_cs",
                        ServiceSubscription.status == "active",
                        ServiceSubscription.channel_type == "device_wechat",
                        ServiceSubscription.bound_device_id == device_id,
                    ).order_by(ServiceSubscription.id)
                )
            ).scalars().all()
        )
        primary_subs = [s for s in subs if (s.wechat_clone_slot or "primary").strip() == "primary"]
        if len(primary_subs) != 1:
            return None
        sub = primary_subs[0]
        now = utcnow()
        if not _is_primary_sub_ready(sub, device_id, now=now):
            return None
        cur_bv = int(sub.binding_version or 1)
        verified_wxid = (sub.wechat_id or "").strip()
        if expected_sub_id and sub.id != expected_sub_id:
            return None
        if expected_binding_version > 0 and cur_bv != expected_binding_version:
            return None
        if not await _has_valid_superbots_grant(session, sub, dev, now=now):
            return None
        if (
            ws_hub.get_wechat_login_verification(
                device_id,
                sub.id,
                binding_version=cur_bv,
                wechat_id=verified_wxid,
                clone_slot="primary",
            )
            is None
        ):
            return None

        cfg = get_operator_relay_config(sub)
        op_wxid = (
            str(cfg.get("operator_wechat_id") or "").strip()
            if (cfg.get("enabled") and cfg.get("binding_state") == "bound")
            else ""
        )
        op_name_match = bool(
            cfg.get("enabled")
            and cfg.get("binding_state") == "bound"
            and str(cfg.get("operator_display_name") or "").strip() == clean_title
        )

        cust_rows = list(
            (
                await session.execute(
                    select(WeChatCsCustomer).where(
                        WeChatCsCustomer.subscription_id == sub.id,
                        WeChatCsCustomer.customer_name == clean_title,
                    )
                )
            ).scalars().all()
        )
        if len(cust_rows) > 1 or (len(cust_rows) >= 1 and op_name_match):
            return None

        if len(cust_rows) == 1:
            if expected_role and expected_role != "customer":
                return None
            cust = cust_rows[0]
            if not is_verified_customer_prepare_eligible(
                sub=sub,
                cust=cust,
                dev=dev,
                ws_hub=ws_hub,
                device_id=device_id,
                operator_wechat_id=op_wxid,
                now=now,
            ):
                return None
            stable_id = (cust.stable_contact_id or "").strip()
            if expected_stable_contact_id and stable_id != expected_stable_contact_id:
                return None
            ctv_events = list(
                (
                    await session.execute(
                        select(WeChatCsInboundEvent).where(
                            WeChatCsInboundEvent.subscription_id == sub.id,
                            WeChatCsInboundEvent.event_type == "contact_verified",
                            WeChatCsInboundEvent.device_id == device_id,
                            WeChatCsInboundEvent.binding_version == cur_bv,
                            WeChatCsInboundEvent.customer_id == cust.id,
                        )
                    )
                ).scalars().all()
            )
            if not any(
                isinstance(ev.meta_json, dict)
                and ev.meta_json.get("live_role") == "customer"
                and ev.meta_json.get("stable_contact_id") == stable_id
                and ev.meta_json.get("verified_wechat_id") == verified_wxid
                and ev.meta_json.get("wechat_clone_slot") == "primary"
                and ev.meta_json.get("real_device") is True
                for ev in ctv_events
            ):
                return None
            if not _is_same_active_session(
                ws_hub,
                device_id,
                expected_ws_session_id=expected_ws_session_id,
                expected_session=expected_session,
            ) or not ws_hub.has_active_wechat_contact_verification(
                device_id,
                subscription_id=sub.id,
                binding_version=cur_bv,
                verified_wechat_id=verified_wxid,
                stable_contact_id=stable_id,
                contact_display_name=clean_title,
                live_role="customer",
                clone_slot="primary",
            ):
                return None
            return {
                "device_id": device_id,
                "subscription_id": sub.id,
                "binding_version": cur_bv,
                "verified_wechat_id": verified_wxid,
                "expected_wechat_account_name": (sub.wechat_account_name or "").strip(),
                "stable_contact_id": stable_id,
                "display_name": clean_title,
                "role": "customer",
            }

        if not op_name_match:
            return None
        if expected_role and expected_role != "operator":
            return None
        if not is_verified_operator_prepare_eligible(
            sub=sub,
            cfg=cfg,
            dev=dev,
            ws_hub=ws_hub,
            device_id=device_id,
            allow_device_verified_pairing=False,
            now=now,
        ):
            return None
        if expected_stable_contact_id and op_wxid != expected_stable_contact_id:
            return None
        pair_rows = list(
            (
                await session.execute(
                    select(WeChatCsOperatorPairing)
                    .where(
                        WeChatCsOperatorPairing.subscription_id == sub.id,
                        WeChatCsOperatorPairing.status == "confirmed",
                        WeChatCsOperatorPairing.binding_version == cur_bv,
                        WeChatCsOperatorPairing.observed_device_id == device_id,
                    )
                    .order_by(WeChatCsOperatorPairing.confirmed_at.desc())
                )
            ).scalars().all()
        )
        if not any(
            row.confirmed_at is not None
            and (row.observed_clone_slot or "").strip() == "primary"
            and (row.observed_identity_confidence or "").strip() == "verified_device"
            and (row.observed_sender_wechat_id or "").strip() == op_wxid
            and int(getattr(row, "relay_binding_version", 1) or 1) + 1 == int(cfg["relay_binding_version"])
            and bool((row.test_notice_id or "").strip())
            and (row.test_notice_status or "").strip() in ("ui_displayed", "unknown")
            and (row.observed_sender_name or row.expected_operator_display_name or "").strip() == clean_title
            for row in pair_rows
        ):
            return None
        if not _is_same_active_session(
            ws_hub,
            device_id,
            expected_ws_session_id=expected_ws_session_id,
            expected_session=expected_session,
        ) or not ws_hub.has_active_wechat_contact_verification(
            device_id,
            subscription_id=sub.id,
            binding_version=cur_bv,
            verified_wechat_id=verified_wxid,
            stable_contact_id=op_wxid,
            contact_display_name=clean_title,
            live_role="operator",
            clone_slot="primary",
        ):
            return None
        return {
            "device_id": device_id,
            "subscription_id": sub.id,
            "binding_version": cur_bv,
            "verified_wechat_id": verified_wxid,
            "expected_wechat_account_name": (sub.wechat_account_name or "").strip(),
            "stable_contact_id": op_wxid,
            "display_name": clean_title,
            "role": "operator",
        }


async def maybe_schedule_verified_chat_follow_wake(
    db,
    ws_hub,
    *,
    device_id: str,
    payload: dict[str, Any],
) -> bool:
    if ws_hub is None or not device_id or not isinstance(payload, dict):
        return False
    sess = ws_hub.get_session(device_id)
    if sess is None or not getattr(sess, "registered", False) or getattr(sess, "closed", False) or getattr(sess, "paused", False):
        return False
    expected_ws_session_id = getattr(sess, "ws_session_id", "")
    sess_caps = {str(c).strip() for c in (getattr(sess, "capabilities", None) or []) if str(c).strip()}
    if (
        VERIFIED_CHAT_FOLLOW_CAPABILITY not in sess_caps
        or VERIFIED_CHAT_PREPARE_CAPABILITY not in sess_caps
        or "simulated_test_device" in sess_caps
    ):
        return False
    ok_notif, clean_title, notif_ts_ms = _is_fresh_primary_single_chat_notification(payload, sess)
    if not ok_notif:
        return False
    plan = await _resolve_verified_follow_target(
        db,
        ws_hub,
        device_id=device_id,
        clean_title=clean_title,
        expected_session=sess,
        expected_ws_session_id=expected_ws_session_id,
    )
    if plan is None:
        return False
    if (
        not _is_same_active_session(
            ws_hub,
            device_id,
            expected_ws_session_id=expected_ws_session_id,
            expected_session=sess,
        )
        or not getattr(sess, "registered", False)
        or getattr(sess, "paused", False)
        or not _is_follow_notification_ts_fresh(notif_ts_ms, sess)
    ):
        return False
    plan["ts_ms"] = notif_ts_ms
    plan["ws_session_id"] = expected_ws_session_id

    key = (plan["subscription_id"], plan["role"], plan["stable_contact_id"])
    now_mono = time.monotonic()
    while sess.follow_wake_recent_ts and (now_mono - sess.follow_wake_recent_ts[0]) >= FOLLOW_WAKE_WINDOW_SEC:
        sess.follow_wake_recent_ts.popleft()
    if len(sess.follow_wake_recent_ts) >= FOLLOW_WAKE_MAX_PER_WINDOW:
        return False
    if (
        sess.follow_wake_last_target == key
        and (now_mono - sess.follow_wake_last_at_mono) < FOLLOW_WAKE_SAME_TARGET_COOLDOWN_SEC
        and not sess.follow_wake_pending
    ):
        return False
    now_ms = int(time.time() * 1000)
    stale_keys = [
        k
        for k, v in sess.follow_wake_pending.items()
        if v.get("ws_session_id") != expected_ws_session_id
        or not _is_follow_notification_ts_fresh(v.get("ts_ms"), sess, now_ms=now_ms)
    ]
    for k in stale_keys:
        sess.follow_wake_pending.pop(k, None)
    if key in sess.follow_wake_pending:
        existing_ts = int(sess.follow_wake_pending[key].get("ts_ms") or 0)
        if notif_ts_ms < existing_ts:
            plan["ts_ms"] = existing_ts
        sess.follow_wake_pending[key] = plan
        return True
    if len(sess.follow_wake_pending) >= FOLLOW_WAKE_MAX_PENDING:
        return False
    sess.follow_wake_pending[key] = plan
    if sess.follow_wake_scheduled:
        return True
    sess.follow_wake_scheduled = True

    async def _run_follow_wake_loop() -> None:
        try:
            while True:
                if (
                    not _is_same_active_session(
                        ws_hub,
                        device_id,
                        expected_ws_session_id=expected_ws_session_id,
                        expected_session=sess,
                    )
                    or not getattr(sess, "registered", False)
                    or getattr(sess, "paused", False)
                ):
                    sess.follow_wake_pending.clear()
                    break
                cur_mono = time.monotonic()
                while sess.follow_wake_recent_ts and (cur_mono - sess.follow_wake_recent_ts[0]) >= FOLLOW_WAKE_WINDOW_SEC:
                    sess.follow_wake_recent_ts.popleft()
                if len(sess.follow_wake_recent_ts) >= FOLLOW_WAKE_MAX_PER_WINDOW:
                    sess.follow_wake_pending.clear()
                    break
                pop_now_ms = int(time.time() * 1000)
                stale_keys = [
                    k
                    for k, v in sess.follow_wake_pending.items()
                    if v.get("ws_session_id") != expected_ws_session_id
                    or not _is_follow_notification_ts_fresh(v.get("ts_ms"), sess, now_ms=pop_now_ms)
                ]
                for k in stale_keys:
                    sess.follow_wake_pending.pop(k, None)
                if not sess.follow_wake_pending:
                    break
                wait_ev = sess.verify_done_events.get(sess.verify_seq) if sess.verify_seq else None
                if wait_ev is not None:
                    await wait_ev.wait()
                    continue
                queued_plan: dict[str, Any] | None = None
                next_key: tuple[str, str, str] | None = None
                try:
                    async with device_exec_lock.ensure_serial_hold(
                        device_id,
                        f"follow_wake:{expected_ws_session_id[:12]}",
                    ):
                        if (
                            not _is_same_active_session(
                                ws_hub,
                                device_id,
                                expected_ws_session_id=expected_ws_session_id,
                                expected_session=sess,
                            )
                            or not getattr(sess, "registered", False)
                            or getattr(sess, "paused", False)
                        ):
                            sess.follow_wake_pending.clear()
                            continue
                        lock_now_ms = int(time.time() * 1000)
                        while sess.follow_wake_pending:
                            cand_key = next(iter(sess.follow_wake_pending))
                            cand_plan = sess.follow_wake_pending.pop(cand_key)
                            if (
                                cand_plan.get("ws_session_id") == expected_ws_session_id
                                and _is_follow_notification_ts_fresh(cand_plan.get("ts_ms"), sess, now_ms=lock_now_ms)
                            ):
                                next_key = cand_key
                                queued_plan = cand_plan
                                break
                        if queued_plan is None or next_key is None:
                            continue
                        verified_plan = await _resolve_verified_follow_target(
                            db,
                            ws_hub,
                            device_id=device_id,
                            clean_title=queued_plan["display_name"],
                            expected_sub_id=queued_plan["subscription_id"],
                            expected_role=queued_plan["role"],
                            expected_stable_contact_id=queued_plan["stable_contact_id"],
                            expected_binding_version=int(queued_plan["binding_version"]),
                            expected_session=sess,
                            expected_ws_session_id=expected_ws_session_id,
                        )
                        if verified_plan is None:
                            continue
                        if (
                            not _is_same_active_session(
                                ws_hub,
                                device_id,
                                expected_ws_session_id=expected_ws_session_id,
                                expected_session=sess,
                            )
                            or not getattr(sess, "registered", False)
                            or getattr(sess, "paused", False)
                            or not _is_follow_notification_ts_fresh(queued_plan.get("ts_ms"), sess)
                        ):
                            continue
                        now_exec = time.monotonic()
                        while sess.follow_wake_recent_ts and (now_exec - sess.follow_wake_recent_ts[0]) >= FOLLOW_WAKE_WINDOW_SEC:
                            sess.follow_wake_recent_ts.popleft()
                        if len(sess.follow_wake_recent_ts) >= FOLLOW_WAKE_MAX_PER_WINDOW:
                            sess.follow_wake_pending.clear()
                            continue
                        sess.follow_wake_recent_ts.append(now_exec)
                        sess.follow_wake_last_target = next_key
                        sess.follow_wake_last_at_mono = now_exec
                        ok_prep, err_code, _, _ = await prepare_verified_private_chat(
                            ws_hub,
                            device_id=device_id,
                            subscription_id=verified_plan["subscription_id"],
                            binding_version=int(verified_plan["binding_version"]),
                            verified_wechat_id=verified_plan["verified_wechat_id"],
                            expected_wechat_account_name=verified_plan["expected_wechat_account_name"],
                            stable_contact_id=verified_plan["stable_contact_id"],
                            display_name=verified_plan["display_name"],
                            role=verified_plan["role"],
                            resume_only=True,
                            expected_ws_session_id=expected_ws_session_id,
                            expected_session=sess,
                        )
                        if not ok_prep:
                            safe_err_code = (
                                err_code
                                if _SAFE_ERROR_CODE_RE.match(str(err_code or ""))
                                else "PREPARE_PRIVATE_CHAT_FAILED"
                            )
                            logger.warning(
                                "Verified chat follow prepare skipped device=%s sub=%s role=%s error_code=%s",
                                device_id,
                                verified_plan["subscription_id"],
                                verified_plan["role"],
                                safe_err_code,
                            )
                except Exception as exc:
                    raw_code = str(exc).split(":", 1)[0].strip() if isinstance(exc, RuntimeError) else ""
                    safe_code = raw_code if _SAFE_ERROR_CODE_RE.match(raw_code) else "FOLLOW_WAKE_ERROR"
                    logger.warning(
                        "Verified chat follow wake skipped device=%s sub=%s role=%s error_code=%s exc_type=%s",
                        device_id,
                        (queued_plan or {}).get("subscription_id", ""),
                        (queued_plan or {}).get("role", ""),
                        safe_code,
                        type(exc).__name__,
                    )
                await asyncio.sleep(0)
        finally:
            sess.follow_wake_scheduled = False
            if (
                not _is_same_active_session(
                    ws_hub,
                    device_id,
                    expected_ws_session_id=expected_ws_session_id,
                    expected_session=sess,
                )
                or getattr(sess, "paused", False)
            ):
                sess.follow_wake_pending.clear()

    if not ws_hub.schedule_follow_wake_job(device_id, sess, _run_follow_wake_loop):
        sess.follow_wake_scheduled = False
        sess.follow_wake_pending.pop(key, None)
        return False
    return True
