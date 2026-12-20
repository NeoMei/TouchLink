from __future__ import annotations

import asyncio
import logging
import time
import uuid
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
from typing import Any, Awaitable, Callable

from fastapi import WebSocket

from app.config import settings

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
    authenticated: bool = True
    auth_token_hash: str = ""
    supports_wechat_managed_profile: bool = False
    monitor_platform: str = ""
    monitor_version: str = ""
    monitor_battery: int = -1
    monitor_due: float = 0.0
    usage_last_at: dict[str, int] = field(default_factory=dict)
    paused: bool = False
    protocol_version: str = "1.0"
    supported_methods: list[str] = field(default_factory=list)
    firmware_version: str = ""
    reset_reason: str = ""
    min_free_heap: int = -1
    uptime_s: int = -1
    rssi: int = 0
    last_db_flush_mono: float = 0.0
    last_flushed_snapshot: tuple[Any, ...] = field(default_factory=tuple)
    pending_rpcs: dict[str, asyncio.Future[dict[str, Any]]] = field(default_factory=dict)
    send_lock: asyncio.Lock = field(default_factory=asyncio.Lock)


class DeviceWsHub:
    """Manages outbound Reverse WebSocket connections from Android & ESP32 device nodes."""

    def __init__(self) -> None:
        self._sessions: dict[str, DeviceSession] = {}
        self._lock = asyncio.Lock()
        self._reconnect_events: dict[str, asyncio.Event] = {}
        self.on_event: Callable[[str, str, dict[str, Any]], Awaitable[None]] | None = None
        self.on_feature: Callable[[DeviceSession, str], None] | None = None
        self.on_usage: Callable[[DeviceSession, object], None] | None = None

        # Runtime observability counters
        self.rpc_total: int = 0
        self.rpc_errors: int = 0
        self.rpc_timeouts: int = 0
        self.frames_rejected: int = 0

    async def attach(
        self,
        device_id: str,
        websocket: WebSocket,
        *,
        authenticated: bool = True,
        auth_token_hash: str = "",
    ) -> DeviceSession:
        async with self._lock:
            old = self._sessions.pop(device_id, None)
            if old is not None:
                self._fail_pending(old, "Replaced by new WebSocket connection")
                try:
                    await asyncio.wait_for(
                        old.websocket.close(code=1000, reason="Replaced by newer connection"),
                        timeout=3.0,
                    )
                except Exception:
                    pass
            sess = DeviceSession(
                device_id=device_id,
                websocket=websocket,
                authenticated=authenticated,
                auth_token_hash=auth_token_hash,
            )
            self._sessions[device_id] = sess
            return sess

    async def detach(self, device_id: str, session: DeviceSession) -> bool:
        """Detaches session only if it is still the active one. Returns True if detached as current."""
        async with self._lock:
            current = self._sessions.get(device_id)
            was_current = current is session
            if was_current:
                self._sessions.pop(device_id, None)
                ev = self._reconnect_events.get(device_id)
                if ev is not None:
                    ev.clear()
            self._fail_pending(session, "Device disconnected")
            return was_current

    def get_session(self, device_id: str) -> DeviceSession | None:
        return self._sessions.get(device_id)

    def record_feature(self, device_id: str, name: str) -> None:
        session = self.get_session(device_id)
        if self.on_feature and session and session.registered:
            try:
                self.on_feature(session, name)
            except Exception:
                # Diagnostics must never change the result of a task or device command.
                logger.warning("Skipped device feature count")

    def is_connected(self, device_id: str) -> bool:
        sess = self._sessions.get(device_id)
        return sess is not None and sess.registered

    def is_paused(self, device_id: str) -> bool:
        sess = self._sessions.get(device_id)
        return sess is not None and sess.paused

    def set_paused(self, device_id: str, paused: bool) -> None:
        sess = self._sessions.get(device_id)
        if sess is not None:
            sess.paused = paused

    def connected_device_ids(self) -> list[str]:
        return [did for did, s in self._sessions.items() if s.registered]

    def mark_registered(
        self,
        device_id: str,
        *,
        protocol_version: str = "1.0",
        supported_methods: list[str] | None = None,
        firmware_version: str = "",
        reset_reason: str = "",
        min_free_heap: int = -1,
        supports_wechat_managed_profile: bool | None = None,
        session: DeviceSession | None = None,
    ) -> bool:
        sess = self._sessions.get(device_id)
        if sess is None or (session is not None and sess is not session):
            return False
        sess.registered = True
        if supports_wechat_managed_profile is not None:
            sess.supports_wechat_managed_profile = bool(supports_wechat_managed_profile)
        sess.protocol_version = protocol_version or "1.0"
        if supported_methods is not None:
            sess.supported_methods = list(supported_methods)
        sess.firmware_version = firmware_version
        sess.reset_reason = reset_reason
        sess.min_free_heap = min_free_heap
        sess.last_seen = datetime.now(timezone.utc)
        sess.last_db_flush_mono = time.monotonic()
        ev = self._reconnect_events.get(device_id)
        if ev is not None:
            ev.set()
        return True

    async def wait_for_reconnect(self, device_id: str, timeout_sec: float) -> bool:
        """Waits up to timeout_sec for device_id to reconnect and finish registration."""
        if self.is_connected(device_id):
            return True
        if timeout_sec <= 0:
            return False
        ev = self._reconnect_events.setdefault(device_id, asyncio.Event())
        ev.clear()
        if self.is_connected(device_id):
            return True
        try:
            await asyncio.wait_for(ev.wait(), timeout=timeout_sec)
            return self.is_connected(device_id)
        except asyncio.TimeoutError:
            return False

    def touch(self, device_id: str, *, session: DeviceSession | None = None) -> None:
        sess = self._sessions.get(device_id)
        if sess is not None and (session is None or sess is session):
            sess.last_seen = datetime.now(timezone.utc)

    async def send_session_raw(
        self,
        session: DeviceSession,
        payload: dict[str, Any],
        *,
        require_registered: bool = False,
        timeout: float | None = None,
    ) -> bool:
        if self._sessions.get(session.device_id) is not session:
            return False
        if not session.authenticated or (require_registered and not session.registered):
            return False
        send_timeout = timeout if timeout is not None else settings.ws_send_timeout_sec
        try:
            async with session.send_lock:
                if self._sessions.get(session.device_id) is not session:
                    return False
                if not session.authenticated or (require_registered and not session.registered):
                    return False
                await asyncio.wait_for(session.websocket.send_json(payload), timeout=send_timeout)
            return True
        except asyncio.TimeoutError as exc:
            self.rpc_timeouts += 1
            logger.warning("WS send timed out for device %s after %.1fs; closing socket", session.device_id, send_timeout)
            try:
                await session.websocket.close(code=4408, reason="Send timeout")
            except Exception:
                pass
            raise RpcCallError(f"Device {session.device_id} send timed out", code=-32010) from exc

    async def send_raw(self, device_id: str, payload: dict[str, Any], timeout: float | None = None) -> None:
        sess = self._sessions.get(device_id)
        if sess is None:
            raise RpcCallError(f"Device {device_id} not connected", code=-32010)
        send_timeout = timeout if timeout is not None else settings.ws_send_timeout_sec
        try:
            async with sess.send_lock:
                await asyncio.wait_for(sess.websocket.send_json(payload), timeout=send_timeout)
        except asyncio.TimeoutError as exc:
            self.rpc_timeouts += 1
            logger.warning("WS send timed out for device %s after %.1fs; closing socket", device_id, send_timeout)
            try:
                await sess.websocket.close(code=4408, reason="Send timeout")
            except Exception:
                pass
            raise RpcCallError(f"Device {device_id} send timed out", code=-32010) from exc

    async def call_rpc(
        self,
        device_id: str,
        method: str,
        params: dict[str, Any] | None = None,
        timeout: float = 35.0,
    ) -> dict[str, Any]:
        sess = self._sessions.get(device_id)
        if sess is None or not sess.registered:
            self.rpc_errors += 1
            raise RpcCallError(f"Device {device_id} is offline", code=-32010)

        self.rpc_total += 1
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
                await asyncio.wait_for(
                    sess.websocket.send_json(frame),
                    timeout=min(timeout, settings.ws_send_timeout_sec),
                )
            return await asyncio.wait_for(fut, timeout=timeout)
        except asyncio.TimeoutError as exc:
            self.rpc_timeouts += 1
            self.rpc_errors += 1
            raise RpcCallError(f"RPC {method} timed out after {timeout}s", code=-32008) from exc
        except RpcCallError:
            self.rpc_errors += 1
            raise
        except Exception as exc:
            self.rpc_errors += 1
            raise RpcCallError(f"RPC {method} transport error: {exc}", code=-32010) from exc
        finally:
            sess.pending_rpcs.pop(req_id, None)

    def resolve_response(self, device_id: str, frame: dict[str, Any], *, session: DeviceSession | None = None) -> bool:
        sess = self._sessions.get(device_id)
        if sess is None or (session is not None and sess is not session):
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

    async def close_stale_devices(self, timeout_sec: int) -> list[str]:
        """Actively closes and detaches zombie WebSocket connections past heartbeat timeout."""
        stale_ids = self.find_stale_devices(timeout_sec)
        closed: list[str] = []
        for did in stale_ids:
            sess = self._sessions.get(did)
            if sess is None:
                continue
            await self.detach(did, sess)
            try:
                await asyncio.wait_for(
                    sess.websocket.close(code=4408, reason="Heartbeat timeout"),
                    timeout=3.0,
                )
            except Exception:
                pass
            closed.append(did)
            logger.warning("Closed stale WebSocket for device %s (heartbeat timeout %ds)", did, timeout_sec)
        return closed

    async def broadcast_draining(self, reason: str = "Server shutting down") -> None:
        """Notifies connected devices so they can cleanly reconnect to another gateway instance."""
        for did, sess in list(self._sessions.items()):
            try:
                async with sess.send_lock:
                    await asyncio.wait_for(
                        sess.websocket.send_json(
                            {"jsonrpc": "2.0", "method": "server.draining", "params": {"reason": reason}}
                        ),
                        timeout=2.0,
                    )
                await asyncio.wait_for(sess.websocket.close(code=1012, reason=reason), timeout=2.0)
            except Exception:
                pass

    def metrics_snapshot(self) -> dict[str, Any]:
        return {
            "connected_total": len(self._sessions),
            "registered_total": len(self.connected_device_ids()),
            "paused_total": sum(1 for s in self._sessions.values() if s.paused),
            "rpc_total": self.rpc_total,
            "rpc_errors": self.rpc_errors,
            "rpc_timeouts": self.rpc_timeouts,
            "frames_rejected": self.frames_rejected,
        }

    @staticmethod
    def _fail_pending(sess: DeviceSession, reason: str) -> None:
        for fut in list(sess.pending_rpcs.values()):
            if not fut.done():
                fut.set_exception(RpcCallError(reason, code=-32010))
        sess.pending_rpcs.clear()
