#!/usr/bin/env python3
"""Decode TouchLink ESP32-S3 RGB565LE framebuffer captures (`LVGL_BEGIN ... LVGL_END`) to PNG.

Zero external dependencies (uses standard library `base64`, `struct`, `zlib` PNG writer).
"""

from __future__ import annotations

import argparse
import base64
import struct
import zlib
from pathlib import Path


def rgb565le_to_png_bytes(width: int, height: int, rgb565: bytes | bytearray) -> bytes:
    if width <= 0 or height <= 0 or len(rgb565) != width * height * 2:
        raise ValueError(f"Expected {width * height * 2} RGB565 bytes for {width}x{height}, got {len(rgb565)}")

    raw_rows = bytearray()
    mv = memoryview(rgb565)
    idx = 0
    for _ in range(height):
        raw_rows.append(0)  # PNG filter type 0 (None)
        for _ in range(width):
            v = mv[idx] | (mv[idx + 1] << 8)
            idx += 2
            r5 = (v >> 11) & 0x1F
            g6 = (v >> 5) & 0x3F
            b5 = v & 0x1F
            raw_rows.append((r5 << 3) | (r5 >> 2))
            raw_rows.append((g6 << 2) | (g6 >> 4))
            raw_rows.append((b5 << 3) | (b5 >> 2))

    def chunk(tag: bytes, payload: bytes) -> bytes:
        crc = zlib.crc32(tag + payload) & 0xFFFFFFFF
        return struct.pack(">I", len(payload)) + tag + payload + struct.pack(">I", crc)

    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    idat = zlib.compress(bytes(raw_rows), level=9)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", idat) + chunk(b"IEND", b"")


def extract_latest_capture(log_text: str) -> tuple[int, int, bytes]:
    lines = log_text.splitlines()
    latest: tuple[int, int, bytes] | None = None
    width = height = 0
    b64_chunks: list[str] | None = None

    for raw_line in lines:
        line = raw_line.strip()
        if "LVGL_BEGIN " in line:
            part = line[line.index("LVGL_BEGIN ") :].split()
            if len(part) >= 3 and part[1].isdigit() and part[2].isdigit():
                width, height = int(part[1]), int(part[2])
                b64_chunks = []
        elif b64_chunks is not None and "LVGL_DATA " in line:
            payload = line[line.index("LVGL_DATA ") + len("LVGL_DATA ") :].strip()
            if payload:
                b64_chunks.append(payload)
        elif b64_chunks is not None and "LVGL_END" in line:
            try:
                raw = base64.b64decode("".join(b64_chunks), validate=True)
                if len(raw) == width * height * 2:
                    latest = (width, height, raw)
            except ValueError:
                pass
            b64_chunks = None

    if latest is None:
        raise ValueError("No complete LVGL_BEGIN ... LVGL_END capture found in log")
    return latest


def main() -> int:
    parser = argparse.ArgumentParser(description="Decode latest TouchLink USB screenshot capture into PNG")
    parser.add_argument("log_file", type=Path, help="USB serial log containing LVGL_BEGIN ... LVGL_END")
    parser.add_argument("output_png", type=Path, help="Destination PNG path")
    args = parser.parse_args()

    text = args.log_file.read_text(encoding="utf-8", errors="replace")
    w, h, pixels = extract_latest_capture(text)
    png = rgb565le_to_png_bytes(w, h, pixels)
    args.output_png.parent.mkdir(parents=True, exist_ok=True)
    args.output_png.write_bytes(png)
    print(f"Saved {w}x{h} screenshot -> {args.output_png} ({len(png)} bytes)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
