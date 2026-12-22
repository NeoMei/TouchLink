from __future__ import annotations

import asyncio
import contextvars
from contextlib import asynccontextmanager
from dataclasses import dataclass
import time
from typing import Any
from typing import Iterable
import uuid

from app.core.protocol import ObservationEnvelope, UiNode


# ==================== Per-Device Execution Mutex ====================


@dataclass
class _DeviceOwner:
    owner: str
    acquired_at: float
    hold_id: str = ""


_HELD_DEVICE_LOCKS: contextvars.ContextVar[dict[str, str] | None] = contextvars.ContextVar(
    "held_device_locks", default=None
)


class DeviceExecutionLock:
    """
    Prevents concurrent screen collisions on the same bound phone between
    Official WeChat CS Patrol tasks and External MCP / Channel real-device calls.
    Strictly non-reentrant and supports serialized per-device queuing via serial_hold.
    """

    def __init__(self) -> None:
        self._owners: dict[str, _DeviceOwner] = {}
        self._guard = asyncio.Lock()
        self._device_queues: dict[str, asyncio.Lock] = {}

    def current_owner(self, device_id: str) -> str:
        item = self._owners.get(device_id)
        return item.owner if item else ""

    def is_locked(self, device_id: str) -> bool:
        return bool(device_id and device_id in self._owners)

    async def try_acquire(self, device_id: str, owner: str) -> tuple[bool, str]:
        if not device_id:
            return True, ""

        async with self._guard:
            existing = self._owners.get(device_id)
            if existing is not None:
                return False, existing.owner
            self._owners[device_id] = _DeviceOwner(
                owner=owner,
                acquired_at=time.monotonic(),
                hold_id=uuid.uuid4().hex,
            )
            return True, ""

    async def release(self, device_id: str, owner: str) -> None:
        if not device_id:
            return
        async with self._guard:
            existing = self._owners.get(device_id)
            if existing is not None and existing.owner == owner:
                self._owners.pop(device_id, None)

    @asynccontextmanager
    async def hold(self, device_id: str, owner: str):
        ok, holder = await self.try_acquire(device_id, owner)
        if not ok:
            raise RuntimeError(f"DEVICE_BUSY:{holder}")
        held_prev = _HELD_DEVICE_LOCKS.get() or {}
        owner_rec = self._owners.get(device_id)
        hold_id = owner_rec.hold_id if owner_rec is not None else ""
        token = _HELD_DEVICE_LOCKS.set({**held_prev, device_id: hold_id})
        try:
            yield
        finally:
            _HELD_DEVICE_LOCKS.reset(token)
            await self.release(device_id, owner)

    @asynccontextmanager
    async def serial_hold(self, device_id: str, owner: str, wait_timeout_sec: float = 20.0):
        """
        Serializes operations targeting the same physical device using a per-device queue lock,
        then acquires the non-reentrant execution ownership slot.
        """
        if not device_id:
            yield
            return
        q_lock = self._device_queues.setdefault(device_id, asyncio.Lock())
        try:
            await asyncio.wait_for(q_lock.acquire(), timeout=max(0.1, wait_timeout_sec))
        except asyncio.TimeoutError as exc:
            holder = self.current_owner(device_id) or "other_operation"
            raise RuntimeError(f"DEVICE_BUSY:{holder}") from exc

        try:
            deadline = time.monotonic() + max(0.5, wait_timeout_sec)
            while True:
                ok, holder = await self.try_acquire(device_id, owner)
                if ok:
                    break
                if time.monotonic() >= deadline:
                    raise RuntimeError(f"DEVICE_BUSY:{holder}")
                await asyncio.sleep(0.05)
            held_prev = _HELD_DEVICE_LOCKS.get() or {}
            owner_rec = self._owners.get(device_id)
            hold_id = owner_rec.hold_id if owner_rec is not None else ""
            token = _HELD_DEVICE_LOCKS.set({**held_prev, device_id: hold_id})
            try:
                yield
            finally:
                _HELD_DEVICE_LOCKS.reset(token)
                await self.release(device_id, owner)
        finally:
            q_lock.release()

    @asynccontextmanager
    async def ensure_serial_hold(self, device_id: str, owner: str, wait_timeout_sec: float = 20.0):
        if not device_id:
            yield
            return
        held = _HELD_DEVICE_LOCKS.get() or {}
        held_id = held.get(device_id, "")
        owner_rec = self._owners.get(device_id)
        if held_id and owner_rec is not None and owner_rec.hold_id == held_id:
            yield
            return
        async with self.serial_hold(device_id, owner, wait_timeout_sec=wait_timeout_sec):
            yield


device_exec_lock = DeviceExecutionLock()


# ==================== Smart A11y UI Node Locator ====================


def unwrap_observation(payload: ObservationEnvelope | dict[str, Any] | None) -> ObservationEnvelope | dict[str, Any] | None:
    """Extracts the inner `observation` dict when Android RPC wraps it in `{ok, observation}`."""
    if payload is None or isinstance(payload, ObservationEnvelope):
        return payload
    if isinstance(payload, dict) and isinstance(payload.get("observation"), dict):
        return payload["observation"]
    return payload


def _iter_nodes(obs: ObservationEnvelope | dict[str, Any] | None) -> tuple[list[dict[str, Any]], int, int]:
    obs = unwrap_observation(obs)
    if obs is None:
        return [], 1080, 2400
    if isinstance(obs, ObservationEnvelope):
        sw = max(1, int(obs.screen_w or 1080))
        sh = max(1, int(obs.screen_h or 2400))
        out = [
            {
                "cls": n.cls,
                "res": n.res,
                "text": n.text,
                "desc": n.desc,
                "hint": n.hint,
                "bounds": list(n.bounds or []),
                "flags": list(n.flags or []),
            }
            for n in (obs.nodes or [])
        ]
        return out, sw, sh
    sw = max(1, int(obs.get("screen_w") or 1080))
    sh = max(1, int(obs.get("screen_h") or 2400))
    raw_nodes = obs.get("nodes") or []
    out = []
    for n in raw_nodes:
        if isinstance(n, UiNode):
            out.append(
                {
                    "cls": n.cls,
                    "res": n.res,
                    "text": n.text,
                    "desc": n.desc,
                    "hint": n.hint,
                    "bounds": list(n.bounds or []),
                    "flags": list(n.flags or []),
                }
            )
        elif isinstance(n, dict):
            out.append(n)
    return out, sw, sh


def _uses_raw_pixel_bounds(nodes: list[dict[str, Any]], sw: int, sh: int) -> bool:
    if sw <= 1000 and sh <= 1000:
        return False
    for n in nodes:
        b = n.get("bounds")
        if isinstance(b, (list, tuple)) and len(b) == 4:
            try:
                if int(b[2]) > 1000 or int(b[3]) > 1000:
                    return True
            except Exception:
                continue
    return False


def _node_norm_center(
    node: dict[str, Any],
    sw: int,
    sh: int,
    *,
    raw_pixels: bool | None = None,
) -> tuple[int, int] | None:
    b = node.get("bounds")
    if not isinstance(b, (list, tuple)) or len(b) != 4:
        return None
    try:
        l, t, r, bot = int(b[0]), int(b[1]), int(b[2]), int(b[3])
    except Exception:
        return None
    if r <= l or bot <= t:
        return None
    if raw_pixels is None:
        raw_pixels = (r > 1000 or bot > 1000) and (sw > 1000 or sh > 1000)
    if raw_pixels:
        cx = int(round(((l + r) / 2.0) * 1000.0 / sw))
        cy = int(round(((t + bot) / 2.0) * 1000.0 / sh))
    else:
        cx = (l + r) // 2
        cy = (t + bot) // 2
    return max(1, min(999, cx)), max(1, min(999, cy))


def _label(node: dict[str, Any]) -> str:
    parts = [str(node.get("text") or "").strip(), str(node.get("desc") or "").strip(), str(node.get("hint") or "").strip()]
    return " ".join(p for p in parts if p)


_WECHAT_HOME_PKG = "com.tencent.mm"
_RESOLVER_PKG_MARKERS = ("com.oplus.resolver", "com.android.intentresolver", "resolver", "multiapp", "dualapp")
_RESOLVER_ACTIVITY_MARKERS = ("multiappresolver", "oplusmultiappresolver", "resolveractivity", "chooseractivity", "multiapp", "dualapp")
_CHAT_PREVIEW_EXCLUDE_MARKERS = ("未读", ":", "：", "?", "？", "!", "！", "。", "，", ",")
_CHOOSER_PROMPT_LABELS = frozenset({"选择应用", "请选择要打开的应用", "选择要打开的应用", "选择双开应用", "应用分身", "打开方式"})
_CLONE_APP_LAUNCHER_SKIP_KEYWORDS = ("助手", "大师", "有术", "精灵", "管家")
_ME_TAB_STRONG_LABELS = frozenset({"我的二维码", "二维码名片"})
_ME_TAB_AUX_LABELS = frozenset({"设置", "服务", "收藏", "相册", "卡包", "表情", "状态", "拍一拍"})
_CONTACTS_DIRECTORY_LABELS = frozenset({"新的朋友", "仅聊天的朋友", "群聊", "标签", "公众号", "企业微信联系人"})
_DISCOVER_MENU_LABELS = frozenset({"朋友圈", "视频号", "扫一扫", "摇一摇", "看一看", "搜一搜", "附近", "游戏", "小程序"})


def _obs_pkg_and_activity(obs: ObservationEnvelope | dict[str, Any] | None) -> tuple[str, str]:
    unwrapped = unwrap_observation(obs)
    if unwrapped is None:
        return "", ""
    if isinstance(unwrapped, ObservationEnvelope):
        return (unwrapped.pkg or "").strip().lower(), (unwrapped.activity or "").strip().lower()
    pkg = str(unwrapped.get("pkg") or unwrapped.get("package") or "").strip().lower()
    act = str(unwrapped.get("activity") or "").strip().lower()
    return pkg, act


def _is_resolver_metadata(obs: ObservationEnvelope | dict[str, Any] | None) -> bool:
    pkg_l, act_l = _obs_pkg_and_activity(obs)
    if any(m in act_l for m in _RESOLVER_ACTIVITY_MARKERS):
        return True
    if any(m in pkg_l for m in _RESOLVER_PKG_MARKERS) and pkg_l != _WECHAT_HOME_PKG:
        return True
    return False


def _is_chat_detail_screen(nodes: list[dict[str, Any]]) -> bool:
    for n in nodes:
        cls_l = str(n.get("cls") or "").strip().lower()
        txt = str(n.get("text") or "").strip()
        if "edittext" in cls_l or txt in ("发送", "按住 说话"):
            return True
    return False


def _is_compact_chooser_label(lb: str) -> bool:
    clean = lb.strip()
    if not clean or len(clean) > 20:
        return False
    return not any(m in clean for m in _CHAT_PREVIEW_EXCLUDE_MARKERS)


def _looks_like_launcher_desktop(obs: ObservationEnvelope | dict[str, Any] | None) -> bool:
    if _is_resolver_metadata(obs):
        return False
    unwrapped = unwrap_observation(obs)
    src = str(unwrapped.get("wechat_window_source") or "").strip().lower() if isinstance(unwrapped, dict) else ""
    if src == "dual_app_chooser":
        return False
    pkg_l, act_l = _obs_pkg_and_activity(unwrapped)
    nodes, _, _ = _iter_nodes(unwrapped)
    if any(_label(n).strip() in _CHOOSER_PROMPT_LABELS for n in nodes):
        return False
    if "launcher" in act_l:
        return True
    if "launcher" in pkg_l and (not act_l or src == "non_wechat"):
        return True
    return False


def _is_clone_app_option_label(lb: str) -> bool:
    clean = lb.strip()
    if not clean or len(clean) > 16:
        return False
    if any(k in clean for k in _CLONE_APP_LAUNCHER_SKIP_KEYWORDS):
        return False
    return ("分身" in clean or "双开" in clean or "应用分身" in clean)


def is_system_dual_app_chooser(
    obs: ObservationEnvelope | dict[str, Any] | None,
    clone_slot: str = "primary",
) -> bool:
    """Detects OS app/dual-app chooser dialogs without relying on launcher shortcuts or chat previews."""
    unwrapped = unwrap_observation(obs)
    if isinstance(unwrapped, dict):
        src = str(unwrapped.get("wechat_window_source") or "").strip().lower()
        if src == "dual_app_chooser":
            return True
    if _is_resolver_metadata(unwrapped):
        return True
    if _looks_like_launcher_desktop(unwrapped):
        return False
    if find_dual_app_choice(unwrapped, clone_slot=clone_slot) is not None:
        return True
    pkg_l, _ = _obs_pkg_and_activity(unwrapped)
    if pkg_l != _WECHAT_HOME_PKG:
        nodes, _, _ = _iter_nodes(unwrapped)
        if 1 <= len(nodes) <= 10:
            for n in nodes:
                lb = _label(n).strip()
                if lb in _CHOOSER_PROMPT_LABELS:
                    return True
    return False


def find_dual_app_choice(
    obs: ObservationEnvelope | dict[str, Any] | None,
    clone_slot: str = "primary",
) -> tuple[int, int] | None:
    """Detects Android dual-app picker (ColorOS/MIUI/HarmonyOS) and returns normalized tap coords."""
    if _looks_like_launcher_desktop(obs):
        return None
    pkg_l, _ = _obs_pkg_and_activity(obs)
    is_resolver = _is_resolver_metadata(obs)
    nodes, sw, sh = _iter_nodes(obs)
    if not is_resolver and pkg_l == _WECHAT_HOME_PKG:
        if is_wechat_home_list(obs) or _is_chat_detail_screen(nodes):
            return None

    raw_px = _uses_raw_pixel_bounds(nodes, sw, sh)
    option_nodes: list[tuple[dict[str, Any], str]] = []
    for n in nodes:
        lb = _label(n)
        if _is_compact_chooser_label(lb):
            option_nodes.append((n, lb))

    has_wechat = any("微信" in lb and "分身" not in lb and "双开" not in lb and len(lb) <= 12 for _, lb in option_nodes)
    has_clone = any(_is_clone_app_option_label(lb) for _, lb in option_nodes)
    if not (has_wechat and has_clone):
        return None

    for n, lb in option_nodes:
        c = _node_norm_center(n, sw, sh, raw_pixels=raw_px)
        if c is None:
            continue
        if clone_slot == "clone" and _is_clone_app_option_label(lb):
            return c
        if clone_slot != "clone" and "微信" in lb and "分身" not in lb and "双开" not in lb and len(lb) <= 12 and c[1] > 400:
            return c

    return (680, 820) if clone_slot == "clone" else (320, 820)


def find_back_button(obs: ObservationEnvelope | dict[str, Any] | None) -> tuple[int, int] | None:
    nodes, sw, sh = _iter_nodes(obs)
    raw_px = _uses_raw_pixel_bounds(nodes, sw, sh)
    for n in nodes:
        lb = _label(n)
        if any(k in lb for k in ("返回", "Navigate up", "Back")):
            c = _node_norm_center(n, sw, sh, raw_pixels=raw_px)
            if c is not None and c[0] < 220 and c[1] < 150:
                return c
    return None


def find_wechat_home_tab(obs: ObservationEnvelope | dict[str, Any] | None) -> tuple[int, int] | None:
    nodes, sw, sh = _iter_nodes(obs)
    raw_px = _uses_raw_pixel_bounds(nodes, sw, sh)
    for n in nodes:
        txt = str(n.get("text") or "").strip()
        desc = str(n.get("desc") or "").strip()
        if txt == "微信" or desc.startswith("微信"):
            c = _node_norm_center(n, sw, sh, raw_pixels=raw_px)
            if c is not None and c[1] > 880 and c[0] < 300:
                return c
    return None


def find_search_button(obs: ObservationEnvelope | dict[str, Any] | None) -> tuple[int, int]:
    nodes, sw, sh = _iter_nodes(obs)
    raw_px = _uses_raw_pixel_bounds(nodes, sw, sh)
    for n in nodes:
        lb = _label(n)
        if lb in ("搜索", "Search") or ("搜索" in lb and "搜索框" not in lb):
            c = _node_norm_center(n, sw, sh, raw_pixels=raw_px)
            if c is not None and c[1] < 160:
                return c
    return (820, 74)


def find_search_input(obs: ObservationEnvelope | dict[str, Any] | None) -> tuple[int, int]:
    nodes, sw, sh = _iter_nodes(obs)
    raw_px = _uses_raw_pixel_bounds(nodes, sw, sh)
    for n in nodes:
        cls = str(n.get("cls") or "")
        lb = _label(n)
        if "EditText" in cls or "搜索" in lb:
            c = _node_norm_center(n, sw, sh, raw_pixels=raw_px)
            if c is not None and c[1] < 180:
                return c
    return (450, 76)


def find_search_result_matches(
    obs: ObservationEnvelope | dict[str, Any] | None,
    customer_name: str,
) -> dict[str, Any]:
    """
    Finds all matching contact/group rows in WeChat search results (avoiding search bar and headers),
    so callers can detect ambiguous / duplicate-name contacts safely.
    Returns {"match": (x, y, label) | None, "ambiguous": bool, "candidates": list[str]}.
    """
    nodes, sw, sh = _iter_nodes(obs)
    raw_px = _uses_raw_pixel_bounds(nodes, sw, sh)
    target = (customer_name or "").strip().lower()
    if not target:
        return {"match": None, "ambiguous": False, "candidates": []}

    exact_matches: list[tuple[int, int, str]] = []
    partial_matches: list[tuple[int, int, str]] = []
    for n in nodes:
        cls = str(n.get("cls") or "")
        if "EditText" in cls:
            continue
        txt = str(n.get("text") or "").strip()
        if not txt:
            continue
        c = _node_norm_center(n, sw, sh, raw_pixels=raw_px)
        if c is None or c[1] < 140 or c[1] > 860:
            continue
        low = txt.lower()
        if low == target:
            exact_matches.append((c[0], c[1], txt))
        elif target in low or low in target:
            partial_matches.append((c[0], c[1], txt))

    if len(exact_matches) == 1:
        return {"match": exact_matches[0], "ambiguous": False, "candidates": [exact_matches[0][2]]}
    if len(exact_matches) > 1:
        return {
            "match": None,
            "ambiguous": True,
            "candidates": [m[2] for m in exact_matches],
        }
    if len(partial_matches) == 1:
        return {"match": partial_matches[0], "ambiguous": False, "candidates": [partial_matches[0][2]]}
    if len(partial_matches) > 1:
        return {
            "match": None,
            "ambiguous": True,
            "candidates": [m[2] for m in partial_matches],
        }
    return {"match": None, "ambiguous": False, "candidates": []}


def find_search_result_row(
    obs: ObservationEnvelope | dict[str, Any] | None,
    customer_name: str,
) -> tuple[int, int, str] | None:
    """
    Finds the unambiguous matching contact/group row in WeChat search results.
    Returns (nx, ny, matched_label) or None if missing or ambiguous.
    """
    res = find_search_result_matches(obs, customer_name)
    return res["match"]


def find_search_result_by_wechat_id(
    obs: ObservationEnvelope | dict[str, Any] | None,
    expected_wechat_id: str,
    expected_display_name: str = "",
) -> dict[str, Any]:
    import re

    nodes, sw, sh = _iter_nodes(obs)
    raw_px = _uses_raw_pixel_bounds(nodes, sw, sh)
    target_id = (expected_wechat_id or "").strip()
    if not target_id:
        return {"match": None, "ambiguous": False, "mismatch_id": "", "candidates": []}

    id_re = re.compile(r"^(?:微信号|WeChat\s*ID)\s*[:：]\s*([A-Za-z0-9_-]+)$", re.IGNORECASE)
    matched_rows: list[tuple[int, int, str]] = []
    mismatch_ids: list[str] = []

    for n in nodes:
        cls = str(n.get("cls") or "")
        if "EditText" in cls:
            continue
        txt = str(n.get("text") or "").strip() or str(n.get("desc") or "").strip()
        if not txt:
            continue
        c = _node_norm_center(n, sw, sh, raw_pixels=raw_px)
        if c is None or c[1] < 140 or c[1] > 860:
            continue
        m = id_re.match(txt)
        if not m:
            continue
        obs_id = m.group(1).strip()
        if obs_id == target_id:
            row_title = ""
            best_dy = 9999
            for cand in nodes:
                if "EditText" in str(cand.get("cls") or ""):
                    continue
                ct = str(cand.get("text") or "").strip()
                if not ct or id_re.match(ct) or ct in ("联系人", "最常使用", "聊天记录", "通讯录"):
                    continue
                cc = _node_norm_center(cand, sw, sh, raw_pixels=raw_px)
                if cc is None or cc[1] < 140 or cc[1] > 860:
                    continue
                dy = abs(cc[1] - c[1])
                if dy <= 95 and dy < best_dy:
                    best_dy = dy
                    row_title = ct
            matched_rows.append((c[0], c[1], row_title or expected_display_name.strip() or target_id))
        else:
            mismatch_ids.append(obs_id)

    if len(matched_rows) == 1:
        row = matched_rows[0]
        if expected_display_name.strip() and row[2] and row[2].strip().lower() != expected_display_name.strip().lower():
            return {"match": None, "ambiguous": False, "mismatch_id": target_id, "title_mismatch": row[2], "candidates": [row[2]]}
        return {"match": row, "ambiguous": False, "mismatch_id": "", "candidates": [row[2]]}
    if len(matched_rows) > 1:
        return {"match": None, "ambiguous": True, "mismatch_id": "", "candidates": [m[2] for m in matched_rows]}
    return {
        "match": None,
        "ambiguous": False,
        "mismatch_id": mismatch_ids[0] if mismatch_ids else "",
        "candidates": [],
    }


def verify_chat_title(
    obs: ObservationEnvelope | dict[str, Any] | None,
    expected_customer: str,
    *,
    exact_only: bool = False,
) -> tuple[bool, str]:
    """
    Checks top bar title text to confirm we opened the intended customer's chat window.
    Returns (verified, detected_title). Missing top-bar title returns (False, "") so callers
    never send blindly into an unverified chat window.
    """
    nodes, sw, sh = _iter_nodes(obs)
    raw_px = _uses_raw_pixel_bounds(nodes, sw, sh)
    expected = (expected_customer or "").strip().lower()
    top_texts: list[str] = []
    for n in nodes:
        txt = str(n.get("text") or "").strip()
        if not txt or txt in ("返回", "更多功能按钮", "聊天信息"):
            continue
        c = _node_norm_center(n, sw, sh, raw_pixels=raw_px)
        if c is not None and c[1] < 145 and 100 <= c[0] <= 860:
            top_texts.append(txt)

    if not top_texts:
        return False, ""

    import re

    for t in top_texts:
        cleaned = re.sub(r"\(\d+\)$", "", t).strip().lower()
        if exact_only:
            if expected and expected == cleaned:
                return True, t
        elif expected and (expected == cleaned or expected in cleaned or cleaned in expected):
            return True, t
    return False, top_texts[0]


def _is_send_button_cls(cls: str) -> bool:
    return "button" in (cls or "").strip().lower()


def find_chat_input_and_send(
    obs: ObservationEnvelope | dict[str, Any] | None,
) -> tuple[tuple[int, int], tuple[int, int]]:
    """Returns ((input_x, input_y), (send_x, send_y)) in 0..1000 normalized coordinates."""
    nodes, sw, sh = _iter_nodes(obs)
    raw_px = _uses_raw_pixel_bounds(nodes, sw, sh)
    input_pos: tuple[int, int] | None = None
    send_pos: tuple[int, int] | None = None

    for n in nodes:
        cls = str(n.get("cls") or "")
        txt = str(n.get("text") or "").strip()
        desc = str(n.get("desc") or "").strip()
        c = _node_norm_center(n, sw, sh, raw_pixels=raw_px)
        if c is None:
            continue
        if "EditText" in cls and c[1] >= 500:
            input_pos = c
        if _is_send_button_cls(cls) and (txt in ("发送", "Send") or desc in ("发送", "Send")) and c[1] >= 480 and c[0] >= 750:
            send_pos = c

    return (input_pos or (420, 948)), (send_pos or (935, 948))


def inspect_chat_input_state(
    obs: ObservationEnvelope | dict[str, Any] | None,
) -> dict[str, Any]:
    inner = unwrap_observation(obs)
    nodes, sw, sh = _iter_nodes(inner)
    raw_px = _uses_raw_pixel_bounds(nodes, sw, sh)
    input_candidates: list[dict[str, Any]] = []
    send_candidates: list[tuple[int, int]] = []

    for n in nodes:
        cls = str(n.get("cls") or "")
        flags = {str(f).strip().lower() for f in (n.get("flags") or [])}
        raw_txt = str(n.get("text") or "")
        label_txt = raw_txt.strip()
        desc = str(n.get("desc") or "").strip()
        c = _node_norm_center(n, sw, sh, raw_pixels=raw_px)
        if c is None:
            continue
        if ("EditText" in cls or "editable" in flags) and c[1] >= 500:
            is_hint = not raw_txt or "showing_hint" in flags
            effective_text = "" if is_hint else raw_txt
            b = n.get("bounds")
            nt, nb = (
                (int(round(int(b[1]) * 1000.0 / sh)), int(round(int(b[3]) * 1000.0 / sh)))
                if raw_px
                else (int(b[1]), int(b[3]))
            )
            input_candidates.append(
                {
                    "pos": c,
                    "top": nt,
                    "bot": nb,
                    "effective_text": effective_text,
                    "has_draft": bool(effective_text),
                    "disabled": "disabled" in flags,
                }
            )
        if _is_send_button_cls(cls) and (label_txt in ("发送", "Send") or desc in ("发送", "Send")) and c[1] >= 480 and c[0] >= 750 and "disabled" not in flags:
            send_candidates.append(c)

    single_input = input_candidates[0] if len(input_candidates) == 1 and not input_candidates[0]["disabled"] else None
    if single_input is not None:
        send_candidates = [
            sc
            for sc in send_candidates
            if sc[0] > single_input["pos"][0] and (single_input["top"] - 40) <= sc[1] <= (single_input["bot"] + 40)
        ]
    return {
        "input_count": len(input_candidates),
        "input_pos": single_input["pos"] if single_input is not None else None,
        "has_draft": any(item["has_draft"] for item in input_candidates),
        "input_text": single_input["effective_text"] if single_input is not None else "",
        "send_count": len(send_candidates),
        "send_pos": send_candidates[0] if len(send_candidates) == 1 else None,
    }


def has_unsent_chat_draft(obs: ObservationEnvelope | dict[str, Any] | None) -> bool:
    return bool(inspect_chat_input_state(obs)["has_draft"])


def verify_message_displayed_in_chat(
    obs: ObservationEnvelope | dict[str, Any] | None,
    reply_text: str,
) -> tuple[str, str]:
    """
    Post-send UI verification on the chat screen observation.
    Returns (verdict, detail) where verdict is one of:
      - 'ui_displayed': reply text (or snippet) appears in the message bubble area outside EditText
      - 'failed': reply text is still stuck inside the EditText input box (not sent)
      - 'unknown': UI tree empty or inconclusive; caller must NOT treat as delivered or blindly retry
    """
    inner = unwrap_observation(obs)
    nodes, sw, sh = _iter_nodes(inner)
    if not nodes:
        return "unknown", "发送后未获取到有效界面节点，无法确认是否已上屏"

    raw_px = _uses_raw_pixel_bounds(nodes, sw, sh)
    target = " ".join((reply_text or "").strip().split())
    if not target:
        return "unknown", "回复内容为空"

    snippet = target[: min(len(target), 16)]
    still_in_input = False
    bubble_matched = False
    for n in nodes:
        cls = str(n.get("cls") or "")
        txt = " ".join(str(n.get("text") or "").strip().split())
        if not txt:
            continue
        c = _node_norm_center(n, sw, sh, raw_pixels=raw_px)
        if "EditText" in cls and c is not None and c[1] >= 500:
            if target == txt or (len(snippet) >= 4 and snippet in txt):
                still_in_input = True
            continue
        if not _is_send_button_cls(cls) and c is not None and 130 <= c[1] <= 900:
            if target in txt or (len(snippet) >= 4 and snippet in txt):
                bubble_matched = True

    if bubble_matched and not still_in_input:
        return "ui_displayed", "聊天界面气泡已显示发送内容（未确认对方终端送达回执）"
    if still_in_input and not bubble_matched:
        return "failed", "发送点击后文本仍停留在输入框中，消息未发出"
    if isinstance(inner, dict):
        ui_diff = inner.get("ui_diff")
        if isinstance(ui_diff, dict) and isinstance(ui_diff.get("added"), list):
            for added in ui_diff["added"]:
                norm_added = " ".join(str(added or "").strip().split())
                if norm_added and (target in norm_added or (len(snippet) >= 4 and snippet in norm_added)):
                    if not still_in_input:
                        return "ui_displayed", "界面增量变更已确认消息气泡上屏"
    return "unknown", "界面树未明确呈现已发送消息气泡，结果未知（禁止盲目重发）"


def is_wechat_home_list(obs: ObservationEnvelope | dict[str, Any] | None) -> bool:
    """Heuristic check for whether the current screen is WeChat's main chat list tab."""
    nodes, sw, sh = _iter_nodes(obs)
    raw_px = _uses_raw_pixel_bounds(nodes, sw, sh)
    has_bottom_nav = False
    has_contacts = False
    has_unread_signal = False
    has_search_header = False
    body_labels: set[str] = set()
    has_me_wxid = False

    for n in nodes:
        txt = str(n.get("text") or "").strip()
        desc = str(n.get("desc") or "").strip()
        full_lb = _label(n)
        if "未读" in full_lb:
            has_unread_signal = True
        c = _node_norm_center(n, sw, sh, raw_pixels=raw_px)
        if c is not None and c[1] >= 860:
            if txt == "微信":
                has_bottom_nav = True
            if txt in ("通讯录", "发现", "我"):
                has_contacts = True
                flags_l = {str(f).strip().lower() for f in (n.get("flags") or [])}
                if n.get("selected") is True or "selected" in flags_l:
                    return False
            continue
        if c is not None and c[1] < 160:
            if txt in ("通讯录", "发现", "我"):
                return False
            if txt == "搜索" or desc == "搜索":
                has_search_header = True
        if "未读" in full_lb:
            continue
        for candidate in (txt, desc):
            if candidate:
                body_labels.add(candidate)
                if candidate.startswith("微信号:") or candidate.startswith("微信号："):
                    has_me_wxid = True

    if not (has_bottom_nav and has_contacts):
        return False

    # Require structural multi-item / explicit tab evidence rather than single row previews ("微信支付", "朋友圈"+"小程序")
    has_me_strong = bool(body_labels & _ME_TAB_STRONG_LABELS)
    me_aux_count = len(body_labels & _ME_TAB_AUX_LABELS)
    if (has_me_strong and ("设置" in body_labels or has_me_wxid or me_aux_count >= 2)) or (
        has_me_wxid and me_aux_count >= 1
    ):
        return False
    if not has_unread_signal and not has_search_header and "设置" in body_labels and me_aux_count >= 2:
        return False

    if len(body_labels & _CONTACTS_DIRECTORY_LABELS) >= 2:
        return False

    if len(body_labels & _DISCOVER_MENU_LABELS) >= 3:
        return False

    return True


def find_unread_candidates_from_a11y(
    obs: ObservationEnvelope | dict[str, Any] | None,
    ignore_names: Iterable[str] = (),
) -> list[dict[str, Any]]:
    """
    Lightweight fallback extractor using a11y nodes when VLM is unavailable (e.g. unit tests or offline).
    Detects rows whose text/desc mentions '未读' or numeric badge near a contact name.
    """
    nodes, sw, sh = _iter_nodes(obs)
    raw_px = _uses_raw_pixel_bounds(nodes, sw, sh)
    ignore_set = {s.strip() for s in ignore_names if s.strip()}
    out: list[dict[str, Any]] = []
    for n in nodes:
        lb = _label(n)
        if not lb or "未读" not in lb:
            continue
        c = _node_norm_center(n, sw, sh, raw_pixels=raw_px)
        if c is None or c[1] < 120 or c[1] > 880:
            continue
        name = lb.split("未读")[0].strip(" ,，:：[]【】") or "微信客户"
        if name in ignore_set:
            continue
        out.append({"customer": name, "preview": lb, "x": c[0], "y": c[1], "is_group": False})
    return out
