from __future__ import annotations

import hashlib
import logging
import random
from typing import Any

from app.config import settings
from app.core.protocol import ObservationEnvelope, RpcExecutionResult
from app.handlers.base import (
    AppGroupConfig,
    BaseAppGroupHandler,
    HandlerDecision,
    TaskRuntimeContext,
)
from app.handlers.llm_client import ModelClient, extract_json_object, llm_role_scope
from app.services.agentwiki_capture import (
    AgentWikiCaptureClient,
    crop_cover_image_b64,
    extract_wechat_video_url,
    make_safe_cover_filename,
)

logger = logging.getLogger("agent_server.wechat_video_archive")

VISION_SCAN_VIDEOS_PROMPT = """你是一个微信「文件传输助手」视频号卡片识别器。
请查看当前微信聊天界面截图，找出屏幕上所有**微信视频号视频卡片**（特征：带播放按钮三角形、底部带视频号水滴图标和作者名）。

严格输出一个合法 JSON 对象（不要 Markdown 代码块或多余说明）：
{
  "videos": [
    {
      "author": "视频号作者名（如 每日AI）",
      "cover_summary": "封面上可见的主标题或核心关键词（10~40字）",
      "card_bbox": [x1, y1, x2, y2],
      "tap_x": 620,
      "tap_y": 520
    }
  ]
}
注意：
- 所有坐标采用归一化 0~1000（左上角 0,0，右下角 1000,1000）。
- 只返回完整或大部分可见的视频号卡片，忽略文字气泡、纯图片二维码、音频/文档文件。
- 按从下到上（最新到较早）排序；如果没有视频号卡片，返回 {"videos": []}。
"""

VISION_FIND_POPUP_FORWARD_PROMPT = """请查看当前微信长按弹出菜单截图，找出「转发」按钮的中心归一化坐标 (0~1000)。
严格输出 JSON：
{"found": true, "tap_x": 325, "tap_y": 380}
如果未看到「转发」按钮，返回 {"found": false}。
"""

VISION_FIND_YUANBAO_RECIPIENT_PROMPT = """请查看当前微信「选择聊天 / 转发给」界面截图，找出「元宝」联系人的中心归一化坐标 (0~1000)。
严格输出 JSON：
{"found": true, "tap_x": 435, "tap_y": 260}
如果未看到「元宝」，返回 {"found": false}。
"""

VISION_CHECK_YUANBAO_CARD_PROMPT = """请查看当前微信「元宝」聊天界面截图，检查底部是否已经生成了最新的视频分析卡片（特征：白色卡片，右侧带绿色「元来是这样」图标，顶部有加粗标题）。
如果仍在「稍等，我处理完上一个任务就来~」或尚未生成新卡片，is_ready 返回 false。
严格输出 JSON：
{
  "is_ready": true,
  "card_title": "卡片顶部的加粗标题原文",
  "tap_x": 420,
  "tap_y": 820
}
"""

VISION_FIND_COPY_OR_EXTRACT_PROMPT = """请查看当前微信内打开的「元宝」视频分析详情页截图（已滚动到底部）：
1. 找到卡片左下角的**复制图标**（两个重叠小方块图标）。注意：最新卡片底部有 3 个按钮（刷新、复制、删除），历史卡片只有 2 个按钮（复制、删除），**千万不要点到垃圾桶删除图标**！
2. 同时作为兜底，完整抄录截图里可见的元宝分析正文。
严格输出 JSON：
{
  "copy_found": true,
  "copy_x": 116,
  "copy_y": 800,
  "visible_title": "页面顶部加粗标题",
  "visible_text": "截图中可见的分析正文原文"
}
"""


def _jitter(val: int, delta: int = 12, lo: int = 20, hi: int = 980) -> int:
    return max(lo, min(hi, int(val) + random.randint(-delta, delta)))


def _human_wait_ms(low: int, high: int) -> int:
    return random.randint(low, high)


def _video_fingerprint(author: str, cover_summary: str) -> str:
    raw = f"{(author or '').strip().lower()}|{(cover_summary or '').strip().lower()}"
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()[:20]


def _stealth_policy() -> dict[str, Any]:
    """Hardware-preferred stealth execution policy for high-risk WeChat actions."""
    return {
        "executor": "auto",
        "fallback": "esp32",
        "verify_change": False,
    }


def _extract_clipboard_from_result(last_step: RpcExecutionResult) -> str:
    if last_step.data and isinstance(last_step.data.get("text"), str):
        return last_step.data["text"].strip()
    for step in reversed(last_step.steps or []):
        data = step.get("data") if isinstance(step, dict) else None
        if isinstance(data, dict) and isinstance(data.get("text"), str) and data["text"].strip():
            return data["text"].strip()
    return ""


class WeChatVideoArchiveHandler(BaseAppGroupHandler):
    """
    TouchLink first-class task module:
      WeChat「文件传输助手」视频号 -> 单条拟人转发「元宝」-> 提取封面 + 原视频链接 + 元宝分析
      -> 推送至远端 AgentWiki 云端（POST /api/pages/capture）-> Mac Obsidian Sync v3 自动落盘。

    Anti-risk & reliability principles baked into the state machine:
    1. Strict single-video serial pipeline (never bulk-floods Yuanbao).
    2. Stealth hardware-preferred touch policy (ESP32 BLE HID when connected) + jittered coordinates & waits.
    3. Bounded per-run quota (default max_videos_per_run=3, hard cap=10).
    4. Cross-item SHA-256 deduplication for both video URLs and analysis bodies.
    5. Zero local filesystem dependency on TouchLink Server (100% cloud-ready).
    """

    WECHAT_PKG = "com.tencent.mm"
    TOUCHLINK_PKG = "com.touchlink.android"

    def __init__(
        self,
        llm_client: ModelClient | None = None,
        agentwiki_client: AgentWikiCaptureClient | None = None,
    ) -> None:
        self.llm = llm_client or ModelClient()
        self.agentwiki = agentwiki_client

    def _resolve_config(self, task: TaskRuntimeContext, group: AppGroupConfig) -> dict[str, Any]:
        cfg = dict(group.handler_config or {})
        cfg.update(task.input_payload or {})
        max_videos = max(1, min(10, int(cfg.get("max_videos_per_run", 3))))
        return {
            "source_chat_query": str(cfg.get("source_chat_query") or "wjcszs"),
            "max_videos_per_run": max_videos,
            "space_id": str(cfg.get("space_id") or settings.agentwiki_default_space_id).strip(),
            "folder_id": cfg.get("folder_id") or None,
            "agentwiki_api_url": str(cfg.get("agentwiki_api_url") or settings.agentwiki_api_url).strip(),
            "agentwiki_api_key": str(cfg.get("agentwiki_api_key") or settings.agentwiki_api_key).strip(),
            "tags": list(cfg.get("tags") or ["视频号", "元宝"]),
            "seen_fingerprints": set(cfg.get("seen_fingerprints") or []),
            "seen_urls": set(cfg.get("seen_urls") or []),
        }

    def _get_capture_client(self, cfg: dict[str, Any]) -> AgentWikiCaptureClient:
        if self.agentwiki is not None:
            return self.agentwiki
        return AgentWikiCaptureClient(
            api_url=cfg["agentwiki_api_url"],
            api_key=cfg["agentwiki_api_key"],
        )

    async def on_start(
        self,
        task: TaskRuntimeContext,
        group: AppGroupConfig,
    ) -> HandlerDecision:
        cfg = self._resolve_config(task, group)
        if not cfg["space_id"]:
            return HandlerDecision(
                kind="fail",
                reason="Missing AgentWiki space_id (set input_payload.space_id, handler_config.space_id, or AGENTWIKI_DEFAULT_SPACE_ID)",
            )
        return HandlerDecision(
            kind="batch",
            directive={
                "task_id": task.task_id,
                "stop_on_error": False,
                "return_final_observe": True,
                "include_screenshot": True,
                "screenshot_quality": 84,
                "screenshot_max_dim": 1600,
                "policy": _stealth_policy(),
                "steps": [
                    {"action": {"type": "wake_screen"}, "wait_after_ms": _human_wait_ms(450, 750)},
                    {"action": {"type": "open_app", "pkg": self.WECHAT_PKG}, "wait_after_ms": _human_wait_ms(1800, 2600)},
                ],
            },
            context_patch={
                "stage": "open_filehelper",
                "archived_items": [],
                "processed_fingerprints": list(cfg["seen_fingerprints"]),
                "processed_urls": list(cfg["seen_urls"]),
                "processed_text_hashes": [],
                "queue": [],
            },
            reason="启动微信准备拟人巡检「文件传输助手」中的视频号卡片",
        )

    async def on_observation(
        self,
        task: TaskRuntimeContext,
        group: AppGroupConfig,
        obs: ObservationEnvelope,
        last_step: RpcExecutionResult,
    ) -> HandlerDecision:
        cfg = self._resolve_config(task, group)
        state = dict(task.context_state or {})
        stage = str(state.get("stage") or "open_filehelper")

        # Handle ColorOS/MIUI dual-app picker cleanly
        if "resolver" in (obs.activity or "").lower() or "dual" in (obs.pkg or "").lower():
            return HandlerDecision(
                kind="batch",
                directive={
                    "task_id": task.task_id,
                    "stop_on_error": False,
                    "return_final_observe": True,
                    "include_screenshot": True,
                    "policy": _stealth_policy(),
                    "steps": [
                        {
                            "action": {"type": "tap_coord", "x": _jitter(290, 14), "y": _jitter(780, 14)},
                            "wait_after_ms": _human_wait_ms(1600, 2400),
                        }
                    ],
                },
                reason="选择主微信（跳过系统双开弹窗）",
            )

        if stage == "open_filehelper":
            return HandlerDecision(
                kind="batch",
                directive={
                    "task_id": task.task_id,
                    "stop_on_error": False,
                    "return_final_observe": True,
                    "include_screenshot": True,
                    "screenshot_quality": 86,
                    "screenshot_max_dim": 1600,
                    "policy": _stealth_policy(),
                    "steps": [
                        # Tap search magnifying glass on WeChat home top-right
                        {"action": {"type": "tap_coord", "x": _jitter(830, 10), "y": _jitter(78, 8)}, "wait_after_ms": _human_wait_ms(1000, 1600)},
                        # Type ASCII pinyin initials wjcszs for 文件传输助手
                        {
                            "action": {
                                "type": "set_text",
                                "x": _jitter(460, 20),
                                "y": _jitter(88, 8),
                                "text": cfg["source_chat_query"],
                                "clear_first": False,
                                "submit": False,
                            },
                            "wait_after_ms": _human_wait_ms(1200, 1800),
                        },
                        # Tap first search result (文件传输助手)
                        {"action": {"type": "tap_coord", "x": _jitter(320, 30), "y": _jitter(210, 14)}, "wait_after_ms": _human_wait_ms(1800, 2600)},
                    ],
                },
                context_patch={"stage": "scan_filehelper"},
                reason="进入微信「文件传输助手」准备扫描最新视频号卡片",
            )

        if stage == "scan_filehelper":
            if not obs.screenshot_b64:
                return HandlerDecision(
                    kind="observe",
                    directive={"include_tree": False, "include_screenshot": True, "screenshot_quality": 88, "screenshot_max_dim": 1600},
                    reason="需要高清截屏以识别视频号卡片并裁剪封面",
                )
            if not self.llm.is_configured:
                return HandlerDecision(kind="fail", reason="VLM 未配置（LLM_API_KEY 为空），无法识别微信视频号卡片")

            with llm_role_scope("fast"):
                raw = await self.llm.complete_vision(
                    system_prompt=VISION_SCAN_VIDEOS_PROMPT,
                    user_prompt="请识别当前「文件传输助手」页面中所有的微信视频号视频卡片，输出 JSON。",
                    screenshot_b64=obs.screenshot_b64,
                    expect_json=True,
                )
            parsed = extract_json_object(raw)
            seen_fps = set(state.get("processed_fingerprints") or [])
            queue: list[dict[str, Any]] = []
            for item in parsed.get("videos") or []:
                if not isinstance(item, dict):
                    continue
                author = str(item.get("author") or "").strip()
                summary = str(item.get("cover_summary") or "").strip()
                fp = _video_fingerprint(author, summary)
                if fp in seen_fps:
                    continue
                bbox = item.get("card_bbox")
                cover = crop_cover_image_b64(obs.screenshot_b64, bbox if isinstance(bbox, list) else None)
                queue.append(
                    {
                        "author": author,
                        "cover_summary": summary,
                        "fingerprint": fp,
                        "tap_x": max(250, min(880, int(item.get("tap_x") or 620))),
                        "tap_y": max(150, min(860, int(item.get("tap_y") or 520))),
                        "cover_b64": cover[0] if cover else "",
                        "cover_mime": cover[1] if cover else "image/jpeg",
                    }
                )
                if len(queue) >= cfg["max_videos_per_run"]:
                    break

            if not queue:
                return HandlerDecision(
                    kind="complete",
                    output_result={
                        "archived_count": len(state.get("archived_items") or []),
                        "items": state.get("archived_items") or [],
                        "processed_fingerprints": sorted(seen_fps),
                        "processed_urls": list(state.get("processed_urls") or []),
                    },
                    reason="文件传输助手中未发现新的待归档视频号卡片",
                )

            current = queue[0]
            return self._start_forward_video(task, current, queue[1:])

        if stage == "locate_forward_menu":
            current = dict(state.get("current_video") or {})
            tap_x, tap_y = 325, 380
            if obs.screenshot_b64 and self.llm.is_configured:
                with llm_role_scope("grounder"):
                    raw = await self.llm.complete_vision(
                        system_prompt=VISION_FIND_POPUP_FORWARD_PROMPT,
                        user_prompt="请定位长按弹出菜单中的「转发」按钮坐标。",
                        screenshot_b64=obs.screenshot_b64,
                        expect_json=True,
                    )
                parsed = extract_json_object(raw)
                if parsed.get("found"):
                    tap_x = int(parsed.get("tap_x") or tap_x)
                    tap_y = int(parsed.get("tap_y") or tap_y)
            return HandlerDecision(
                kind="batch",
                directive={
                    "task_id": task.task_id,
                    "stop_on_error": False,
                    "return_final_observe": True,
                    "include_screenshot": True,
                    "policy": _stealth_policy(),
                    "steps": [
                        {"action": {"type": "tap_coord", "x": _jitter(tap_x, 10), "y": _jitter(tap_y, 10)}, "wait_after_ms": _human_wait_ms(1200, 1900)},
                    ],
                },
                context_patch={"stage": "pick_yuanbao"},
                reason=f"点击「转发」准备将《{current.get('cover_summary') or current.get('author')}》发给元宝",
            )

        if stage == "pick_yuanbao":
            tap_x, tap_y = 435, 260
            if obs.screenshot_b64 and self.llm.is_configured:
                with llm_role_scope("grounder"):
                    raw = await self.llm.complete_vision(
                        system_prompt=VISION_FIND_YUANBAO_RECIPIENT_PROMPT,
                        user_prompt="请定位「元宝」联系人的点击坐标。",
                        screenshot_b64=obs.screenshot_b64,
                        expect_json=True,
                    )
                parsed = extract_json_object(raw)
                if parsed.get("found"):
                    tap_x = int(parsed.get("tap_x") or tap_x)
                    tap_y = int(parsed.get("tap_y") or tap_y)
            return HandlerDecision(
                kind="batch",
                directive={
                    "task_id": task.task_id,
                    "stop_on_error": False,
                    "return_final_observe": True,
                    "include_screenshot": True,
                    "policy": _stealth_policy(),
                    "steps": [
                        # Tap 元宝
                        {"action": {"type": "tap_coord", "x": _jitter(tap_x, 14), "y": _jitter(tap_y, 14)}, "wait_after_ms": _human_wait_ms(1100, 1700)},
                        # Tap 发送 button in confirmation modal
                        {"action": {"type": "tap_coord", "x": _jitter(670, 20), "y": _jitter(882, 10)}, "wait_after_ms": _human_wait_ms(1100, 1600)},
                        # Tap 进入聊天 on the bottom snackbar
                        {"action": {"type": "tap_coord", "x": _jitter(770, 20), "y": _jitter(867, 10)}, "wait_after_ms": _human_wait_ms(7500, 10500)},
                    ],
                },
                context_patch={"stage": "wait_yuanbao_card", "yuanbao_poll_count": 0},
                reason="已单条转发视频给元宝并进入元宝会话，自然等待分析卡片生成",
            )

        if stage == "wait_yuanbao_card":
            polls = int(state.get("yuanbao_poll_count") or 0)
            current = dict(state.get("current_video") or {})
            parsed: dict[str, Any] = {}
            if obs.screenshot_b64 and self.llm.is_configured:
                with llm_role_scope("fast"):
                    raw = await self.llm.complete_vision(
                        system_prompt=VISION_CHECK_YUANBAO_CARD_PROMPT,
                        user_prompt="请判断元宝是否已生成最新的视频分析卡片，并返回标题和点击坐标。",
                        screenshot_b64=obs.screenshot_b64,
                        expect_json=True,
                    )
                parsed = extract_json_object(raw)

            if not parsed.get("is_ready"):
                if polls < 3:
                    return HandlerDecision(
                        kind="batch",
                        directive={
                            "task_id": task.task_id,
                            "stop_on_error": False,
                            "return_final_observe": True,
                            "include_screenshot": True,
                            "policy": _stealth_policy(),
                            "steps": [
                                {"action": {"type": "wait", "ms": _human_wait_ms(5500, 8500)}, "wait_after_ms": 200},
                            ],
                        },
                        context_patch={"yuanbao_poll_count": polls + 1},
                        reason=f"元宝仍在分析视频，继续自然等待（第 {polls + 1}/3 次）",
                    )
                return self._advance_after_video(task, state, cfg, skipped_reason="yuanbao_timeout")

            card_title = str(parsed.get("card_title") or current.get("cover_summary") or "视频号笔记").strip()
            current["card_title"] = card_title
            tap_x = int(parsed.get("tap_x") or 420)
            tap_y = int(parsed.get("tap_y") or 820)
            return HandlerDecision(
                kind="batch",
                directive={
                    "task_id": task.task_id,
                    "stop_on_error": False,
                    "return_final_observe": True,
                    "include_screenshot": True,
                    "policy": _stealth_policy(),
                    "steps": [
                        # Open Yuanbao summary card and pause naturally like reading
                        {"action": {"type": "tap_coord", "x": _jitter(tap_x, 25), "y": _jitter(tap_y, 18)}, "wait_after_ms": _human_wait_ms(2600, 4000)},
                        # Tap top-right video thumbnail to open Channels video player
                        {"action": {"type": "tap_coord", "x": _jitter(790, 20), "y": _jitter(200, 20)}, "wait_after_ms": _human_wait_ms(2200, 3500)},
                        # Tap Share icon on Channels player
                        {"action": {"type": "tap_coord", "x": _jitter(648, 10), "y": _jitter(928, 8)}, "wait_after_ms": _human_wait_ms(1100, 1700)},
                        # Swipe 3rd action row left to reveal 复制链接
                        {
                            "action": {
                                "type": "swipe",
                                "x1": _jitter(860, 15),
                                "y1": _jitter(825, 10),
                                "x2": _jitter(150, 15),
                                "y2": _jitter(825, 10),
                                "duration_ms": _human_wait_ms(380, 540),
                            },
                            "wait_after_ms": _human_wait_ms(750, 1250),
                        },
                        # Tap 复制链接
                        {"action": {"type": "tap_coord", "x": _jitter(880, 14), "y": _jitter(825, 10)}, "wait_after_ms": _human_wait_ms(800, 1300)},
                        # Read clipboard via L1 native IntentExecutor
                        {"action": {"type": "clipboard_get"}, "wait_after_ms": 300},
                    ],
                },
                context_patch={"stage": "after_copy_link", "current_video": current},
                reason=f"打开元宝卡片《{card_title}》并拟人获取视频号原链接",
            )

        if stage == "after_copy_link":
            current = dict(state.get("current_video") or {})
            clip_text = _extract_clipboard_from_result(last_step)
            video_url = extract_wechat_video_url(clip_text)

            # Android 10+ background clipboard fallback: briefly foreground TouchLink to read clipboard
            if not video_url and not state.get("link_fg_retried"):
                return HandlerDecision(
                    kind="batch",
                    directive={
                        "task_id": task.task_id,
                        "stop_on_error": False,
                        "return_final_observe": False,
                        "policy": _stealth_policy(),
                        "steps": [
                            {"action": {"type": "open_app", "pkg": self.TOUCHLINK_PKG}, "wait_after_ms": 500},
                            {"action": {"type": "clipboard_get"}, "wait_after_ms": 300},
                            {"action": {"type": "open_app", "pkg": self.WECHAT_PKG}, "wait_after_ms": _human_wait_ms(900, 1400)},
                        ],
                    },
                    context_patch={"link_fg_retried": True},
                    reason="Android 后台剪贴板受限，瞬切 TouchLink 前台读取视频链接",
                )

            if video_url:
                current["video_url"] = video_url

            # Return from Channels player to Yuanbao card, then scroll card smoothly to bottom
            return HandlerDecision(
                kind="batch",
                directive={
                    "task_id": task.task_id,
                    "stop_on_error": False,
                    "return_final_observe": True,
                    "include_screenshot": True,
                    "screenshot_quality": 86,
                    "screenshot_max_dim": 1600,
                    "policy": _stealth_policy(),
                    "steps": [
                        {"action": {"type": "back"}, "wait_after_ms": _human_wait_ms(1100, 1700)},
                        {
                            "action": {
                                "type": "swipe",
                                "x1": _jitter(500, 30),
                                "y1": _jitter(760, 20),
                                "x2": _jitter(500, 30),
                                "y2": _jitter(220, 20),
                                "duration_ms": _human_wait_ms(400, 580),
                            },
                            "wait_after_ms": _human_wait_ms(900, 1500),
                        },
                        {
                            "action": {
                                "type": "swipe",
                                "x1": _jitter(500, 30),
                                "y1": _jitter(750, 20),
                                "x2": _jitter(500, 30),
                                "y2": _jitter(210, 20),
                                "duration_ms": _human_wait_ms(380, 540),
                            },
                            "wait_after_ms": _human_wait_ms(900, 1500),
                        },
                    ],
                },
                context_patch={"stage": "locate_and_copy_analysis", "current_video": current, "link_fg_retried": False},
                reason="返回元宝分析卡片并自然滑到底部定位复制按钮",
            )

        if stage == "locate_and_copy_analysis":
            current = dict(state.get("current_video") or {})
            copy_x, copy_y = 212, 800
            fallback_text = ""
            if obs.screenshot_b64 and self.llm.is_configured:
                with llm_role_scope("grounder"):
                    raw = await self.llm.complete_vision(
                        system_prompt=VISION_FIND_COPY_OR_EXTRACT_PROMPT,
                        user_prompt="请定位元宝分析卡片底部的复制按钮坐标（避开删除按钮），并抄录可见正文作为兜底。",
                        screenshot_b64=obs.screenshot_b64,
                        expect_json=True,
                    )
                parsed = extract_json_object(raw)
                if parsed.get("copy_found"):
                    copy_x = int(parsed.get("copy_x") or copy_x)
                    copy_y = int(parsed.get("copy_y") or copy_y)
                if parsed.get("visible_title") and not current.get("card_title"):
                    current["card_title"] = str(parsed["visible_title"]).strip()
                fallback_text = str(parsed.get("visible_text") or "").strip()

            current["vlm_fallback_text"] = fallback_text
            return HandlerDecision(
                kind="batch",
                directive={
                    "task_id": task.task_id,
                    "stop_on_error": False,
                    "return_final_observe": False,
                    "policy": _stealth_policy(),
                    "steps": [
                        {"action": {"type": "tap_coord", "x": _jitter(copy_x, 8), "y": _jitter(copy_y, 8)}, "wait_after_ms": _human_wait_ms(850, 1400)},
                        {"action": {"type": "clipboard_get"}, "wait_after_ms": 300},
                    ],
                },
                context_patch={"stage": "publish_to_agentwiki", "current_video": current, "text_fg_retried": False},
                reason="点击元宝卡片复制按钮并读取完整分析正文",
            )

        if stage == "publish_to_agentwiki":
            current = dict(state.get("current_video") or {})
            clip_text = _extract_clipboard_from_result(last_step)
            seen_hashes = set(state.get("processed_text_hashes") or [])

            is_stale_or_url = (
                not clip_text
                or clip_text.startswith("https://weixin.qq.com/")
                or hashlib.sha256(clip_text.encode("utf-8")).hexdigest() in seen_hashes
            )
            if is_stale_or_url and not state.get("text_fg_retried"):
                return HandlerDecision(
                    kind="batch",
                    directive={
                        "task_id": task.task_id,
                        "stop_on_error": False,
                        "return_final_observe": False,
                        "policy": _stealth_policy(),
                        "steps": [
                            {"action": {"type": "open_app", "pkg": self.TOUCHLINK_PKG}, "wait_after_ms": 500},
                            {"action": {"type": "clipboard_get"}, "wait_after_ms": 300},
                            {"action": {"type": "open_app", "pkg": self.WECHAT_PKG}, "wait_after_ms": _human_wait_ms(900, 1400)},
                        ],
                    },
                    context_patch={"text_fg_retried": True},
                    reason="瞬切 TouchLink 前台读取元宝分析剪贴板",
                )

            analysis_text = clip_text if not is_stale_or_url else str(current.get("vlm_fallback_text") or "").strip()
            if not analysis_text:
                return self._advance_after_video(task, state, cfg, skipped_reason="empty_analysis_text")

            title = str(current.get("card_title") or current.get("cover_summary") or "视频号笔记").strip()
            cover_b64 = str(current.get("cover_b64") or "")
            cover_mime = str(current.get("cover_mime") or "image/jpeg")

            client = self._get_capture_client(cfg)
            cap = await client.capture(
                space_id=cfg["space_id"],
                content=analysis_text,
                title=title,
                author=current.get("author") or None,
                source="wechat-channels-yuanbao",
                source_url=current.get("video_url") or None,
                folder_id=cfg["folder_id"],
                tags=cfg["tags"],
                cover_image_base64=cover_b64 or None,
                cover_image_mime_type=cover_mime if cover_b64 else None,
                cover_image_filename=make_safe_cover_filename(title, cover_mime) if cover_b64 else None,
            )

            archived = list(state.get("archived_items") or [])
            archived.append(
                {
                    "title": cap.captured_title or title,
                    "author": current.get("author") or "",
                    "video_url": current.get("video_url") or "",
                    "cover_path": cap.cover_path,
                    "agentwiki_ok": cap.ok,
                    "agentwiki_id": cap.resource_id,
                    "error": cap.error,
                }
            )
            processed_fps = list(state.get("processed_fingerprints") or [])
            if current.get("fingerprint"):
                processed_fps.append(current["fingerprint"])
            processed_urls = list(state.get("processed_urls") or [])
            if current.get("video_url"):
                processed_urls.append(current["video_url"])
            processed_hashes = list(seen_hashes | {hashlib.sha256(analysis_text.encode("utf-8")).hexdigest()})

            state["archived_items"] = archived
            state["processed_fingerprints"] = processed_fps
            state["processed_urls"] = processed_urls
            state["processed_text_hashes"] = processed_hashes
            return self._advance_after_video(task, state, cfg)

        return HandlerDecision(
            kind="fail",
            reason=f"Unknown wechat_video_archive stage: {stage}",
        )

    def _start_forward_video(
        self,
        task: TaskRuntimeContext,
        current: dict[str, Any],
        remaining: list[dict[str, Any]],
    ) -> HandlerDecision:
        return HandlerDecision(
            kind="batch",
            directive={
                "task_id": task.task_id,
                "stop_on_error": False,
                "return_final_observe": True,
                "include_screenshot": True,
                "policy": _stealth_policy(),
                "steps": [
                    {
                        "action": {
                            "type": "long_click_node",
                            "x": _jitter(current["tap_x"], 18),
                            "y": _jitter(current["tap_y"], 18),
                            "ms": _human_wait_ms(760, 940),
                        },
                        "wait_after_ms": _human_wait_ms(950, 1500),
                    }
                ],
            },
            context_patch={
                "stage": "locate_forward_menu",
                "current_video": current,
                "queue": remaining,
            },
            reason=f"拟人长按视频卡片《{current.get('cover_summary') or current.get('author')}》准备转发给元宝",
        )

    def _advance_after_video(
        self,
        task: TaskRuntimeContext,
        state: dict[str, Any],
        cfg: dict[str, Any],
        skipped_reason: str = "",
    ) -> HandlerDecision:
        queue = list(state.get("queue") or [])
        archived = list(state.get("archived_items") or [])
        if skipped_reason:
            current = state.get("current_video") or {}
            archived.append(
                {
                    "title": current.get("card_title") or current.get("cover_summary") or "",
                    "author": current.get("author") or "",
                    "skipped_reason": skipped_reason,
                }
            )
            state["archived_items"] = archived

        if not queue:
            return HandlerDecision(
                kind="complete",
                output_result={
                    "archived_count": sum(1 for x in archived if x.get("agentwiki_ok")),
                    "total_attempted": len(archived),
                    "items": archived,
                    "processed_fingerprints": state.get("processed_fingerprints") or [],
                    "processed_urls": state.get("processed_urls") or [],
                },
                context_patch=state,
                reason=f"微信视频号归档任务完成，成功入库 {sum(1 for x in archived if x.get('agentwiki_ok'))} 条至 AgentWiki",
            )

        # Cooldown naturally, back out of Yuanbao card & chat, return to File Transfer Assistant for next video
        return HandlerDecision(
            kind="batch",
            directive={
                "task_id": task.task_id,
                "stop_on_error": False,
                "return_final_observe": True,
                "include_screenshot": True,
                "policy": _stealth_policy(),
                "steps": [
                    {"action": {"type": "wait", "ms": _human_wait_ms(2800, 4800)}, "wait_after_ms": 200},
                    {"action": {"type": "back"}, "wait_after_ms": _human_wait_ms(900, 1400)},
                    {"action": {"type": "back"}, "wait_after_ms": _human_wait_ms(900, 1400)},
                ],
            },
            context_patch={
                **state,
                "stage": "open_filehelper",
                "current_video": None,
            },
            reason="自然冷却后返回微信重新扫描下一条待归档视频",
        )
