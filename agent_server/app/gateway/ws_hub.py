from __future__ import annotations

import asyncio
import logging
import uuid
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
from typing import Any, Awaitable, Callable

from fastapi import WebSocket

logger = logging.getLogger("agent_server.ws_hub")


class RpcCallError(RuntimeError):
    def __init__(self, message: str, code: int = -32000, data: Any = None) -> None:
        super().__init__(message)
        self.code = code
        self.data = data


@dataclass
class DeviceSession:
    device_id: str
    websocket: WebSocket
    connected_at: datetime = field(default_factory=lambda: datetime.now(timezone.utc))
    last_seen: datetime = field(default_factory=lambda: datetime.now(timezone.utc))
    registered: bool = False
    pending_rpcs: dict[str, asyncio.Future[dict[str, Any]]] = field(default_factory=dict)
    send_lock: asyncio.Lock = field(default_factory=asyncio.Lock)


class DeviceWsHub:
    """Manages outbound Reverse WebSocket connections from Android device nodes."""

    def __init__(self) -> None:
        self._sessions: dict[str, DeviceSession] = {}
        self._lock = asyncio.Lock()
        self.on_event: Callable[[str, str, dict[str, Any]], Awaitable[None]] | None = None

    async def attach(self, device_id: str, websocket: WebSocket) -> DeviceSession:
        async with self._lock:
            old = self._sessions.pop(device_id, None)
            if old is not None:
                self._fail_pending(old, "Replaced by new WebSocket connection")
                try:
                    await old.websocket.close(code=1000, reason="Replaced by newer connection")
                except Exception:
                    pass
            sess = DeviceSession(device_id=device_id, websocket=websocket)
            self._sessions[device_id] = sess
            return sess

    async def detach(self, device_id: str, session: DeviceSession) -> None:
        async with self._lock:
            current = self._sessions.get(device_id)
            if current is session:
                self._sessions.pop(device_id, None)
            self._fail_pending(session, "Device disconnected")

    def is_connected(self, device_id: str) -> bool:
        sess = self._sessions.get(device_id)
        return sess is not None and sess.registered

    def connected_device_ids(self) -> list[str]:
        return [did for did, s in self._sessions.items() if s.registered]

    def mark_registered(self, device_id: str) -> None:
        sess = self._sessions.get(device_id)
        if sess is not None:
            sess.registered = True
            sess.last_seen = datetime.now(timezone.utc)

    def touch(self, device_id: str) -> None:
        sess = self._sessions.get(device_id)
        if sess is not None:
            sess.last_seen = datetime.now(timezone.utc)

    async def send_raw(self, device_id: str, payload: dict[str, Any]) -> None:
        sess = self._sessions.get(device_id)
        if sess is None:
            raise RpcCallError(f"Device {device_id} not connected", code=-32010)
        async with sess.send_lock:
            await sess.websocket.send_json(payload)

    async def call_rpc(
        self,
        device_id: str,
        method: str,
        params: dict[str, Any] | None = None,
        timeout: float = 35.0,
    ) -> dict[str, Any]:
        sess = self._sessions.get(device_id)
        if sess is None or not sess.registered:
            raise RpcCallError(f"Device {device_id} is offline", code=-32010)

        req_id = f"rpc_{uuid.uuid4().hex[:12]}"
        loop = asyncio.get_running_loop()
        fut: asyncio.Future[dict[str, Any]] = loop.create_future()
        sess.pending_rpcs[req_id] = fut

        frame = {
            "jsonrpc": "2.0",
            "id": req_id,
            "method": method,
            "params": params or {},
        }
        try:
            async with sess.send_lock:
                await sess.websocket.send_json(frame)
            return await asyncio.wait_for(fut, timeout=timeout)
        except asyncio.TimeoutError as exc:
            raise RpcCallError(f"RPC {method} timed out after {timeout}s", code=-32008) from exc
        finally:
            sess.pending_rpcs.pop(req_id, None)

    def resolve_response(self, device_id: str, frame: dict[str, Any]) -> bool:
        sess = self._sessions.get(device_id)
        if sess is None:
            return False
        req_id = frame.get("id")
        if not req_id or req_id not in sess.pending_rpcs:
            return False
        fut = sess.pending_rpcs.pop(req_id)
        if fut.done():
            return True
        if "error" in frame and frame["error"]:
            err = frame["error"]
            fut.set_exception(
                RpcCallError(
                    message=str(err.get("message", "Device RPC error")),
                    code=int(err.get("code", -32000)),
                    data=err.get("data"),
                )
            )
        else:
            fut.set_result(frame.get("result") or {})
        return True

    def find_stale_devices(self, timeout_sec: int) -> list[str]:
        cutoff = datetime.now(timezone.utc) - timedelta(seconds=timeout_sec)
        return [did for did, s in self._sessions.items() if s.last_seen < cutoff]

    @staticmethod
    def _fail_pending(sess: DeviceSession, reason: str) -> None:
        for fut in list(sess.pending_rpcs.values()):
            if not fut.done():
                fut.set_exception(RpcCallError(reason, code=-32010))
        sess.pending_rpcs.clear()
