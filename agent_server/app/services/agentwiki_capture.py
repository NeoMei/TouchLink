from __future__ import annotations

import base64
import io
import logging
import re
from dataclasses import dataclass
from typing import Any

import httpx

from app.config import settings

logger = logging.getLogger("agent_server.agentwiki_capture")

WECHAT_SPH_URL_RE = re.compile(r"https://weixin\.qq\.com/sph/[A-Za-z0-9_-]+")


def extract_wechat_video_url(raw_text: str) -> str | None:
    """Extracts the latest official WeChat Channels short URL from raw clipboard text."""
    text = (raw_text or "").strip()
    if "weixin.qq.com/sph/" not in text:
        return None
    tail = "https://" + text.rsplit("https://", 1)[-1]
    match = WECHAT_SPH_URL_RE.search(tail)
    return match.group(0) if match else None


def crop_cover_image_b64(
    screenshot_b64: str,
    bbox_norm: list[int] | tuple[int, int, int, int] | None = None,
    jpeg_quality: int = 86,
) -> tuple[str, str] | None:
    """
    Crops a normalized [x1, y1, x2, y2] (0..1000) bounding box from a base64 screenshot
    into a compact JPEG cover image. Falls back cleanly if Pillow is unavailable.
    Returns (base64_str, mime_type) or None when screenshot_b64 is empty.
    """
    raw_b64 = (screenshot_b64 or "").strip()
    if not raw_b64:
        return None
    if "," in raw_b64 and raw_b64.startswith("data:"):
        raw_b64 = raw_b64.split(",", 1)[1]
    try:
        raw_bytes = base64.b64decode(raw_b64)
    except Exception:
        return None
    if not raw_bytes:
        return None

    try:
        from PIL import Image  # type: ignore[import-untyped]
    except ImportError:
        # Infer mime from magic bytes when Pillow is not installed
        if raw_bytes.startswith(b"\x89PNG"):
            return raw_b64, "image/png"
        if raw_bytes[:4] == b"RIFF" and raw_bytes[8:12] == b"WEBP":
            return raw_b64, "image/webp"
        return raw_b64, "image/jpeg"

    try:
        with Image.open(io.BytesIO(raw_bytes)) as img:
            rgb = img.convert("RGB")
            w, h = rgb.size
            if bbox_norm and len(bbox_norm) == 4:
                x1 = max(0, min(w - 1, int(round(bbox_norm[0] * w / 1000))))
                y1 = max(0, min(h - 1, int(round(bbox_norm[1] * h / 1000))))
                x2 = max(x1 + 16, min(w, int(round(bbox_norm[2] * w / 1000))))
                y2 = max(y1 + 16, min(h, int(round(bbox_norm[3] * h / 1000))))
                rgb = rgb.crop((x1, y1, x2, y2))
            buf = io.BytesIO()
            rgb.save(buf, format="JPEG", quality=jpeg_quality, optimize=True)
            return base64.b64encode(buf.getvalue()).decode("ascii"), "image/jpeg"
    except Exception as exc:
        logger.warning("Failed to crop cover image with Pillow, falling back to raw bytes: %s", exc)
        return raw_b64, "image/jpeg"


def make_safe_cover_filename(title: str, mime_type: str = "image/jpeg") -> str:
    ext = {"image/png": ".png", "image/webp": ".webp"}.get(mime_type, ".jpg")
    cleaned = re.sub(r'[<>:"/\\|?*\s]+', "-", (title or "").strip())
    cleaned = re.sub(r"-+", "-", cleaned).strip("-.")[:48]
    return f"cover-{cleaned or 'video'}{ext}"


@dataclass
class AgentWikiCaptureResult:
    ok: bool
    resource_id: str = ""
    status: str = ""
    auto_published: bool = False
    captured_title: str = ""
    cover_path: str = ""
    error: str = ""
    raw: dict[str, Any] | None = None


class AgentWikiCaptureClient:
    """Async HTTP client for pushing captured Markdown + cover images to AgentWiki cloud."""

    def __init__(
        self,
        api_url: str | None = None,
        api_key: str | None = None,
        timeout_sec: float = 25.0,
    ) -> None:
        self.api_url = (api_url or settings.agentwiki_api_url).rstrip("/")
        self.api_key = (api_key or settings.agentwiki_api_key).strip()
        self.timeout_sec = timeout_sec

    @property
    def is_configured(self) -> bool:
        return bool(self.api_url and self.api_key)

    async def capture(
        self,
        *,
        space_id: str,
        content: str,
        title: str | None = None,
        author: str | None = None,
        source: str = "wechat-channels-yuanbao",
        source_url: str | None = None,
        folder_id: str | None = None,
        tags: list[str] | None = None,
        cover_image_base64: str | None = None,
        cover_image_mime_type: str | None = None,
        cover_image_filename: str | None = None,
    ) -> AgentWikiCaptureResult:
        if not self.is_configured:
            return AgentWikiCaptureResult(
                ok=False,
                error="AgentWiki API URL or API key is not configured",
            )
        if not space_id:
            return AgentWikiCaptureResult(ok=False, error="space_id is required")
        if not (content or "").strip():
            return AgentWikiCaptureResult(ok=False, error="content must not be empty")

        payload: dict[str, Any] = {
            "spaceId": space_id,
            "content": content,
            "source": source,
        }
        if title and title.strip():
            payload["title"] = title.strip()
        if author and author.strip():
            payload["author"] = author.strip()
        if source_url and source_url.strip():
            payload["sourceUrl"] = source_url.strip()
        if folder_id:
            payload["folderId"] = folder_id
        if tags:
            payload["tags"] = tags
        if cover_image_base64:
            payload["coverImageBase64"] = cover_image_base64
            if cover_image_mime_type:
                payload["coverImageMimeType"] = cover_image_mime_type
            if cover_image_filename:
                payload["coverImageFilename"] = cover_image_filename

        endpoint = f"{self.api_url}/pages/capture"
        headers = {
            "Authorization": f"Bearer {self.api_key}",
            "Content-Type": "application/json",
        }
        try:
            async with httpx.AsyncClient(timeout=self.timeout_sec) as client:
                resp = await client.post(endpoint, json=payload, headers=headers)
            if resp.status_code >= 400:
                return AgentWikiCaptureResult(
                    ok=False,
                    error=f"HTTP {resp.status_code}: {resp.text[:300]}",
                )
            data = resp.json()
            return AgentWikiCaptureResult(
                ok=True,
                resource_id=str(data.get("id") or ""),
                status=str(data.get("status") or "published"),
                auto_published=bool(data.get("autoPublished", True)),
                captured_title=str(data.get("capturedTitle") or title or ""),
                cover_path=str(data.get("coverPath") or ""),
                raw=data,
            )
        except Exception as exc:
            logger.exception("AgentWiki capture request failed")
            return AgentWikiCaptureResult(ok=False, error=str(exc))
