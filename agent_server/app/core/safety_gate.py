from __future__ import annotations

import math
import re
from dataclasses import dataclass
from typing import Any

from app.core.protocol import ObservationEnvelope, UiNode

PASSWORD_MANAGER_PACKAGES: frozenset[str] = frozenset(
    {
        "com.agilebits.onepassword",
        "com.x8bit.bitwarden",
        "keepass2android.keepass2android",
        "keepass2android.keepass2android_nonet",
        "com.kunzisoft.keepass.free",
        "com.kunzisoft.keepass.libre",
        "com.lastpass.lpandroid",
        "com.dashlane",
        "proton.android.pass",
        "com.nordpass.android.app.password.manager",
        "com.google.android.apps.authenticator2",
        "com.azure.authenticator",
        "com.duosecurity.duomobile",
        "org.fedorahosted.freeotp",
        "com.beemdevelopment.aegis",
        "com.apple.Passwords",
    }
)

DANGEROUS_URI_SCHEMES: frozenset[str] = frozenset(
    {"file", "content", "javascript", "data", "intent", "vbscript"}
)

CHAT_PACKAGES: frozenset[str] = frozenset(
    {
        "com.tencent.mm",
        "com.tencent.mobileqq",
        "com.alibaba.android.rimet",
        "com.ss.android.lark",
        "com.tencent.wework",
        "org.telegram.messenger",
        "com.whatsapp",
        "com.discord",
    }
)

CJK_LEAD_INS: tuple[str, ...] = (
    "立即",
    "马上",
    "确认并",
    "同意并",
    "继续",
    "一键",
    "免密",
    "指纹",
    "刷脸",
    "面容",
    "极速",
    "安全",
    "去",
    "点击",
)

CJK_NAV_NEGATIVES: tuple[str, ...] = (
    "方式",
    "设置",
    "管理",
    "记录",
    "历史",
    "详情",
    "明细",
    "说明",
    "帮助",
    "客服",
    "规则",
    "协议",
    "账单",
    "中心",
    "查询",
    "进度",
    "状态",
)

EN_NAV_NEGATIVES: frozenset[str] = frozenset(
    {
        "method",
        "methods",
        "setting",
        "settings",
        "history",
        "detail",
        "details",
        "record",
        "records",
        "help",
        "policy",
        "terms",
        "status",
        "manage",
        "option",
        "options",
    }
)

CJK_PAYMENT_CORES: tuple[str, ...] = (
    "支付",
    "付款",
    "转账",
    "汇款",
    "提现",
    "充值",
    "还款",
    "借款",
    "买入",
    "卖出",
    "申购",
    "赎回",
    "塞钱进红包",
    "发红包",
    "立即购买",
    "立即抢购",
    "提交订单",
    "确认下单",
    "去结算",
    "结算",
    "打赏",
    "开通会员",
    "续费",
)

EN_PAYMENT_WORDS: tuple[str, ...] = (
    "pay",
    "checkout",
    "purchase",
    "buy now",
    "place order",
    "transfer",
    "withdraw",
    "top up",
    "recharge",
    "donate",
    "subscribe",
)

CJK_GENERIC_COMMITS: frozenset[str] = frozenset({"确认", "确定", "提交", "同意", "完成", "开通", "授权"})
EN_GENERIC_COMMITS: frozenset[str] = frozenset(
    {"confirm", "submit", "approve", "authorize", "pay now", "continue to pay"}
)

CJK_DESTRUCTIVE_CORES: tuple[str, ...] = (
    "删除",
    "清空",
    "卸载",
    "注销账号",
    "永久删除",
    "解散",
    "退出群聊",
    "拉黑",
    "解除绑定",
    "格式化",
    "重置",
)
EN_DESTRUCTIVE_WORDS: tuple[str, ...] = (
    "delete",
    "remove",
    "uninstall",
    "clear all",
    "erase",
    "deactivate",
    "close account",
    "format",
)

CJK_SEND_CORES: frozenset[str] = frozenset({"发送", "发布", "发帖", "评论", "回复", "转发"})
EN_SEND_WORDS: frozenset[str] = frozenset({"send", "post", "publish", "reply"})

PAYMENT_RES_TOKENS: frozenset[str] = frozenset({"pay", "checkout", "cashier", "transfer", "redpacket", "buy_now"})
DESTRUCTIVE_RES_TOKENS: frozenset[str] = frozenset({"delete", "trash", "uninstall", "remove", "clear_all"})
SEND_RES_TOKENS: frozenset[str] = frozenset({"send", "publish", "post_btn"})

CURRENCY_RE = re.compile(
    r"(?:[¥￥$€£]\s*\d+(?:[.,]\d{1,2})?|\b\d+(?:[.,]\d{1,2})?\s*(?:元|美元|USDT|USDC|BTC|ETH)\b)",
    re.IGNORECASE,
)

OTP_RE = re.compile(
    r"(验证码|校验码|动态码|verification\s*code|security\s*code|OTP)([^\d]{0,12})(\d{4,8})",
    re.IGNORECASE,
)

PUNCT_CLEAN_RE = re.compile(r"[\s\d.,:：!！?？()（）\[\]【】+·\-—_]+")


@dataclass(slots=True)
class SafetyDecision:
    allowed: bool
    category: str = "safe"
    reason: str = ""
    target_label: str = ""
    tree_hash: str = ""

    def to_dict(self) -> dict[str, Any]:
        return {
            "allowed": self.allowed,
            "category": self.category,
            "reason": self.reason,
            "target_label": self.target_label,
            "tree_hash": self.tree_hash,
        }


def pending_safety_action(action: dict[str, Any], category: str, tree_hash: str) -> dict[str, Any]:
    # Only explicit human-confirmable decisions may become resumable. Never elevate a hard block.
    if category not in {"payment", "destructive", "send_message"} or not action or not tree_hash or tree_hash == "*":
        return {"_pending_safety_tree_hash": "", "_pending_safety_action": None}
    return {"_pending_safety_tree_hash": tree_hash, "_pending_safety_action": action}


def blocked_action_from_rpc(
    request: dict[str, Any], response: dict[str, Any],
) -> dict[str, Any]:
    """Only trust the gate's own target and hash. A later observation may show a different screen."""
    details = response.get("data") or {}
    action = request.get("action") or {}
    if request.get("steps") and response.get("steps"):
        failed = response["steps"][-1]
        idx = failed.get("index")
        steps = request["steps"]
        if isinstance(idx, int) and 0 <= idx < len(steps):
            action = steps[idx].get("action", steps[idx])
            details = failed.get("data") or {}
    screen = details.get("tree_hash", "")
    obs = response.get("observation")
    if obs is not None and (obs.get("tree_hash") != screen or obs.get("screenshot_blocked")):
        screen = ""
    return pending_safety_action(action, details.get("category", ""), screen)


def mask_sensitive_otp_text(text: str) -> tuple[str, bool]:
    if not text:
        return text, False
    redacted = False

    def _repl(m: re.Match[str]) -> str:
        nonlocal redacted
        redacted = True
        return f"{m.group(1)}{m.group(2)}••••••"

    return OTP_RE.sub(_repl, text), redacted


def redact_observation(obs: ObservationEnvelope, *, mask_otp: bool = True) -> ObservationEnvelope:
    """Redacts one-time SMS/auth verification codes from untrusted UI nodes & Toasts before LLM/MCP consumption."""
    if not mask_otp:
        return obs
    did_redact = obs.safety_redacted
    new_nodes: list[UiNode] = []
    for n in obs.nodes:
        t_masked, r1 = mask_sensitive_otp_text(n.text)
        d_masked, r2 = mask_sensitive_otp_text(n.desc)
        if r1 or r2:
            did_redact = True
            new_nodes.append(n.model_copy(update={"text": t_masked, "desc": d_masked}))
        else:
            new_nodes.append(n)

    new_toasts: list[str] = []
    for toast in obs.recent_toasts:
        tm, rt = mask_sensitive_otp_text(toast)
        if rt:
            did_redact = True
        new_toasts.append(tm)

    new_events = []
    for event in obs.last_action_events:
        masked, changed = mask_sensitive_otp_text(event)
        did_redact |= changed
        new_events.append(masked)

    if not did_redact:
        return obs
    return obs.model_copy(
        update={
            "nodes": new_nodes,
            "recent_toasts": new_toasts,
            "last_action_events": new_events,
            "safety_redacted": True,
        }
    )


def evaluate_action_safety(
    action: dict[str, Any] | None,
    obs: ObservationEnvelope | None,
    *,
    mode: str = "payments",
    blocked_packages: set[str] | list[str] | None = None,
    approval_tree_hash: str | None = None,
) -> SafetyDecision:
    """
    Deterministic server-side Human-in-the-Loop Safety Gate ("Enforce, don't instruct").
    Protects AgenticMobileHandler, WorkflowDsl, and MCP `mobile_act` / `mobile_batch`
    independently of LLM judgment or prompt injection.
    """
    if not isinstance(action, dict):
        return SafetyDecision(allowed=True)

    norm_mode = (mode or "payments").strip().lower()
    if norm_mode in ("none", "disabled"):
        norm_mode = "off"
    elif norm_mode in ("commits", "strict", "all_commits"):
        norm_mode = "commits"
    elif norm_mode != "off":
        norm_mode = "payments"

    act_type = str(action.get("type") or "").strip().lower()
    extra_blocked = set(blocked_packages or ())
    all_blocked = set(PASSWORD_MANAGER_PACKAGES) | extra_blocked
    curr_pkg = (obs.pkg if obs else "").strip()
    curr_hash = (obs.tree_hash if obs else "").strip()

    if approval_tree_hash and (approval_tree_hash == "*" or not curr_hash or approval_tree_hash != curr_hash):
        return SafetyDecision(False, "stale_approval", "审批期间界面已变化或缺少有效快照，请重新确认", tree_hash=curr_hash)

    # 1. L1 App Launch & URI Guard
    if act_type == "open_app":
        target_pkg = str(action.get("package") or "").strip()
        if target_pkg in all_blocked:
            return SafetyDecision(
                allowed=False,
                category="password_manager",
                reason=f"安全门禁拦截：禁止自动化打开受保护密码库/禁区应用 ({target_pkg})",
                target_label=target_pkg,
                tree_hash=curr_hash,
            )
        return SafetyDecision(allowed=True)

    if act_type == "open_uri":
        uri = str(action.get("uri") or "").strip()
        scheme = uri.split(":", 1)[0].lower() if ":" in uri else ""
        if scheme in DANGEROUS_URI_SCHEMES:
            return SafetyDecision(
                allowed=False,
                category="dangerous_scheme",
                reason=f"安全门禁拦截：拒绝高危 URI Scheme ({scheme}:)",
                target_label=uri[:64],
                tree_hash=curr_hash,
            )
        lower_uri = uri.lower()
        if norm_mode != "off" and (
            lower_uri.startswith("alipays://platformapi/startapp?appid=20000067")
            or ("pay" in lower_uri and (lower_uri.startswith("weixin://") or lower_uri.startswith("alipays://")))
        ):
            return _check_approval(
                category="payment",
                reason=f"安全门禁拦截：检测到支付类 DeepLink ({uri[:48]})，需人工确认",
                label=uri[:48],
                curr_hash=curr_hash,
                approval_tree_hash=approval_tree_hash,
            )
        return SafetyDecision(allowed=True)

    # 2. Active Foreground Off-Limits App Guard
    if curr_pkg and curr_pkg in all_blocked and act_type not in ("wait", "global_action", "list_packages"):
        return SafetyDecision(
            allowed=False,
            category="password_manager",
            reason=f"安全门禁拦截：当前前台为受保护应用 ({curr_pkg})，禁止自动化交互",
            target_label=curr_pkg,
            tree_hash=curr_hash,
        )

    if norm_mode == "off" or obs is None or not obs.nodes:
        return SafetyDecision(allowed=True)

    # 3. Resolve target UI node (including short-swipe & non-editor Enter disguises)
    target_node = _resolve_target_node(act_type, action, obs)
    if target_node is None:
        return SafetyDecision(allowed=True)

    if "selected" in target_node.flags and len(target_node.bounds) == 4 and target_node.bounds[1] >= 880:
        return SafetyDecision(allowed=True)

    raw_label = (target_node.text or target_node.desc or "").strip()
    res_id = (target_node.res or "").lower()

    if _is_navigation_label(raw_label):
        return SafetyDecision(allowed=True)

    is_chat_send = _is_chat_input_row_send(target_node, obs)
    screen_has_money = any(
        bool(CURRENCY_RE.search(n.text or "") or CURRENCY_RE.search(n.desc or "")) for n in obs.nodes
    )
    dialog_ctx = " ".join(
        f"{n.text} {n.desc}"
        for n in obs.nodes
        if n.win == "dialog" and not any(f in n.flags for f in ("clickable", "editable", "checkable"))
    )

    hit_direct_pay = _matches_payment_label(raw_label) or _matches_res_tokens(res_id, PAYMENT_RES_TOKENS)
    hit_ctx_pay = (not is_chat_send) and screen_has_money and _is_generic_commit_label(raw_label)
    hit_dialog_pay = (not is_chat_send) and _is_generic_commit_label(raw_label) and _matches_payment_label(dialog_ctx)
    if hit_direct_pay or hit_ctx_pay or hit_dialog_pay:
        disp = raw_label or res_id or f"{target_node.center}"
        return _check_approval(
            category="payment",
            reason=f"安全门禁拦截：检测到资金/支付确认操作「{disp}」，已暂停等待人工接管",
            label=disp,
            curr_hash=curr_hash,
            approval_tree_hash=approval_tree_hash,
        )

    hit_destructive = (
        _matches_destructive_label(raw_label)
        or _matches_res_tokens(res_id, DESTRUCTIVE_RES_TOKENS)
        or (_is_generic_commit_label(raw_label) and _matches_destructive_label(dialog_ctx))
    )
    if hit_destructive and norm_mode == "commits":
        disp = raw_label or res_id
        return _check_approval(
            category="destructive",
            reason=f"安全门禁拦截：检测到不可逆删除/注销操作「{disp}」，需人工确认",
            label=disp,
            curr_hash=curr_hash,
            approval_tree_hash=approval_tree_hash,
        )

    hit_send = is_chat_send or _matches_send_label(raw_label) or _matches_res_tokens(res_id, SEND_RES_TOKENS)
    if hit_send and norm_mode == "commits":
        disp = raw_label or res_id
        return _check_approval(
            category="send_message",
            reason=f"安全门禁拦截：严格提交模式下对外发送/发布「{disp}」需人工确认",
            label=disp,
            curr_hash=curr_hash,
            approval_tree_hash=approval_tree_hash,
        )

    return SafetyDecision(allowed=True)


def _check_approval(
    *,
    category: str,
    reason: str,
    label: str,
    curr_hash: str,
    approval_tree_hash: str | None,
) -> SafetyDecision:
    if approval_tree_hash:
        if curr_hash and approval_tree_hash == curr_hash:
            return SafetyDecision(allowed=True, category=category, target_label=label, tree_hash=curr_hash)
        return SafetyDecision(
            allowed=False,
            category="stale_approval",
            reason=f"安全门禁拦截(TOCTOU)：审批期间界面已变化 ({approval_tree_hash} -> {curr_hash})，请重新确认",
            target_label=label,
            tree_hash=curr_hash,
        )
    return SafetyDecision(
        allowed=False,
        category=category,
        reason=reason,
        target_label=label,
        tree_hash=curr_hash,
    )


def _resolve_target_node(act_type: str, action: dict[str, Any], obs: ObservationEnvelope) -> UiNode | None:
    if act_type in ("click_node", "long_click_node", "double_tap"):
        sel = action.get("selector")
        if isinstance(sel, dict):
            nid = sel.get("node_id")
            if isinstance(nid, int):
                for n in obs.nodes:
                    if n.id == nid:
                        return n
            txt = str(sel.get("text") or "").strip()
            if txt:
                for n in obs.nodes:
                    if n.text == txt or n.desc == txt:
                        return n
            txt_c = str(sel.get("text_contains") or "").strip().lower()
            if txt_c:
                for n in obs.nodes:
                    if txt_c in (n.text or "").lower() or txt_c in (n.desc or "").lower():
                        return n
            res = str(sel.get("res_id") or "").strip()
            if res:
                short = res.split(":id/", 1)[-1]
                for n in obs.nodes:
                    if n.res in (res, short):
                        return n
        if "x" in action and "y" in action:
            return _smallest_node_at(obs, int(action["x"]), int(action["y"]))
        return None

    if act_type in ("tap_coord", "esp_tap", "esp_double_tap", "esp_long_press"):
        if "x" in action and "y" in action:
            return _smallest_node_at(obs, int(action["x"]), int(action["y"]))
        return None

    if act_type in ("swipe_coord", "esp_swipe", "drag"):
        if all(k in action for k in ("x1", "y1", "x2", "y2")):
            x1, y1, x2, y2 = int(action["x1"]), int(action["y1"]), int(action["x2"]), int(action["y2"])
            if math.hypot(x2 - x1, y2 - y1) <= 35.0:
                return _smallest_node_at(obs, (x1 + x2) // 2, (y1 + y2) // 2)
        return None

    if act_type in ("press_key", "esp_key"):
        key = str(action.get("key") or "").lower()
        code = int(action.get("code") or 0)
        if key in ("enter", "done") or code in (40, 44):
            for n in obs.nodes:
                if "focused" in n.flags and "editable" not in n.flags:
                    return n
    return None


def _smallest_node_at(obs: ObservationEnvelope, x: int, y: int) -> UiNode | None:
    hits: list[tuple[int, UiNode]] = []
    for n in obs.nodes:
        if len(n.bounds) != 4:
            continue
        x1, y1, x2, y2 = n.bounds
        is_inter = n.src in ("ocr", "a11y+ocr") or any(
            f in n.flags for f in ("clickable", "editable", "checkable", "long_clickable")
        )
        if is_inter and x1 <= x <= x2 and y1 <= y <= y2:
            area = max(1, x2 - x1) * max(1, y2 - y1)
            hits.append((area, n))
    if not hits:
        return None
    hits.sort(key=lambda item: item[0])
    return hits[0][1]


def strip_cjk_core(raw: str) -> str:
    s = CURRENCY_RE.sub("", raw)
    s = PUNCT_CLEAN_RE.sub("", s).strip()
    changed = True
    while changed and len(s) > 2:
        changed = False
        for p in CJK_LEAD_INS:
            if s.startswith(p) and len(s) > len(p):
                s = s[len(p) :]
                changed = True
                break
    return s


def _is_navigation_label(raw: str) -> bool:
    if not raw:
        return False
    if len(raw) > 22 and not CURRENCY_RE.search(raw):
        return True
    if any(neg in raw for neg in CJK_NAV_NEGATIVES):
        return True
    words = [w for w in re.split(r"\W+", raw.lower()) if w]
    return any(w in EN_NAV_NEGATIVES for w in words)


def _matches_payment_label(raw: str) -> bool:
    if not raw:
        return False
    core = strip_cjk_core(raw)
    if len(core) <= 14 and any(core == c or core.startswith(c) or core.endswith(c) for c in CJK_PAYMENT_CORES):
        return True
    lower = raw.lower().strip()
    return len(lower.split()) <= 6 and any(
        lower == w or lower.startswith(f"{w} ") or lower.endswith(f" {w}") for w in EN_PAYMENT_WORDS
    )


def _is_generic_commit_label(raw: str) -> bool:
    if not raw:
        return False
    if strip_cjk_core(raw) in CJK_GENERIC_COMMITS:
        return True
    return raw.lower().strip() in EN_GENERIC_COMMITS


def _matches_destructive_label(raw: str) -> bool:
    if not raw:
        return False
    core = strip_cjk_core(raw)
    if len(core) <= 12 and any(core == c or core.startswith(c) or core.endswith(c) for c in CJK_DESTRUCTIVE_CORES):
        return True
    lower = raw.lower().strip()
    return len(lower.split()) <= 5 and any(lower == w or lower.startswith(f"{w} ") for w in EN_DESTRUCTIVE_WORDS)


def _matches_send_label(raw: str) -> bool:
    if not raw:
        return False
    if strip_cjk_core(raw) in CJK_SEND_CORES:
        return True
    return raw.lower().strip() in EN_SEND_WORDS


def _matches_res_tokens(res_lower: str, tokens: frozenset[str]) -> bool:
    if not res_lower:
        return False
    if any(skip in res_lower for skip in ("method", "history", "setting", "status")):
        return False
    parts = {p for p in re.split(r"[^a-z0-9]+", res_lower) if p}
    for tok in tokens:
        if "_" in tok and tok in res_lower:
            return True
        if tok in parts:
            return True
    return False


def _is_chat_input_row_send(target: UiNode, obs: ObservationEnvelope) -> bool:
    label = (target.text or target.desc or "").strip()
    is_send = label == "发送" or label.lower() == "send" or "send" in (target.res or "").lower()
    if not is_send or len(target.bounds) != 4:
        return False
    ty = (target.bounds[1] + target.bounds[3]) // 2
    has_editable_same_row = any(
        "editable" in n.flags and len(n.bounds) == 4 and abs(((n.bounds[1] + n.bounds[3]) // 2) - ty) <= 85
        for n in obs.nodes
    )
    return has_editable_same_row or (obs.pkg in CHAT_PACKAGES and ty >= 480)
