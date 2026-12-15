from __future__ import annotations

import re
from typing import Any

from app.core.protocol import ObservationEnvelope, RpcExecutionResult, UiNode
from app.handlers.base import AppGroupConfig, BaseAppGroupHandler, HandlerDecision, TaskRuntimeContext
from app.handlers.llm_client import ModelClient, extract_json_object


DEFAULT_WECHAT_IGNORE_CONVS = {
    "微信",
    "通讯录",
    "发现",
    "我",
    "搜索",
    "微信运动",
    "腾讯新闻",
    "服务号",
    "订阅号消息",
    "微信支付",
    "微信团队",
    "公众号",
    "折叠的群聊",
    "折叠置顶聊天",
}

VISION_MSG_EXTRACT_PROMPT = """你是一个高精度的手机聊天列表 OCR 与未读消息解析器。请仔细查看这张手机聊天列表截图（微信或抖音消息列表），只提取**带有未读红点或红色未读数字角标**的真实聊天会话（联系人或群聊）！

提取规则（非常重要）：
1. **必须逐字读取第二行灰色预览正文（content）**：每个聊天项第一行是深色会话名，紧挨着下方第二行是灰色的小字消息预览（例如 `张三: 明天上午10点开会`、`[2条] 李四: 合同已发邮箱`、`[图片]`、`[语音]`、`[链接] xxx`）。只要图里看得到第二行灰字，就必须完整、原样抄录到 `content` 中！如果第二行有 `[N条]` 前缀，也保留正文并把数字提取到 `unread_count`。
2. **必须读取右侧时间标签（msg_time_label）**：如 `00:42`、`23:18`、`昨天`、`星期一`，看不到才留空字符串。
3. **过滤低价值系统通知与已读会话**：
   - 忽略没有任何红点/未读数字角标的已读会话；
   - 忽略顶部标题栏、搜索栏、底部导航栏；
   - 忽略「微信运动」「腾讯新闻」「服务号」「订阅号消息」「微信支付」「微信团队」「折叠的群聊」「公众号」等非真人/非群聊通知。
4. 严格输出一个合法 JSON 对象，不要输出 Markdown 代码块或任何多余文字：
{
  "messages": [
    {
      "conversation": "联系人或群聊完整名称",
      "content": "第二行灰色最新消息预览原文（务必逐字提取）",
      "unread_count": 1,
      "msg_time_label": "右侧时间标签如00:42"
    }
  ]
}
如果没有符合条件的未读会话，返回 {"messages": []}。
"""


async def _extract_unread_via_vision(
    obs: ObservationEnvelope,
    platform: str,
    llm_client: ModelClient | None = None,
    ignore_titles: set[str] | None = None,
) -> tuple[list[dict[str, Any]], str]:
    """Runs single-shot VLM extraction on an on-demand screenshot when A11y tree is empty."""
    client = llm_client or ModelClient()
    if not client.is_configured:
        return [], "vision_skipped_no_llm_key"
    if not obs.screenshot_b64:
        return [], "vision_skipped_no_screenshot"

    ignore = ignore_titles or set()
    user_prompt = (
        f"当前平台：{'微信' if platform == 'wechat' else '抖音'}。"
        "请仔细放大阅读截图中每一个带未读红点或数字角标的聊天行，"
        "务必准确提取：1) 会话名称；2) 紧贴名称下方的灰色消息预览正文原文；3) 未读条数；4) 右侧时间。"
    )
    raw = await client.complete_vision(
        system_prompt=VISION_MSG_EXTRACT_PROMPT,
        user_prompt=user_prompt,
        screenshot_b64=obs.screenshot_b64,
        expect_json=True,
    )
    parsed = extract_json_object(raw)
    raw_items = parsed.get("messages") or []
    out: list[dict[str, Any]] = []
    for item in raw_items:
        if not isinstance(item, dict):
            continue
        conv = str(item.get("conversation") or "").strip()
        content = str(item.get("content") or "").strip()
        if not conv and not content:
            continue
        if conv in ignore:
            continue
        out.append(
            {
                "platform": platform,
                "conversation": conv or "未知会话",
                "sender": conv or "未知会话",
                "content": content or "(预览未显示具体文本)",
                "unread_count": max(1, int(item.get("unread_count") or 1)),
                "msg_time_label": str(item.get("msg_time_label") or "").strip(),
            }
        )
    return out, "vision_extracted"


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
    1. L1 直接拉起微信 + 自动处理 ColorOS/MIUI 双开弹窗选择主微信
    2. 优先解析紧凑 UI 树提取未读会话列表
    3. 若微信屏蔽无障碍树 (node_count == 0)，自动按需触发 1 次零弹窗截屏 + VLM 提取未读消息
    4. 可选点入未读会话读取最新详细消息正文再返回
    """

    WECHAT_PKG = "com.tencent.mm"

    def __init__(self, llm_client: ModelClient | None = None) -> None:
        self.llm = llm_client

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
                {
                    "action": {
                        "type": "open_app",
                        "package": self.WECHAT_PKG,
                    },
                    "wait_after_ms": 1800,
                },
            ],
        }
        return HandlerDecision(
            kind="batch",
            directive=batch,
            context_patch={"stage": "list_scan", "handled_multiapp": False, "tapped_tab": False, "collected_messages": [], "pending_chats": []},
            reason="L1拉起微信并检测是否弹出双开选择框",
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
            # Auto-handle ColorOS / MIUI dual-app resolver popup -> always pick Primary WeChat
            is_multiapp = (
                obs.pkg in ("com.oplus.multiapp", "com.miui.securitycore")
                or "MultiAppResolverActivity" in (obs.activity or "")
            )
            if is_multiapp and not task.context_state.get("handled_multiapp", False):
                return HandlerDecision(
                    kind="batch",
                    directive={
                        "task_id": task.task_id,
                        "stop_on_error": False,
                        "return_final_observe": True,
                        "policy": {"executor": "auto", "fallback": "esp32", "verify_change": True},
                        "steps": [
                            {
                                "action": {
                                    "type": "click_node",
                                    "selector": {"text": "微信", "index": 0},
                                    "x": 310,
                                    "y": 835,
                                },
                                "wait_after_ms": 2200,
                            },
                            {"action": {"type": "tap_coord", "x": 125, "y": 955}, "wait_after_ms": 700, "on_fail": "continue"},
                        ],
                    },
                    context_patch={"handled_multiapp": True, "tapped_tab": True},
                    reason="检测到系统应用双开选择框，自动选择主微信并进入聊天列表",
                )

            if obs.pkg and obs.pkg != self.WECHAT_PKG:
                return HandlerDecision(
                    kind="fail",
                    reason=f"未能切入微信（当前前台为 {obs.pkg} / {obs.activity}）",
                )
            if not task.context_state.get("tapped_tab", False):
                return HandlerDecision(
                    kind="exec",
                    directive={
                        "task_id": task.task_id,
                        "executor": "auto",
                        "fallback": "esp32",
                        "verify_change": False,
                        "return_observe": True,
                        "action": {"type": "tap_coord", "x": 125, "y": 955},
                    },
                    context_patch={"tapped_tab": True},
                    reason="切换到主微信底部「微信」消息列表页",
                )
            base_ignore = (
                {"微信", "通讯录", "发现", "我", "搜索", "折叠的群聊"}
                if cfg.get("include_system_notifications", False)
                else set(DEFAULT_WECHAT_IGNORE_CONVS)
            )
            extra_ignore = {str(x).strip() for x in (cfg.get("ignore_conversations") or []) if str(x).strip()}
            ignore = base_ignore | extra_ignore
            found = parse_chat_list_messages(obs, platform="wechat", only_unread=only_unread, ignore_titles=ignore)
            extraction_mode = "a11y_tree"

            # WeChat on newer Android/ColorOS hides its Accessibility tree (node_count == 0).
            # Automatically fall back to a single zero-prompt on-demand HD screenshot + VLM extraction!
            if obs.node_count == 0 and not task.context_state.get("vision_tried", False):
                if not obs.screenshot_b64:
                    return HandlerDecision(
                        kind="observe",
                        directive={
                            "include_tree": True,
                            "include_screenshot": True,
                            "screenshot_quality": 86,
                            "screenshot_max_dim": 1600,
                        },
                        context_patch={"vision_tried": True},
                        reason="微信隐藏无障碍节点树(node_count=0)，自动触发 1 次高清按需零弹窗截屏走 VLM 提取",
                    )

            if obs.node_count == 0 and obs.screenshot_b64:
                found, extraction_mode = await _extract_unread_via_vision(
                    obs,
                    platform="wechat",
                    llm_client=self.llm,
                    ignore_titles=ignore,
                )
            elif obs.node_count == 0 and task.context_state.get("vision_tried", False):
                extraction_mode = "vision_skipped_no_screenshot"

            if open_unread and found and extraction_mode == "a11y_tree":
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
                    "extraction_mode": extraction_mode,
                    "messages": found,
                    "unread_count": len(found),
                },
                reason=f"微信巡检完成({extraction_mode})，发现 {len(found)} 条候选消息",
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
            if obs.pkg and obs.pkg != self.DOUYIN_PKG:
                return HandlerDecision(
                    kind="fail",
                    reason=f"未能切入抖音（当前前台为 {obs.pkg}），请确认已开启 TouchLink「悬浮窗 / 后台弹出界面」权限",
                )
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
