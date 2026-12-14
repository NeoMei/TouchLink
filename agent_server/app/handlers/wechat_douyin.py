from __future__ import annotations

import re
from typing import Any

from app.core.protocol import ObservationEnvelope, RpcExecutionResult, UiNode
from app.handlers.base import AppGroupConfig, BaseAppGroupHandler, HandlerDecision, TaskRuntimeContext


TIME_PATTERNS = re.compile(
    r"^(\d{1,2}:\d{2}|昨天|前天|刚刚|\d+分钟前|\d+小时前|星期[一二三四五六日天]|周[一二三四五六日天]|\d{1,2}月\d{1,2}日|\d{4}/\d{1,2}/\d{1,2})$"
)
UNREAD_NUM_RE = re.compile(r"^(\d{1,3}\+?)$")
UNREAD_DESC_RE = re.compile(r"(\d+)\s*条?(?:未读|新消息)")


def _group_nodes_into_rows(
    nodes: list[UiNode],
    y_min: int = 115,
    y_max: int = 895,
    row_band: int = 58,
) -> list[list[UiNode]]:
    """Groups compact UI tree nodes into visual horizontal list rows (0..1000 coords)."""
    filtered: list[tuple[int, int, UiNode]] = []
    for n in nodes:
        if len(n.bounds) != 4:
            continue
        x1, y1, x2, y2 = n.bounds
        cy = (y1 + y2) // 2
        if cy < y_min or cy > y_max:
            continue
        if not n.text.strip() and not n.desc.strip():
            continue
        # Skip huge full-screen wrapper containers
        if (y2 - y1) > 220:
            continue
        filtered.append((cy, x1, n))

    filtered.sort(key=lambda item: (item[0], item[1]))
    rows: list[list[tuple[int, int, UiNode]]] = []
    for item in filtered:
        cy = item[0]
        if not rows or abs(cy - rows[-1][0][0]) > row_band:
            rows.append([item])
        else:
            rows[-1].append(item)

    return [[n for _, _, n in sorted(r, key=lambda x: (x[0], x[1]))] for r in rows]


def _extract_unread_count(row: list[UiNode]) -> int:
    for n in row:
        t = n.text.strip()
        d = n.desc.strip()
        m_desc = UNREAD_DESC_RE.search(d) or UNREAD_DESC_RE.search(t)
        if m_desc:
            return int(m_desc.group(1))
        if "未读" in d or "未读" in t:
            return 1
        # Small badge pill on the left/right side of avatar/row
        if UNREAD_NUM_RE.match(t) and len(n.bounds) == 4:
            w = n.bounds[2] - n.bounds[0]
            h = n.bounds[3] - n.bounds[1]
            if w <= 110 and h <= 70:
                return int(t.rstrip("+"))
    return 0


def parse_chat_list_messages(
    obs: ObservationEnvelope,
    platform: str,
    only_unread: bool = True,
    max_items: int = 15,
    ignore_titles: set[str] | None = None,
) -> list[dict[str, Any]]:
    """
    Generic, resilient parser for WeChat & Douyin chat/message list UI trees.
    Works with both resource-ID-free accessibility trees and standard Chinese UI layouts.
    """
    ignore = ignore_titles or set()
    rows = _group_nodes_into_rows(obs.nodes)
    results: list[dict[str, Any]] = []

    for row in rows:
        unread = _extract_unread_count(row)
        if only_unread and unread <= 0:
            continue

        time_label = ""
        text_candidates: list[tuple[int, int, str, UiNode]] = []
        for n in row:
            t = n.text.strip()
            if not t:
                continue
            if UNREAD_NUM_RE.match(t) and len(n.bounds) == 4 and (n.bounds[2] - n.bounds[0]) <= 110:
                continue
            if TIME_PATTERNS.match(t) and not time_label:
                time_label = t
                continue
            y1 = n.bounds[1] if len(n.bounds) == 4 else 500
            x1 = n.bounds[0] if len(n.bounds) == 4 else 0
            text_candidates.append((y1, x1, t, n))

        if not text_candidates:
            continue

        text_candidates.sort(key=lambda c: (c[0], c[1]))
        conversation = text_candidates[0][2]
        if conversation in ignore:
            continue

        preview_parts = [c[2] for c in text_candidates[1:] if c[2] != conversation]
        preview = " ".join(preview_parts).strip()
        if not preview:
            # Fallback to contentDescription if preview is embedded in desc
            descs = [n.desc.strip() for n in row if n.desc.strip() and n.desc.strip() != conversation]
            preview = descs[0] if descs else "(有新消息/红点提醒)"

        cx, cy = text_candidates[0][3].center
        results.append(
            {
                "platform": platform,
                "conversation": conversation,
                "sender": conversation,
                "content": preview,
                "unread_count": max(1, unread) if only_unread else unread,
                "msg_time_label": time_label,
                "tap_x": cx,
                "tap_y": cy,
            }
        )
        if len(results) >= max_items:
            break

    return results


def parse_chat_detail_messages(
    obs: ObservationEnvelope,
    platform: str,
    conversation: str,
    max_messages: int = 5,
) -> list[dict[str, Any]]:
    """Extracts the latest text bubbles from inside an opened WeChat/Douyin chat screen."""
    bubbles: list[tuple[int, str]] = []
    skip_words = {"发送", "按住 说话", "语音", "表情", "更多功能按钮", "返回", conversation}
    for n in obs.nodes:
        if len(n.bounds) != 4:
            continue
        x1, y1, x2, y2 = n.bounds
        if y1 < 120 or y2 > 870:
            continue
        if "editable" in n.flags:
            continue
        t = n.text.strip()
        if not t or t in skip_words or TIME_PATTERNS.match(t):
            continue
        bubbles.append((y1, t))

    bubbles.sort(key=lambda b: b[0])
    recent = bubbles[-max_messages:]
    return [
        {
            "platform": platform,
            "conversation": conversation,
            "sender": conversation,
            "content": text,
            "unread_count": 1,
            "msg_time_label": "",
        }
        for _, text in recent
    ]


class WeChatMsgHandler(BaseAppGroupHandler):
    """
    巡检微信 (com.tencent.mm) 新消息：
    1. L1 直接拉起微信 + L2 确保停在「微信」聊天页（失败自动降级 ESP32）
    2. 解析紧凑 UI 树提取未读会话列表
    3. 可选点入未读会话读取最新详细消息正文再返回
    """

    WECHAT_PKG = "com.tencent.mm"

    async def on_start(self, task: TaskRuntimeContext, group: AppGroupConfig) -> HandlerDecision:
        policy = group.policy or {}
        batch = {
            "task_id": task.task_id,
            "stop_on_error": False,
            "return_final_observe": True,
            "include_screenshot": False,
            "max_nodes": int(policy.get("max_nodes", 140)),
            "policy": {
                "executor": "auto",
                "fallback": "esp32" if policy.get("auto_fallback_to_esp32", True) else "none",
                "verify_change": False,
                "esp32_only_packages": policy.get("esp32_only_packages", []),
            },
            "steps": [
                {"action": {"type": "wake_screen"}, "wait_after_ms": 200, "on_fail": "continue"},
                {"action": {"type": "open_app", "package": self.WECHAT_PKG}, "wait_after_ms": 1400},
                {
                    "action": {
                        "type": "wait_node",
                        "selector": {"text": "微信"},
                        "state": "appear",
                        "timeout_ms": 4000,
                    },
                    "on_fail": "continue",
                },
                {
                    "action": {
                        "type": "click_node",
                        "selector": {"text": "微信"},
                        "x": 125,
                        "y": 955,
                    },
                    "wait_after_ms": 700,
                    "on_fail": "continue",
                },
            ],
        }
        return HandlerDecision(
            kind="batch",
            directive=batch,
            context_patch={"stage": "list_scan", "collected_messages": [], "pending_chats": []},
            reason="L1拉起微信并切换至聊天列表",
        )

    async def on_observation(
        self,
        task: TaskRuntimeContext,
        group: AppGroupConfig,
        obs: ObservationEnvelope,
        last_step: RpcExecutionResult,
    ) -> HandlerDecision:
        if obs.screenshot_blocked:
            return HandlerDecision(
                kind="human_intervention",
                reason="微信页面触发 FLAG_SECURE 保护，需要人工接管",
            )

        cfg = group.handler_config or {}
        only_unread = bool(cfg.get("only_unread", True))
        open_unread = bool(cfg.get("open_unread_chats", False))
        max_open = int(cfg.get("max_open_chats", 3))
        stage = task.context_state.get("stage", "list_scan")
        collected: list[dict[str, Any]] = list(task.context_state.get("collected_messages", []))
        pending: list[dict[str, Any]] = list(task.context_state.get("pending_chats", []))

        if stage == "list_scan":
            ignore = {"微信", "通讯录", "发现", "我", "搜索", "折叠的群聊"}
            found = parse_chat_list_messages(obs, platform="wechat", only_unread=only_unread, ignore_titles=ignore)

            if open_unread and found:
                queue = found[:max_open]
                first = queue[0]
                return HandlerDecision(
                    kind="exec",
                    directive={
                        "task_id": task.task_id,
                        "executor": "auto",
                        "fallback": "esp32",
                        "verify_change": True,
                        "return_observe": True,
                        "action": {
                            "type": "click_node",
                            "selector": {"text": first["conversation"]},
                            "x": first["tap_x"],
                            "y": first["tap_y"],
                        },
                    },
                    context_patch={
                        "stage": "chat_detail",
                        "active_chat": first,
                        "pending_chats": queue[1:],
                        "collected_messages": collected,
                    },
                    reason=f"点进微信未读会话「{first['conversation']}」读取详情",
                )

            return HandlerDecision(
                kind="complete",
                output_result={
                    "platform": "wechat",
                    "pkg": obs.pkg or self.WECHAT_PKG,
                    "messages": found,
                    "unread_count": len(found),
                },
                reason=f"微信巡检完成，发现 {len(found)} 条候选消息",
            )

        if stage == "chat_detail":
            active_chat = task.context_state.get("active_chat") or {}
            conv = str(active_chat.get("conversation", "未知会话"))
            detail_msgs = parse_chat_detail_messages(obs, platform="wechat", conversation=conv)
            if detail_msgs:
                collected.extend(detail_msgs)
            elif active_chat:
                collected.append(active_chat)

            if pending:
                nxt = pending[0]
                return HandlerDecision(
                    kind="batch",
                    directive={
                        "task_id": task.task_id,
                        "stop_on_error": False,
                        "return_final_observe": True,
                        "steps": [
                            {"action": {"type": "global_action", "act": "back"}, "wait_after_ms": 600},
                            {
                                "action": {
                                    "type": "click_node",
                                    "selector": {"text": nxt["conversation"]},
                                    "x": nxt["tap_x"],
                                    "y": nxt["tap_y"],
                                },
                                "wait_after_ms": 700,
                            },
                        ],
                    },
                    context_patch={
                        "stage": "chat_detail",
                        "active_chat": nxt,
                        "pending_chats": pending[1:],
                        "collected_messages": collected,
                    },
                    reason=f"返回列表并读取下一个未读会话「{nxt['conversation']}」",
                )

            return HandlerDecision(
                kind="complete",
                output_result={
                    "platform": "wechat",
                    "pkg": obs.pkg or self.WECHAT_PKG,
                    "messages": collected,
                    "unread_count": len(collected),
                },
                reason=f"微信详情巡检完成，共提取 {len(collected)} 条消息",
            )

        return HandlerDecision(
            kind="complete",
            output_result={"platform": "wechat", "messages": collected, "unread_count": len(collected)},
            reason="微信巡检结束",
        )


class DouyinMsgHandler(BaseAppGroupHandler):
    """
    巡检抖音 (com.ss.android.ugc.aweme) 新消息：
    1. L1 拉起抖音 -> L2 点击底部「消息」Tab（若被全屏视频渲染层拦截则自动降级 ESP32 硬件点击）
    2. 解析消息页 UI 树提取未读私信/互动提醒
    3. 可选进入未读私信读取最新内容
    """

    DOUYIN_PKG = "com.ss.android.ugc.aweme"

    async def on_start(self, task: TaskRuntimeContext, group: AppGroupConfig) -> HandlerDecision:
        policy = group.policy or {}
        batch = {
            "task_id": task.task_id,
            "stop_on_error": False,
            "return_final_observe": True,
            "include_screenshot": False,
            "max_nodes": int(policy.get("max_nodes", 140)),
            "policy": {
                "executor": "auto",
                "fallback": "esp32" if policy.get("auto_fallback_to_esp32", True) else "none",
                "verify_change": True,
                "esp32_only_packages": policy.get("esp32_only_packages", []),
            },
            "steps": [
                {"action": {"type": "wake_screen"}, "wait_after_ms": 200, "on_fail": "continue"},
                {"action": {"type": "open_app", "package": self.DOUYIN_PKG}, "wait_after_ms": 1800},
                {
                    "action": {
                        "type": "click_node",
                        "selector": {"text": "消息"},
                        "x": 700,
                        "y": 955,
                    },
                    "wait_after_ms": 1000,
                    "on_fail": "continue",
                },
            ],
        }
        return HandlerDecision(
            kind="batch",
            directive=batch,
            context_patch={"stage": "list_scan", "retried_tab": False, "collected_messages": [], "pending_chats": []},
            reason="L1拉起抖音并点击底部消息Tab（支持ESP32自动降级）",
        )

    async def on_observation(
        self,
        task: TaskRuntimeContext,
        group: AppGroupConfig,
        obs: ObservationEnvelope,
        last_step: RpcExecutionResult,
    ) -> HandlerDecision:
        if obs.screenshot_blocked:
            return HandlerDecision(
                kind="human_intervention",
                reason="抖音页面触发截屏保护，需要人工接管",
            )

        cfg = group.handler_config or {}
        only_unread = bool(cfg.get("only_unread", True))
        open_unread = bool(cfg.get("open_unread_chats", False))
        max_open = int(cfg.get("max_open_chats", 3))
        stage = task.context_state.get("stage", "list_scan")
        retried_tab = bool(task.context_state.get("retried_tab", False))
        collected: list[dict[str, Any]] = list(task.context_state.get("collected_messages", []))
        pending: list[dict[str, Any]] = list(task.context_state.get("pending_chats", []))

        if stage == "list_scan":
            # Detect if still stuck on home video feed (common popup/overlay) -> force ESP32 tap on 消息 tab
            all_texts = {n.text.strip() for n in obs.nodes if n.text.strip()}
            on_feed_not_msg = ("推荐" in all_texts and "关注" in all_texts and "私信" not in all_texts and "新朋友" not in all_texts)
            if on_feed_not_msg and not retried_tab:
                return HandlerDecision(
                    kind="exec",
                    directive={
                        "task_id": task.task_id,
                        "executor": "esp32",
                        "fallback": "none",
                        "return_observe": True,
                        "action": {"type": "esp_tap", "x": 700, "y": 955},
                    },
                    context_patch={"retried_tab": True},
                    reason="仍在抖音视频流首页，强制用 ESP32 硬件点击「消息」Tab",
                )

            ignore = {"首页", "朋友", "消息", "我", "搜索", "创建群聊", "状态", "全部消息"}
            found = parse_chat_list_messages(obs, platform="douyin", only_unread=only_unread, ignore_titles=ignore)

            if open_unread and found:
                queue = found[:max_open]
                first = queue[0]
                return HandlerDecision(
                    kind="exec",
                    directive={
                        "task_id": task.task_id,
                        "executor": "auto",
                        "fallback": "esp32",
                        "verify_change": True,
                        "return_observe": True,
                        "action": {
                            "type": "click_node",
                            "selector": {"text": first["conversation"]},
                            "x": first["tap_x"],
                            "y": first["tap_y"],
                        },
                    },
                    context_patch={
                        "stage": "chat_detail",
                        "active_chat": first,
                        "pending_chats": queue[1:],
                        "collected_messages": collected,
                    },
                    reason=f"点进抖音未读消息「{first['conversation']}」读取详情",
                )

            return HandlerDecision(
                kind="complete",
                output_result={
                    "platform": "douyin",
                    "pkg": obs.pkg or self.DOUYIN_PKG,
                    "messages": found,
                    "unread_count": len(found),
                },
                reason=f"抖音巡检完成，发现 {len(found)} 条候选消息",
            )

        if stage == "chat_detail":
            active_chat = task.context_state.get("active_chat") or {}
            conv = str(active_chat.get("conversation", "未知会话"))
            detail_msgs = parse_chat_detail_messages(obs, platform="douyin", conversation=conv)
            if detail_msgs:
                collected.extend(detail_msgs)
            elif active_chat:
                collected.append(active_chat)

            if pending:
                nxt = pending[0]
                return HandlerDecision(
                    kind="batch",
                    directive={
                        "task_id": task.task_id,
                        "stop_on_error": False,
                        "return_final_observe": True,
                        "steps": [
                            {"action": {"type": "global_action", "act": "back"}, "wait_after_ms": 600},
                            {
                                "action": {
                                    "type": "click_node",
                                    "selector": {"text": nxt["conversation"]},
                                    "x": nxt["tap_x"],
                                    "y": nxt["tap_y"],
                                },
                                "wait_after_ms": 700,
                            },
                        ],
                    },
                    context_patch={
                        "stage": "chat_detail",
                        "active_chat": nxt,
                        "pending_chats": pending[1:],
                        "collected_messages": collected,
                    },
                    reason=f"返回列表并读取下一个抖音未读会话「{nxt['conversation']}」",
                )

            return HandlerDecision(
                kind="complete",
                output_result={
                    "platform": "douyin",
                    "pkg": obs.pkg or self.DOUYIN_PKG,
                    "messages": collected,
                    "unread_count": len(collected),
                },
                reason=f"抖音详情巡检完成，共提取 {len(collected)} 条消息",
            )

        return HandlerDecision(
            kind="complete",
            output_result={"platform": "douyin", "messages": collected, "unread_count": len(collected)},
            reason="抖音巡检结束",
        )
