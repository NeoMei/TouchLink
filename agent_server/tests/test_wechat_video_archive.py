from __future__ import annotations

import base64
import json
from typing import Any

import pytest

from app.core.protocol import ObservationEnvelope, RpcExecutionResult
from app.handlers.base import AppGroupConfig, TaskRuntimeContext
from app.handlers.registry import handler_registry
from app.handlers.wechat_video_archive import WeChatVideoArchiveHandler, _video_fingerprint
from app.services.agentwiki_capture import (
    AgentWikiCaptureResult,
    crop_cover_image_b64,
    extract_wechat_video_url,
    make_safe_cover_filename,
)


TINY_JPEG_B64 = base64.b64encode(b"\xff\xd8\xff\xe0\x00\x10JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00\xff\xd9").decode(
    "ascii"
)


class FakeVisionModel:
    is_configured = True

    def __init__(self, responses: list[dict[str, Any]]) -> None:
        self._responses = list(responses)
        self.calls: list[str] = []

    async def complete_vision(
        self,
        *,
        system_prompt: str,
        user_prompt: str,
        screenshot_b64: str,
        expect_json: bool = True,
    ) -> str:
        self.calls.append(user_prompt)
        return json.dumps(self._responses.pop(0), ensure_ascii=False)


class FakeAgentWikiClient:
    def __init__(self) -> None:
        self.captured: list[dict[str, Any]] = []

    async def capture(self, **kwargs: Any) -> AgentWikiCaptureResult:
        self.captured.append(kwargs)
        return AgentWikiCaptureResult(
            ok=True,
            resource_id="cs_test_1",
            status="published",
            auto_published=True,
            captured_title=str(kwargs.get("title") or "Untitled"),
            cover_path="assets/cover-vidu-s3.jpg" if kwargs.get("cover_image_base64") else "",
        )


def _make_group() -> AppGroupConfig:
    return AppGroupConfig(
        code="wechat_video_archive",
        name="微信视频号归档",
        target_packages=["com.tencent.mm"],
        policy={"humanize": "stealth"},
        handler_type="wechat_video_archive",
        handler_config={
            "space_id": "space_video_notes",
            "max_videos_per_run": 3,
            "tags": ["视频号", "元宝"],
        },
    )


def _make_task(**overrides: Any) -> TaskRuntimeContext:
    return TaskRuntimeContext(
        task_id="tsk_video_1",
        tenant_id="ten_1",
        app_group_code="wechat_video_archive",
        input_payload=overrides.pop("input_payload", {}),
        context_state=overrides.pop("context_state", {}),
        **overrides,
    )


def test_extract_wechat_video_url_handles_dirty_concatenated_clipboard() -> None:
    dirty = "https://yb.tencent.com/wx/ct/f/YFluBBB0DGhttps://weixin.qq.com/sph/AkKzzeCbsh"
    assert extract_wechat_video_url(dirty) == "https://weixin.qq.com/sph/AkKzzeCbsh"
    assert extract_wechat_video_url("plain text without link") is None


def test_cover_helpers_work_gracefully_with_and_without_pillow() -> None:
    res = crop_cover_image_b64(TINY_JPEG_B64, [450, 400, 880, 720])
    assert res is not None
    b64, mime = res
    assert b64
    assert mime == "image/jpeg"
    assert make_safe_cover_filename("Vidu S3：开源数字人", "image/jpeg").endswith(".jpg")


def test_handler_registered_in_global_registry() -> None:
    handler = handler_registry.get("wechat_video_archive")
    assert isinstance(handler, WeChatVideoArchiveHandler)


@pytest.mark.asyncio
async def test_full_single_video_serial_pipeline_to_agentwiki() -> None:
    seen_fp = _video_fingerprint("旧作者", "已经归档过的旧视频")
    fake_llm = FakeVisionModel(
        [
            # 1. scan_filehelper: 1 already seen + 1 new
            {
                "videos": [
                    {
                        "author": "旧作者",
                        "cover_summary": "已经归档过的旧视频",
                        "card_bbox": [480, 100, 880, 380],
                        "tap_x": 650,
                        "tap_y": 240,
                    },
                    {
                        "author": "每日AI",
                        "cover_summary": "Vidu S3 开源实时数字人",
                        "card_bbox": [480, 450, 880, 720],
                        "tap_x": 640,
                        "tap_y": 580,
                    },
                ]
            },
            # 2. locate_forward_menu
            {"found": True, "tap_x": 325, "tap_y": 380},
            # 3. pick_yuanbao
            {"found": True, "tap_x": 435, "tap_y": 260},
            # 4. wait_yuanbao_card (first poll still busy)
            {"is_ready": False},
            # 5. wait_yuanbao_card (second poll ready)
            {"is_ready": True, "card_title": "Vidu S3：开源实时交互数字人模型", "tap_x": 420, "tap_y": 820},
            # 6. locate_and_copy_analysis (2-button layout -> x=116)
            {
                "copy_found": True,
                "copy_x": 116,
                "copy_y": 800,
                "visible_title": "Vidu S3：开源实时交互数字人模型",
                "visible_text": "兜底正文",
            },
        ]
    )
    fake_wiki = FakeAgentWikiClient()
    handler = WeChatVideoArchiveHandler(llm_client=fake_llm, agentwiki_client=fake_wiki)  # type: ignore[arg-type]
    group = _make_group()
    task = _make_task(input_payload={"seen_fingerprints": [seen_fp]})

    # Start -> launch WeChat
    dec = await handler.on_start(task, group)
    assert dec.kind == "batch"
    task.context_state.update(dec.context_patch)

    # open_filehelper
    obs_screen = ObservationEnvelope(pkg="com.tencent.mm", screenshot_b64=TINY_JPEG_B64)
    dec = await handler.on_observation(task, group, obs_screen, RpcExecutionResult(ok=True))
    assert dec.kind == "batch"
    task.context_state.update(dec.context_patch)

    # scan_filehelper -> skips seen_fp, starts long-press on 每日AI
    dec = await handler.on_observation(task, group, obs_screen, RpcExecutionResult(ok=True))
    assert dec.kind == "batch"
    assert dec.directive["steps"][0]["action"]["type"] == "long_click_node"
    assert dec.context_patch["current_video"]["author"] == "每日AI"
    task.context_state.update(dec.context_patch)

    # locate_forward_menu
    dec = await handler.on_observation(task, group, obs_screen, RpcExecutionResult(ok=True))
    assert dec.kind == "batch"
    task.context_state.update(dec.context_patch)

    # pick_yuanbao
    dec = await handler.on_observation(task, group, obs_screen, RpcExecutionResult(ok=True))
    assert dec.kind == "batch"
    task.context_state.update(dec.context_patch)

    # wait_yuanbao_card (poll 1 -> wait)
    dec = await handler.on_observation(task, group, obs_screen, RpcExecutionResult(ok=True))
    assert dec.kind == "batch"
    assert dec.directive["steps"][0]["action"]["type"] == "wait"
    task.context_state.update(dec.context_patch)

    # wait_yuanbao_card (poll 2 -> ready, opens card + copies video link)
    dec = await handler.on_observation(task, group, obs_screen, RpcExecutionResult(ok=True))
    assert dec.kind == "batch"
    task.context_state.update(dec.context_patch)

    # after_copy_link (simulate Android 10+ background empty clipboard -> foreground retry)
    dec = await handler.on_observation(task, group, obs_screen, RpcExecutionResult(ok=True, data={"text": ""}))
    assert dec.kind == "batch"
    assert dec.directive["steps"][0]["action"]["pkg"] == "com.touchlink.android"
    task.context_state.update(dec.context_patch)

    # after_copy_link (retry succeeds with real weixin.qq.com/sph link)
    dec = await handler.on_observation(
        task,
        group,
        obs_screen,
        RpcExecutionResult(ok=True, steps=[{"data": {"text": "https://weixin.qq.com/sph/AxM1RmdcUm"}}]),
    )
    assert dec.kind == "batch"
    task.context_state.update(dec.context_patch)
    assert task.context_state["current_video"]["video_url"] == "https://weixin.qq.com/sph/AxM1RmdcUm"

    # locate_and_copy_analysis
    dec = await handler.on_observation(task, group, obs_screen, RpcExecutionResult(ok=True))
    assert dec.kind == "batch"
    task.context_state.update(dec.context_patch)

    # publish_to_agentwiki -> calls AgentWikiCaptureClient with cover + link + analysis text -> complete!
    dec = await handler.on_observation(
        task,
        group,
        obs_screen,
        RpcExecutionResult(ok=True, steps=[{"data": {"text": "这个视频主要介绍了开源实时交互数字人模型 Vidu S3。"}}]),
    )
    assert dec.kind == "complete"
    assert dec.output_result is not None
    assert dec.output_result["archived_count"] == 1
    assert len(fake_wiki.captured) == 1
    sent = fake_wiki.captured[0]
    assert sent["space_id"] == "space_video_notes"
    assert sent["title"] == "Vidu S3：开源实时交互数字人模型"
    assert sent["author"] == "每日AI"
    assert sent["source_url"] == "https://weixin.qq.com/sph/AxM1RmdcUm"
    assert sent["cover_image_base64"] == TINY_JPEG_B64
    assert "Vidu S3" in sent["content"]
