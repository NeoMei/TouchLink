from __future__ import annotations

import argparse
import base64
import struct
import sys
import threading
import urllib.error
import urllib.request
import zlib
from http.server import ThreadingHTTPServer
from pathlib import Path

TOOLS_DIR = Path(__file__).resolve().parent
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

from decode_screen import extract_latest_capture, rgb565le_to_png_bytes  # noqa: E402
from mirror_protocol import HEADER, Decoder  # noqa: E402
from screen_mirror import Mirror, create_http_handler  # noqa: E402


def cobs_encode(data: bytes) -> bytes:
    out = bytearray([0])
    code_at = 0
    code = 1
    for b in data:
        if b == 0:
            out[code_at] = code
            code_at = len(out)
            out.append(0)
            code = 1
        else:
            out.append(b)
            code += 1
            if code == 255:
                out[code_at] = code
                code_at = len(out)
                out.append(0)
                code = 1
    out[code_at] = code
    return bytes(out)


def pack_lvm1_chunk(
    seq: int,
    w: int,
    h: int,
    y: int,
    rows: int,
    encoding: int,
    total: int,
    offset: int,
    payload: bytes,
) -> bytes:
    hdr = HEADER.pack(b"LVM1", seq, w, h, y, rows, encoding, total, offset, len(payload))
    body = hdr + payload
    crc = struct.pack("<I", zlib.crc32(body) & 0xFFFFFFFF)
    return b"\x00" + cobs_encode(body + crc) + b"\x00"


def test_decoder_reconstructs_240x284_frame_with_mixed_logs():
    logs: list[bytes] = []
    dec = Decoder(logs.append)

    w, h = 240, 284
    seq = 1
    for stripe_idx in range(18):
        y = stripe_idx * 16
        rows = min(16, h - y)
        if stripe_idx % 2 == 0:
            # RLE encoded solid stripe
            rle = struct.pack("<HH", w * rows, 0x07E0)
            wire = pack_lvm1_chunk(seq, w, h, y, rows, 1, len(rle), 0, rle)
            dec.feed(b"I (120) touchlink: HID Ready\n" + wire)
        else:
            # Multi-chunk raw stripe
            raw = struct.pack("<H", 0xF800) * (w * rows)
            for off in range(0, len(raw), 768):
                part = raw[off : off + 768]
                dec.feed(pack_lvm1_chunk(seq, w, h, y, rows, 0, len(raw), off, part))
        seq += 1

    assert dec.ready
    assert dec.width == 240 and dec.height == 284
    assert dec.errors == 0
    assert dec.stripes == 18
    assert len(dec.pixels) == 240 * 284 * 2
    assert any(b"touchlink: HID Ready" in item for item in logs)

    # Corrupted CRC increments errors without losing ready framebuffer
    bad = bytearray(pack_lvm1_chunk(99, w, h, 0, 16, 1, 4, 0, struct.pack("<HH", w * 16, 0)))
    bad[10] ^= 0x01
    dec.feed(bad)
    assert dec.errors == 1
    assert dec.ready


def test_png_decoder_and_usb_log_extractor():
    w, h = 8, 6
    pixels = struct.pack("<H", 0x041F) * (w * h)
    b64 = base64.b64encode(pixels).decode("ascii")
    log_text = (
        "I (10) touchlink: noise before\n"
        f"LVGL_BEGIN {w} {h}\n"
        f"LVGL_DATA {b64[:32]}\n"
        f"LVGL_DATA {b64[32:]}\n"
        "LVGL_END\n"
    )
    ew, eh, raw = extract_latest_capture(log_text)
    assert (ew, eh) == (w, h)
    assert raw == pixels
    png = rgb565le_to_png_bytes(ew, eh, raw)
    assert png.startswith(b"\x89PNG\r\n\x1a\n")
    assert b"IHDR" in png and b"IEND" in png


def test_screen_mirror_http_security_and_endpoints():
    args = argparse.Namespace(port="/dev/null", listen_port=0, log=None, commands=None, no_browser=True)
    mirror = Mirror(args)
    mirror.connected = True
    mirror.decoder.width, mirror.decoder.height = 4, 4
    mirror.decoder.pixels = bytearray(struct.pack("<H", 0xFFFF) * 16)
    mirror.decoder.rows = set(range(4))
    mirror.decoder.revision = 3

    token = "secret-mirror-token"
    srv = ThreadingHTTPServer(("127.0.0.1", 0), create_http_handler(mirror, token))
    th = threading.Thread(target=srv.serve_forever, daemon=True)
    th.start()
    base = f"http://127.0.0.1:{srv.server_port}"
    try:
        # 1. Unauthenticated /frame -> 401
        try:
            urllib.request.urlopen(f"{base}/frame")
            raise AssertionError("Expected 401")
        except urllib.error.HTTPError as e:
            assert e.code == 401

        # 2. Authenticated /frame -> 200 pixels, then conditional If-None-Match -> 204 empty
        req = urllib.request.Request(f"{base}/frame", headers={"Authorization": f"Bearer {token}"})
        with urllib.request.urlopen(req) as resp:
            assert resp.status == 200
            etag = resp.headers["ETag"]
            assert len(resp.read()) == 32

        req2 = urllib.request.Request(
            f"{base}/frame",
            headers={"Authorization": f"Bearer {token}", "If-None-Match": etag},
        )
        with urllib.request.urlopen(req2) as resp2:
            assert resp2.status == 204
            assert resp2.read() == b""

        # 3. /screenshot.png returns lossless PNG
        req_png = urllib.request.Request(f"{base}/screenshot.png", headers={"Authorization": f"Bearer {token}"})
        with urllib.request.urlopen(req_png) as resp_png:
            assert resp_png.status == 200
            assert resp_png.read().startswith(b"\x89PNG\r\n\x1a\n")

        # 4. POST /device/stop without matching Origin -> 403; with Origin -> 200 and queues `tl stop`
        bad_post = urllib.request.Request(
            f"{base}/device/stop",
            method="POST",
            headers={"Authorization": f"Bearer {token}", "Origin": "https://evil.example"},
        )
        try:
            urllib.request.urlopen(bad_post)
            raise AssertionError("Expected 403 on cross-origin POST")
        except urllib.error.HTTPError as e:
            assert e.code == 403

        good_post = urllib.request.Request(
            f"{base}/device/stop",
            method="POST",
            headers={"Authorization": f"Bearer {token}", "Origin": base},
        )
        with urllib.request.urlopen(good_post) as resp_stop:
            assert resp_stop.status == 200
        assert "tl stop" in mirror.outbound_cmds
    finally:
        srv.shutdown()
        srv.server_close()
