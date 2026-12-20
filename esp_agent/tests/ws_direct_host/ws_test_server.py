#!/usr/bin/env python3
"""
Zero-dependency RFC 6455 WebSocket test server for isolated ws_direct.c host tests.
Speaks TouchLink device JSON-RPC 2.0 (device.register, device.heartbeat, server.draining,
action.exec) and exposes a localhost TCP JSON-line control port.
"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import json
import socket
import struct
import sys
import time
from typing import Any


WS_MAGIC = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"


def encode_ws_frame(opcode: int, payload: bytes = b"") -> bytes:
    header = bytearray([0x80 | (opcode & 0x0F)])
    n = len(payload)
    if n < 126:
        header.append(n)
    elif n < 65536:
        header.append(126)
        header.extend(struct.pack("!H", n))
    else:
        header.append(127)
        header.extend(struct.pack("!Q", n))
    return bytes(header) + payload


async def read_ws_frame(reader: asyncio.StreamReader) -> tuple[int, bytes] | None:
    try:
        b1b2 = await reader.readexactly(2)
    except asyncio.IncompleteReadError:
        return None
    b1, b2 = b1b2[0], b1b2[1]
    opcode = b1 & 0x0F
    masked = bool(b2 & 0x80)
    length = b2 & 0x7F
    if length == 126:
        length = struct.unpack("!H", await reader.readexactly(2))[0]
    elif length == 127:
        length = struct.unpack("!Q", await reader.readexactly(8))[0]
    mask_key = await reader.readexactly(4) if masked else b""
    payload = await reader.readexactly(length) if length > 0 else b""
    if masked and payload:
        payload = bytes(payload[i] ^ mask_key[i % 4] for i in range(len(payload)))
    return opcode, payload


class TestServerState:
    def __init__(self) -> None:
        self.t0 = time.monotonic()
        self.accepting = True
        self.auto_close_code = 0
        self.reject_register = False
        self.sessions: list[dict[str, Any]] = []
        self.connections_total = 0
        self.rejected_while_paused = 0
        self.register_count = 0
        self.heartbeat_count = 0
        self.close_echo_count = 0
        self.reg_ids: list[str] = []
        self.action_replies: list[dict[str, Any]] = []
        self.connect_times_ms: list[int] = []
        self.register_times_ms: list[int] = []
        self.heartbeat_times_ms: list[int] = []

    def now_ms(self) -> int:
        return int((time.monotonic() - self.t0) * 1000)


async def handle_ws_client(
    reader: asyncio.StreamReader,
    writer: asyncio.StreamWriter,
    state: TestServerState,
) -> None:
    if not state.accepting:
        state.rejected_while_paused += 1
        writer.close()
        try:
            await writer.wait_closed()
        except Exception:
            pass
        return

    try:
        raw_hdr = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), timeout=5.0)
    except Exception:
        writer.close()
        return

    lines = raw_hdr.decode("utf-8", errors="ignore").split("\r\n")
    req_line = lines[0] if lines else ""
    headers: dict[str, str] = {}
    for ln in lines[1:]:
        if ":" in ln:
            k, v = ln.split(":", 1)
            headers[k.strip().lower()] = v.strip()

    ws_key = headers.get("sec-websocket-key", "")
    if not ws_key:
        writer.write(b"HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n")
        await writer.drain()
        writer.close()
        return

    accept_val = base64.b64encode(hashlib.sha1((ws_key + WS_MAGIC).encode("ascii")).digest()).decode("ascii")
    resp = (
        "HTTP/1.1 101 Switching Protocols\r\n"
        "Upgrade: websocket\r\n"
        "Connection: Upgrade\r\n"
        f"Sec-WebSocket-Accept: {accept_val}\r\n\r\n"
    )
    writer.write(resp.encode("ascii"))
    await writer.drain()

    state.connections_total += 1
    state.connect_times_ms.append(state.now_ms())
    sess: dict[str, Any] = {
        "id": state.connections_total,
        "req_line": req_line,
        "auth": headers.get("authorization", ""),
        "writer": writer,
        "closed": False,
        "close_sent": False,
    }
    state.sessions.append(sess)

    try:
        while True:
            frame = await read_ws_frame(reader)
            if frame is None:
                break
            opcode, payload = frame
            if opcode == 0x8:  # CLOSE
                state.close_echo_count += 1
                if not sess["close_sent"]:
                    writer.write(encode_ws_frame(0x8, payload[:2]))
                    await writer.drain()
                    sess["close_sent"] = True
                break
            elif opcode == 0x9:  # PING
                writer.write(encode_ws_frame(0xA, payload))
                await writer.drain()
            elif opcode == 0x1:  # TEXT
                try:
                    msg = json.loads(payload.decode("utf-8"))
                except Exception:
                    continue
                method = msg.get("method")
                req_id = msg.get("id")
                if method == "device.register":
                    state.register_count += 1
                    state.register_times_ms.append(state.now_ms())
                    if req_id:
                        state.reg_ids.append(str(req_id))
                    if state.reject_register:
                        reply = {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32001, "message": "rejected"}}
                    else:
                        did = (msg.get("params") or {}).get("device_id", "esp_test")
                        reply = {
                            "jsonrpc": "2.0",
                            "id": req_id,
                            "result": {
                                "ok": True,
                                "device_id": did,
                                "server_protocol_version": "1.1",
                                "heartbeat_interval_sec": 15,
                            },
                        }
                    writer.write(encode_ws_frame(0x1, json.dumps(reply).encode("utf-8")))
                    await writer.drain()
                    if state.auto_close_code > 0:
                        code = state.auto_close_code
                        sess["close_sent"] = True
                        writer.write(encode_ws_frame(0x8, struct.pack("!H", code) + b"Auto close"))
                        await writer.drain()
                        await asyncio.sleep(0.05)
                        break
                elif method == "device.heartbeat":
                    state.heartbeat_count += 1
                    state.heartbeat_times_ms.append(state.now_ms())
                elif not method and req_id:
                    state.action_replies.append(msg)
    except Exception:
        pass
    finally:
        sess["closed"] = True
        if sess in state.sessions:
            state.sessions.remove(sess)
        try:
            writer.close()
            await writer.wait_closed()
        except Exception:
            pass


async def handle_control_client(
    reader: asyncio.StreamReader,
    writer: asyncio.StreamWriter,
    state: TestServerState,
) -> None:
    try:
        while True:
            line = await reader.readline()
            if not line:
                break
            req = json.loads(line.decode("utf-8"))
            cmd = req.get("cmd")
            resp: dict[str, Any] = {"ok": True}

            if cmd == "get_stats":
                resp.update({
                    "connections_total": state.connections_total,
                    "active_connections": len(state.sessions),
                    "rejected_while_paused": state.rejected_while_paused,
                    "register_count": state.register_count,
                    "heartbeat_count": state.heartbeat_count,
                    "close_echo_count": state.close_echo_count,
                    "reg_ids": state.reg_ids,
                    "action_replies": state.action_replies,
                    "connect_times_ms": state.connect_times_ms,
                    "register_times_ms": state.register_times_ms,
                    "heartbeat_times_ms": state.heartbeat_times_ms,
                    "req_lines": [s["req_line"] for s in state.sessions],
                })
            elif cmd == "reset_stats":
                state.t0 = time.monotonic()
                state.connections_total = 0
                state.rejected_while_paused = 0
                state.register_count = 0
                state.heartbeat_count = 0
                state.close_echo_count = 0
                state.reg_ids.clear()
                state.action_replies.clear()
                state.connect_times_ms.clear()
                state.register_times_ms.clear()
                state.heartbeat_times_ms.clear()
            elif cmd in ("send_draining_close", "send_close"):
                code = int(req.get("code", 1012))
                reason = str(req.get("reason", "Server shutting down"))
                for sess in list(state.sessions):
                    w = sess["writer"]
                    try:
                        if cmd == "send_draining_close":
                            draining = {"jsonrpc": "2.0", "method": "server.draining", "params": {"reason": reason}}
                            w.write(encode_ws_frame(0x1, json.dumps(draining).encode("utf-8")))
                        sess["close_sent"] = True
                        close_payload = struct.pack("!H", code) + reason.encode("utf-8")
                        w.write(encode_ws_frame(0x8, close_payload))
                        await w.drain()
                    except Exception:
                        pass
                # Give client up to 150ms to echo CLOSE, then close TCP FIN
                await asyncio.sleep(0.15)
                for sess in list(state.sessions):
                    try:
                        sess["writer"].close()
                    except Exception:
                        pass
            elif cmd == "drop_tcp":
                for sess in list(state.sessions):
                    w = sess["writer"]
                    sock = w.get_extra_info("socket")
                    if sock is not None:
                        try:
                            sock.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0))
                        except Exception:
                            pass
                    try:
                        w.close()
                    except Exception:
                        pass
            elif cmd == "pause_accept":
                state.accepting = False
            elif cmd == "resume_accept":
                state.accepting = True
            elif cmd == "set_auto_close":
                state.auto_close_code = int(req.get("code", 0))
            elif cmd == "send_action":
                act_id = str(req.get("id", "act_1"))
                method = str(req.get("method", "action.exec"))
                params = req.get("params") or {"action": {"type": "esp_tap", "x": 120, "y": 240}}
                frame = {"jsonrpc": "2.0", "id": act_id, "method": method, "params": params}
                sent = 0
                for sess in list(state.sessions):
                    try:
                        sess["writer"].write(encode_ws_frame(0x1, json.dumps(frame).encode("utf-8")))
                        await sess["writer"].drain()
                        sent += 1
                    except Exception:
                        pass
                resp["sent"] = sent
            else:
                resp = {"ok": False, "err": "unknown_cmd"}

            writer.write((json.dumps(resp) + "\n").encode("utf-8"))
            await writer.drain()
    except Exception:
        pass
    finally:
        writer.close()


async def main() -> None:
    state = TestServerState()
    ws_srv = await asyncio.start_server(lambda r, w: handle_ws_client(r, w, state), "127.0.0.1", 0)
    ctrl_srv = await asyncio.start_server(lambda r, w: handle_control_client(r, w, state), "127.0.0.1", 0)
    ws_port = ws_srv.sockets[0].getsockname()[1]
    ctrl_port = ctrl_srv.sockets[0].getsockname()[1]
    print(json.dumps({"ws_port": ws_port, "ctrl_port": ctrl_port}), flush=True)
    async with ws_srv, ctrl_srv:
        await asyncio.gather(ws_srv.serve_forever(), ctrl_srv.serve_forever())


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        sys.exit(0)
