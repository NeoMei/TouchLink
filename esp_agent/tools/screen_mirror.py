#!/usr/bin/env python3
"""Mirror the TouchLink ESP32-S3 screen over USB to a local, recordable browser canvas.

Run with ESP-IDF's Python (includes pyserial) or `uv run --with pyserial`:
    python esp_agent/tools/screen_mirror.py --port /dev/cu.usbmodem111201

Adapted for TouchLink from OpenAI openai-live-esp32 (Apache-2.0).
"""

from __future__ import annotations

import argparse
import json
import os
import secrets
import tempfile
import threading
import time
import webbrowser
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse

from decode_screen import rgb565le_to_png_bytes
from mirror_protocol import Decoder

ALLOWED_COMMANDS = {
    "tl status",
    "tl diagnostics",
    "tl stop",
    "tl wifi-next",
    "tl screenshot",
    "tl audio-test",
    "tl mirror-on",
    "tl mirror-off",
    "tl mirror-key",
    "tl mirror-status",
    "live status",
    "live diagnostics",
    "live wifi-next",
    "live screenshot",
    "live audio-test",
    "live mirror-on",
    "live mirror-off",
    "live mirror-key",
    "live mirror-status",
    "stop",
}


class Mirror:
    def __init__(self, args: argparse.Namespace) -> None:
        self.args = args
        self.lock = threading.Lock()
        self.stop = threading.Event()
        self.enabled = True
        self.connected = False
        self.error = "Connecting to USB"
        self.decoder = Decoder(self.log)
        self.logfile = None
        self.outbound_cmds: list[str] = []
        self.generation = time.monotonic_ns()

    def log(self, data: bytes) -> None:
        if self.logfile:
            self.logfile.write(data)

    def notice(self, text: str) -> None:
        print(text, flush=True)
        self.log((f"\nUSB host {time.time():.3f}: {text}\n").encode("utf-8"))

    def enqueue_command(self, cmd: str) -> bool:
        cmd = cmd.strip()
        if cmd not in ALLOWED_COMMANDS:
            return False
        with self.lock:
            if cmd in ("tl mirror-on", "live mirror-on"):
                self.enabled = True
            elif cmd in ("tl mirror-off", "live mirror-off"):
                self.enabled = False
            else:
                self.outbound_cmds.append(cmd)
        return True

    def snapshot(self) -> dict:
        with self.lock:
            d = self.decoder
            return {
                "connected": self.connected,
                "enabled": self.enabled,
                "error": self.error,
                "ready": d.ready,
                "width": d.width,
                "height": d.height,
                "revision": d.revision,
                "stripes": d.stripes,
                "errors": d.errors,
                "wire_bytes": d.wire_bytes,
            }

    def run(self) -> None:
        import serial

        port = serial.Serial(port=None, baudrate=115200, timeout=0.05, write_timeout=0.2)
        port.port = self.args.port
        if os.name == "posix":
            port.exclusive = True
        commands_fp = None
        try:
            if self.args.log:
                self.args.log.parent.mkdir(parents=True, exist_ok=True)
                self.logfile = self.args.log.open("ab", buffering=0)
                os.chmod(self.args.log, 0o600)
            if self.args.commands:
                self.args.commands.parent.mkdir(parents=True, exist_ok=True)
                self.args.commands.touch(mode=0o600)
                commands_fp = self.args.commands.open(encoding="utf-8", errors="replace")

            while not self.stop.is_set():
                try:
                    # Open USB-Serial/JTAG without resetting ESP32-S3
                    port.dtr = port.rts = True
                    port.open()
                    port.rts = port.dtr = False
                    if commands_fp:
                        commands_fp.seek(0, os.SEEK_END)
                    pending = ""
                    with self.lock:
                        self.decoder = Decoder(self.log)
                        self.outbound_cmds.clear()
                        self.generation += 1
                        self.connected, self.error = True, ""
                    self.notice("TouchLink USB connected")
                    last_enabled = None
                    heartbeat = keyframe = repair_after = 0.0
                    last_errors = 0
                    while not self.stop.is_set():
                        now = time.monotonic()
                        with self.lock:
                            enabled = self.enabled
                            queued = list(self.outbound_cmds)
                            self.outbound_cmds.clear()
                        for qcmd in queued:
                            port.write((qcmd + "\n").encode("ascii"))
                            self.notice(f"-> {qcmd}")

                        if enabled != last_enabled or (enabled and now >= heartbeat):
                            port.write(b"tl mirror-on\n" if enabled else b"tl mirror-off\n")
                            if enabled and last_enabled is not True:
                                keyframe = 0.0
                            last_enabled, heartbeat = enabled, now + 1.0

                        with self.lock:
                            errors = self.decoder.errors
                        if enabled and (now >= keyframe or (errors != last_errors and now >= repair_after)):
                            port.write(b"tl mirror-key\n")
                            keyframe, repair_after = now + 30.0, now + 1.0
                            last_errors = errors

                        data = port.read(min(16384, max(1, port.in_waiting)))
                        if data:
                            with self.lock:
                                self.decoder.feed(data)

                        if commands_fp:
                            pending += commands_fp.read()
                            while "\n" in pending:
                                line, pending = pending.split("\n", 1)
                                self.enqueue_command(line)
                            pending = pending[-128:]
                except (serial.SerialException, OSError) as exc:
                    with self.lock:
                        self.connected, self.error = False, str(exc)
                    self.notice(f"USB unavailable: {exc}")
                finally:
                    if port.is_open:
                        try:
                            port.write(b"tl mirror-off\n")
                        except (serial.SerialException, OSError):
                            pass
                    port.close()
                self.stop.wait(1.0)
        finally:
            if commands_fp:
                commands_fp.close()
            if self.logfile:
                self.logfile.close()


@contextmanager
def viewer_launch_file(url: str):
    """Deliver viewer capability via private mode-0600 file (never leaked on CLI/stdout)."""
    with tempfile.TemporaryDirectory(prefix="touchlink-screen-viewer-") as directory:
        path = Path(directory) / "open-viewer.html"
        path.write_text(
            '<!doctype html><meta charset="utf-8"><title>Open TouchLink Mirror</title>'
            f"<script>location.replace({json.dumps(url)});</script>",
            encoding="utf-8",
        )
        path.chmod(0o600)
        yield path


def create_http_handler(mirror: Mirror, access_token: str):
    if not access_token:
        raise ValueError("A viewer access token is required")

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def reply(self, code: int, body: bytes = b"", content_type: str = "application/json", headers=None) -> None:
            self.send_response(code)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("Referrer-Policy", "no-referrer")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.send_header("Content-Security-Policy", "frame-ancestors 'none'")
            for name, value in (headers or {}).items():
                self.send_header(name, str(value))
            self.end_headers()
            try:
                self.wfile.write(body)
            except (BrokenPipeError, ConnectionResetError):
                pass

        def allowed(self) -> bool:
            expected = f"127.0.0.1:{self.server.server_port}"
            return self.headers.get("Host") == expected

        def same_origin(self) -> bool:
            expected = f"http://127.0.0.1:{self.server.server_port}"
            origin = self.headers.get("Origin")
            return origin == expected

        def authenticated(self) -> bool:
            expected = f"Bearer {access_token}".encode("ascii")
            supplied = self.headers.get("Authorization", "").encode("utf-8")
            return secrets.compare_digest(supplied, expected)

        def do_GET(self) -> None:
            if not self.allowed():
                self.reply(403)
                return
            path = urlparse(self.path).path
            if path == "/":
                self.reply(200, Path(__file__).with_name("screen_mirror.html").read_bytes(), "text/html; charset=utf-8")
                return
            if not self.authenticated():
                self.reply(401)
                return
            if path == "/status":
                self.reply(200, json.dumps(mirror.snapshot()).encode("utf-8"))
            elif path == "/screenshot.png":
                with mirror.lock:
                    d = mirror.decoder
                    if not d.ready:
                        self.reply(409, json.dumps({"error": "frame_not_ready"}).encode("utf-8"))
                        return
                    png = rgb565le_to_png_bytes(d.width, d.height, d.pixels)
                self.reply(200, png, "image/png")
            elif path == "/frame":
                with mirror.lock:
                    d = mirror.decoder
                    tag = f'"{mirror.generation}-{d.revision}"'
                    ready = mirror.connected and mirror.enabled and d.ready and self.headers.get("If-None-Match") != tag
                    pixels = bytes(d.pixels) if ready else b""
                    headers = {
                        "ETag": tag,
                        "X-Connected": int(mirror.connected),
                        "X-Enabled": int(mirror.enabled),
                        "X-Ready": int(d.ready),
                        "X-Width": d.width,
                        "X-Height": d.height,
                        "X-Revision": d.revision,
                    }
                if ready:
                    self.reply(200, pixels, "application/octet-stream", headers)
                else:
                    self.reply(204, b"", "application/octet-stream", headers)
            else:
                self.reply(404)

        def do_POST(self) -> None:
            if not self.allowed() or not self.same_origin():
                self.reply(403)
                return
            if not self.authenticated():
                self.reply(401)
                return
            path = urlparse(self.path).path
            if path in ("/mirror/on", "/mirror/off"):
                with mirror.lock:
                    mirror.enabled = path.endswith("/on")
                self.reply(200, json.dumps({"enabled": mirror.enabled}).encode("utf-8"))
            elif path == "/device/stop":
                mirror.enqueue_command("tl stop")
                self.reply(200, json.dumps({"ok": True}).encode("utf-8"))
            elif path == "/device/diagnostics":
                mirror.enqueue_command("tl diagnostics")
                self.reply(200, json.dumps({"ok": True}).encode("utf-8"))
            else:
                self.reply(404)

    return Handler


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", required=True, help="USB serial port (e.g. /dev/cu.usbmodem111201)")
    parser.add_argument("--listen-port", type=int, default=8765, help="Local loopback HTTP port")
    parser.add_argument("--log", type=Path, help="Optional private serial log output file")
    parser.add_argument("--commands", type=Path, help="Optional private FIFO/file to inject `tl ...` commands")
    parser.add_argument("--no-browser", action="store_true", help="Do not auto-open browser tab")
    args = parser.parse_args()

    if not 1024 <= args.listen_port <= 65535:
        parser.error("--listen-port must be 1024..65535")

    mirror = Mirror(args)
    access_token = secrets.token_urlsafe(32)
    server = ThreadingHTTPServer(("127.0.0.1", args.listen_port), create_http_handler(mirror, access_token))
    worker = threading.Thread(target=mirror.run, daemon=True)
    worker.start()

    viewer_url = f"http://127.0.0.1:{server.server_port}/#token={access_token}"
    with viewer_launch_file(viewer_url) as launch:
        launch_uri = launch.as_uri()
        print(f"TouchLink screen mirror running on 127.0.0.1:{server.server_port}")
        print(f"Private launch link: {launch_uri}", flush=True)
        if not args.no_browser:
            webbrowser.open(launch_uri)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass
        finally:
            mirror.stop.set()
            server.server_close()
            worker.join(timeout=2.0)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
