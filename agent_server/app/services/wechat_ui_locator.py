from __future__ import annotations

import asyncio
from contextlib import asynccontextmanager
from dataclasses import dataclass
from typing import Any, Iterable

from app.core.protocol import ObservationEnvelope, UiNode


# ==================== Per-Device Execution Mutex ====================


@dataclass
class _DeviceOwner:
    owner: str
    acquired_at: float


class DeviceExecutionLock:
    """
    Prevents concurrent screen collisions on the same bound phone between
    Official WeChat CS Patrol tasks and External MCP real-device tool calls.
    """

    def __init__(self) -> None:
        self._owners: dict[str, _DeviceOwner] = {}
        self._guard = asyncio.Lock()

    def current_owner(self, device_id: str) -> str:
        item = self._owners.get(device_id)
        return item.owner if item else ""

    def is_locked(self, device_id: str) -> bool:
        return bool(device_id and device_id in self._owners)

    async def try_acquire(self, device_id: str, owner: str) -> tuple[bool, str]:
        if not device_id:
            return True, ""
        import time

        async with self._guard:
            existing = self._owners.get(device_id)
            if existing is not None and existing.owner != owner:
                return False, existing.owner
            self._owners[device_id] = _DeviceOwner(owner=owner, acquired_at=time.monotonic())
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
        try:
            yield
        finally:
            await self.release(device_id, owner)


device_exec_lock = DeviceExecutionLock()


# ==================== Smart A11y UI Node Locator ====================


def _iter_nodes(obs: ObservationEnvelope | dict[str, Any] | None) -> tuple[list[dict[str, Any]], int, int]:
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


def _node_norm_center(node: dict[str, Any], sw: int, sh: int) -> tuple[int, int] | None:
    b = node.get("bounds")
    if not isinstance(b, (list, tuple)) or len(b) != 4:
        return None
    try:
        l, t, r, bot = int(b[0]), int(b[1]), int(b[2]), int(b[3])
    except Exception:
        return None
    if r <= l or bot <= t:
        return None
    # Detect whether bounds are already normalized 0..1000 or raw pixels
    if max(r, bot) <= 1000 and sw >= 1000 and sh >= 1200 and r <= 1000 and bot <= 1000 and sw > 1000:
        # Could be pixel coordinates on top half; always normalize against screen_w / screen_h
        pass
    cx = int(round(((l + r) / 2.0) * 1000.0 / sw))
    cy = int(round(((t + bot) / 2.0) * 1000.0 / sh))
    return max(1, min(999, cx)), max(1, min(999, cy))


def _label(node: dict[str, Any]) -> str:
    parts = [str(node.get("text") or "").strip(), str(node.get("desc") or "").strip(), str(node.get("hint") or "").strip()]
    return " ".join(p for p in parts if p)


def find_dual_app_choice(
    obs: ObservationEnvelope | dict[str, Any] | None,
    clone_slot: str = "primary",
) -> tuple[int, int] | None:
    """Detects Android dual-app picker (ColorOS/MIUI/HarmonyOS) and returns normalized tap coords."""
    nodes, sw, sh = _iter_nodes(obs)
    labels = [_label(n) for n in nodes]
    has_wechat = any("微信" in lb for lb in labels)
    has_clone = any(("分身" in lb or "双开" in lb or "应用分身" in lb) for lb in labels)
    if not (has_wechat and has_clone):
        return None

    for n in nodes:
        lb = _label(n)
        if not lb:
            continue
        c = _node_norm_center(n, sw, sh)
        if c is None:
            continue
        if clone_slot == "clone" and ("分身" in lb or "双开" in lb):
            return c
        if clone_slot != "clone" and "微信" in lb and "分身" not in lb and "双开" not in lb and c[1] > 400:
            return c

    return (680, 820) if clone_slot == "clone" else (320, 820)


def find_back_button(obs: ObservationEnvelope | dict[str, Any] | None) -> tuple[int, int] | None:
    nodes, sw, sh = _iter_nodes(obs)
    for n in nodes:
        lb = _label(n)
        if any(k in lb for k in ("返回", "Navigate up", "Back")):
            c = _node_norm_center(n, sw, sh)
            if c is not None and c[0] < 220 and c[1] < 150:
                return c
    return None


def find_wechat_home_tab(obs: ObservationEnvelope | dict[str, Any] | None) -> tuple[int, int] | None:
    nodes, sw, sh = _iter_nodes(obs)
    for n in nodes:
        txt = str(n.get("text") or "").strip()
        desc = str(n.get("desc") or "").strip()
        if txt == "微信" or desc.startswith("微信"):
            c = _node_norm_center(n, sw, sh)
            if c is not None and c[1] > 880 and c[0] < 300:
                return c
    return None


def find_search_button(obs: ObservationEnvelope | dict[str, Any] | None) -> tuple[int, int]:
    nodes, sw, sh = _iter_nodes(obs)
    for n in nodes:
        lb = _label(n)
        if lb in ("搜索", "Search") or ("搜索" in lb and "搜索框" not in lb):
            c = _node_norm_center(n, sw, sh)
            if c is not None and c[1] < 160:
                return c
    return (820, 74)


def find_search_input(obs: ObservationEnvelope | dict[str, Any] | None) -> tuple[int, int]:
    nodes, sw, sh = _iter_nodes(obs)
    for n in nodes:
        cls = str(n.get("cls") or "")
        lb = _label(n)
        if "EditText" in cls or "搜索" in lb:
            c = _node_norm_center(n, sw, sh)
            if c is not None and c[1] < 180:
                return c
    return (450, 76)


def find_search_result_row(
    obs: ObservationEnvelope | dict[str, Any] | None,
    customer_name: str,
) -> tuple[int, int, str] | None:
    """
    Finds the best matching contact/group row in WeChat search results (avoiding search bar and headers).
    Returns (nx, ny, matched_label) or None if no node text matches.
    """
    nodes, sw, sh = _iter_nodes(obs)
    target = (customer_name or "").strip().lower()
    if not target:
        return None

    exact_match: tuple[int, int, str] | None = None
    partial_match: tuple[int, int, str] | None = None
    for n in nodes:
        cls = str(n.get("cls") or "")
        if "EditText" in cls:
            continue
        txt = str(n.get("text") or "").strip()
        if not txt:
            continue
        c = _node_norm_center(n, sw, sh)
        if c is None or c[1] < 140 or c[1] > 860:
            continue
        low = txt.lower()
        if low == target:
            exact_match = (c[0], c[1], txt)
            break
        if (target in low or low in target) and partial_match is None:
            partial_match = (c[0], c[1], txt)
    return exact_match or partial_match


def verify_chat_title(
    obs: ObservationEnvelope | dict[str, Any] | None,
    expected_customer: str,
) -> tuple[bool, str]:
    """
    Checks top bar title text to confirm we opened the intended customer's chat window.
    Returns (verified, detected_title). If a11y tree has no top-bar text at all, returns (True, "").
    """
    nodes, sw, sh = _iter_nodes(obs)
    expected = (expected_customer or "").strip().lower()
    top_texts: list[str] = []
    for n in nodes:
        txt = str(n.get("text") or "").strip()
        if not txt or txt in ("返回", "更多功能按钮", "聊天信息"):
            continue
        c = _node_norm_center(n, sw, sh)
        if c is not None and c[1] < 145 and 100 <= c[0] <= 860:
            top_texts.append(txt)

    if not top_texts:
        return True, ""

    # Compare against all top bar title texts (strip group member count like "(12)")
    import re

    for t in top_texts:
        cleaned = re.sub(r"\(\d+\)$", "", t).strip().lower()
        if expected and (expected == cleaned or expected in cleaned or cleaned in expected):
            return True, t
    return False, top_texts[0]


def find_chat_input_and_send(
    obs: ObservationEnvelope | dict[str, Any] | None,
) -> tuple[tuple[int, int], tuple[int, int]]:
    """Returns ((input_x, input_y), (send_x, send_y)) in 0..1000 normalized coordinates."""
    nodes, sw, sh = _iter_nodes(obs)
    input_pos: tuple[int, int] | None = None
    send_pos: tuple[int, int] | None = None

    for n in nodes:
        cls = str(n.get("cls") or "")
        txt = str(n.get("text") or "").strip()
        desc = str(n.get("desc") or "").strip()
        c = _node_norm_center(n, sw, sh)
        if c is None:
            continue
        if "EditText" in cls and c[1] >= 500:
            input_pos = c
        if (txt in ("发送", "Send") or desc in ("发送", "Send")) and c[1] >= 480 and c[0] >= 750:
            send_pos = c

    return (input_pos or (420, 948)), (send_pos or (935, 948))


def is_wechat_home_list(obs: ObservationEnvelope | dict[str, Any] | None) -> bool:
    """Heuristic check for whether the current screen is WeChat's main chat list tab."""
    nodes, sw, sh = _iter_nodes(obs)
    has_bottom_nav = False
    has_contacts = False
    for n in nodes:
        txt = str(n.get("text") or "").strip()
        c = _node_norm_center(n, sw, sh)
        if c is None or c[1] < 860:
            continue
        if txt == "微信":
            has_bottom_nav = True
        if txt in ("通讯录", "发现", "我"):
            has_contacts = True
    return has_bottom_nav and has_contacts


def find_unread_candidates_from_a11y(
    obs: ObservationEnvelope | dict[str, Any] | None,
    ignore_names: Iterable[str] = (),
) -> list[dict[str, Any]]:
    """
    Lightweight fallback extractor using a11y nodes when VLM is unavailable (e.g. unit tests or offline).
    Detects rows whose text/desc mentions '未读' or numeric badge near a contact name.
    """
    nodes, sw, sh = _iter_nodes(obs)
    ignore_set = {s.strip() for s in ignore_names if s.strip()}
    out: list[dict[str, Any]] = []
    for n in nodes:
        lb = _label(n)
        if not lb or "未读" not in lb:
            continue
        c = _node_norm_center(n, sw, sh)
        if c is None or c[1] < 120 or c[1] > 880:
            continue
        name = lb.split("未读")[0].strip(" ,，:：[]【】") or "微信客户"
        if name in ignore_set:
            continue
        out.append({"customer": name, "preview": lb, "x": c[0], "y": c[1], "is_group": False})
    return out
