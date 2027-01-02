from __future__ import annotations

import asyncio
from collections import deque
import contextvars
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
    registered_tasks: tuple[str, ...] = ()
    capabilities: list[str] = field(default_factory=list)
    firmware_version: str = ""
    reset_reason: str = ""
    min_free_heap: int = -1
    largest_dma_block: int = -1
    psram_free: int = -1
    wifi_channel: int = 0
    wifi_disconnects: int = 0
    cmd_executed: int = -1
    cmd_errors: int = -1
    cmd_max_us: int = -1
    uptime_s: int = -1
    rssi: int = 0
    reception_mono: float = 0.0
    reception: dict[str, Any] = field(default_factory=dict)
    last_db_flush_mono: float = 0.0
    last_flushed_snapshot: tuple[Any, ...] = field(default_factory=tuple)
    pending_rpcs: dict[str, asyncio.Future[dict[str, Any]]] = field(default_factory=dict)
    send_lock: asyncio.Lock = field(default_factory=asyncio.Lock)
    registered_readers: tuple[str, ...] = ()
    login_registration_valid: bool = False
    owner_registration_valid: bool = False
    dispatch_registration_valid: bool = False
    login_cancel_params: dict[str, Any] | None = None
    login_command_lock: asyncio.Lock = field(default_factory=asyncio.Lock)
    ws_session_id: str = field(default_factory=lambda: uuid.uuid4().hex)
    # Last human-confirmable MCP block, scoped to the live connection. Gone on reconnect.
    pending_mcp_action: tuple[str, str, dict[str, Any]] | None = None
    wechat_login_verifications: dict[str, dict[str, Any]] = field(default_factory=dict)
    wechat_contact_verifications: dict[str, dict[str, Any]] = field(default_factory=dict)
    superseded_contact_verifications: dict[str, dict[str, Any]] = field(default_factory=dict)
    event_queue: asyncio.Queue[Callable[[], Awaitable[None]]] | None = None
    event_worker_task: asyncio.Task[None] | None = None
    verify_queue: asyncio.Queue[tuple[int, Callable[[], Awaitable[None]]]] | None = None
    verify_worker_task: asyncio.Task[None] | None = None
    verify_seq: int = 0
    verify_done_events: dict[int, asyncio.Event] = field(default_factory=dict)
    follow_wake_pending: dict[tuple[str, str, str], dict[str, Any]] = field(default_factory=dict)
    follow_wake_scheduled: bool = False
    follow_wake_task: asyncio.Task[None] | None = None
    follow_wake_recent_ts: deque[float] = field(default_factory=deque)
    follow_wake_last_target: tuple[str, str, str] | None = None
    follow_wake_last_at_mono: float = 0.0
    closed: bool = False


_ACTIVE_WS_WORKER_SESSION: contextvars.ContextVar[tuple[str, str] | None] = contextvars.ContextVar(
    "active_ws_worker_session", default=None
)


DEFAULT_CONTACT_VERIFICATION_TTL_SEC: int | None = None
MAX_SUPERSEDED_CONTACT_VERIFICATIONS_PER_DEVICE = 64


@dataclass
class _DeviceVerificationStore:
    auth_token_hash: str = ""
    wechat_login_verifications: dict[str, dict[str, Any]] = field(default_factory=dict)
    wechat_contact_verifications: dict[str, dict[str, Any]] = field(default_factory=dict)
    superseded_contact_verifications: dict[str, dict[str, Any]] = field(default_factory=dict)


class DeviceWsHub:
    """Manages outbound Reverse WebSocket connections from Android & ESP32 device nodes."""

    def __init__(self, *, now_fn: Callable[[], datetime] | None = None) -> None:
        self._sessions: dict[str, DeviceSession] = {}
        self._device_verifications: dict[str, _DeviceVerificationStore] = {}
        self._lock = asyncio.Lock()
        self._reconnect_events: dict[str, asyncio.Event] = {}
        self._now_fn = now_fn
        self.on_event: Callable[[str, str, dict[str, Any]], Awaitable[None]] | None = None
        self.on_feature: Callable[[DeviceSession, str], None] | None = None
        self.on_usage: Callable[[DeviceSession, object], None] | None = None

        # Runtime observability counters
        self.rpc_total: int = 0
        self.rpc_errors: int = 0
        self.rpc_timeouts: int = 0
        self.frames_rejected: int = 0

    def _get_or_create_verification_store(
        self,
        device_id: str,
        *,
        authenticated: bool = True,
        auth_token_hash: str = "",
    ) -> _DeviceVerificationStore:
        store = self._device_verifications.get(device_id)
        if store is None:
            store = _DeviceVerificationStore(auth_token_hash=auth_token_hash)
            self._device_verifications[device_id] = store
            return store
        if not authenticated or (
            store.auth_token_hash
            and auth_token_hash
            and store.auth_token_hash != auth_token_hash
        ):
            self._clear_store_verifications(store)
        if auth_token_hash:
            store.auth_token_hash = auth_token_hash
        return store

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
                self._stop_session_worker(old)
                self._fail_pending(old, "Replaced by new WebSocket connection")
                try:
                    await asyncio.wait_for(
                        old.websocket.close(code=1000, reason="Replaced by newer connection"),
                        timeout=3.0,
                    )
                except Exception:
                    pass
            store = self._get_or_create_verification_store(
                device_id,
                authenticated=authenticated,
                auth_token_hash=auth_token_hash,
            )
            sess = DeviceSession(
                device_id=device_id,
                websocket=websocket,
                authenticated=authenticated,
                auth_token_hash=auth_token_hash,
                wechat_login_verifications=store.wechat_login_verifications,
                wechat_contact_verifications=store.wechat_contact_verifications,
                superseded_contact_verifications=store.superseded_contact_verifications,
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
            self._stop_session_worker(session)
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
        capabilities: list[str] | None = None,
        firmware_version: str = "",
        reset_reason: str = "",
        min_free_heap: int = -1,
        largest_dma_block: int = -1,
        psram_free: int = -1,
        wifi_channel: int = 0,
        wifi_disconnects: int = 0,
        cmd_executed: int = -1,
        cmd_errors: int = -1,
        cmd_max_us: int = -1,
        supports_wechat_managed_profile: bool | None = None,
        session: DeviceSession | None = None,
        wake_waiters: bool = True,
    ) -> bool:
        sess = self._sessions.get(device_id)
        if sess is None or sess.closed or (session is not None and sess is not session):
            return False
        sess.registered = True
        if supports_wechat_managed_profile is not None:
            sess.supports_wechat_managed_profile = bool(supports_wechat_managed_profile)
        sess.protocol_version = protocol_version or "1.0"
        if supported_methods is not None:
            sess.supported_methods = list(supported_methods)
        if capabilities is not None:
            sess.capabilities = list(capabilities)
        sess.firmware_version = firmware_version
        sess.reset_reason = reset_reason
        sess.min_free_heap = min_free_heap
        sess.largest_dma_block = largest_dma_block
        sess.psram_free = psram_free
        sess.wifi_channel = wifi_channel
        sess.wifi_disconnects = wifi_disconnects
        sess.cmd_executed = cmd_executed
        sess.cmd_errors = cmd_errors
        sess.cmd_max_us = cmd_max_us
        sess.last_seen = datetime.now(timezone.utc)
        sess.last_db_flush_mono = time.monotonic()
        if wake_waiters:
            ev = self._reconnect_events.get(device_id)
            if ev is not None:
                ev.set()
        return True

    def notify_reconnected(self, device_id: str, *, session: DeviceSession | None = None) -> None:
        sess = self._sessions.get(device_id)
        if sess is None or sess.closed or not sess.registered or (session is not None and sess is not session):
            return
        ev = self._reconnect_events.get(device_id)
        if ev is not None:
            ev.set()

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

    @staticmethod
    def _stop_session_worker(sess: DeviceSession) -> None:
        sess.closed = True
        q = sess.event_queue
        if q is not None:
            while not q.empty():
                try:
                    q.get_nowait()
                    q.task_done()
                except asyncio.QueueEmpty:
                    break
        task = sess.event_worker_task
        sess.event_worker_task = None
        if task is not None and not task.done():
            task.cancel()
        vq = sess.verify_queue
        if vq is not None:
            while not vq.empty():
                try:
                    vq.get_nowait()
                    vq.task_done()
                except asyncio.QueueEmpty:
                    break
        vtask = sess.verify_worker_task
        sess.verify_worker_task = None
        if vtask is not None and not vtask.done():
            vtask.cancel()
        for ev in sess.verify_done_events.values():
            ev.set()
        sess.verify_done_events.clear()
        sess.follow_wake_pending.clear()
        sess.follow_wake_scheduled = False
        ftask = sess.follow_wake_task
        sess.follow_wake_task = None
        if ftask is not None and not ftask.done():
            ftask.cancel()
        sess.follow_wake_recent_ts.clear()
        sess.follow_wake_last_target = None
        sess.follow_wake_last_at_mono = 0.0

    def _resolve_active_session(
        self,
        device_id: str,
        session: DeviceSession | None = None,
    ) -> DeviceSession | None:
        current = self._sessions.get(device_id)
        if session is not None:
            if session.closed or current is not session:
                return None
            return session
        worker_ctx = _ACTIVE_WS_WORKER_SESSION.get()
        if worker_ctx is not None and worker_ctx[0] == device_id:
            if current is None or current.closed or current.ws_session_id != worker_ctx[1]:
                return None
        if current is None or current.closed:
            return None
        return current

    def enqueue_session_job(
        self,
        device_id: str,
        session: DeviceSession,
        job_factory: Callable[[], Awaitable[None]],
    ) -> bool:
        if session.closed or self._sessions.get(device_id) is not session:
            return False
        if session.event_queue is None:
            session.event_queue = asyncio.Queue()
        if session.event_worker_task is None or session.event_worker_task.done():
            q = session.event_queue

            async def _worker() -> None:
                while True:
                    fn = await q.get()
                    if session.closed or self._sessions.get(device_id) is not session:
                        q.task_done()
                        break
                    token = _ACTIVE_WS_WORKER_SESSION.set((device_id, session.ws_session_id))
                    try:
                        await fn()
                    except asyncio.CancelledError:
                        raise
                    except Exception as exc:
                        logger.warning(
                            "Ordered session job failed for device %s (error_code=ORDERED_SESSION_JOB_ERROR, exc_type=%s)",
                            device_id,
                            type(exc).__name__,
                        )
                    finally:
                        _ACTIVE_WS_WORKER_SESSION.reset(token)
                        q.task_done()

            session.event_worker_task = asyncio.create_task(_worker(), name=f"ws-ordered-{device_id}")
        wait_ev = session.verify_done_events.get(session.verify_seq) if session.verify_seq else None
        if wait_ev is not None:
            async def _barrier_job() -> None:
                await wait_ev.wait()
                if session.closed or self._sessions.get(device_id) is not session:
                    return
                await job_factory()

            session.event_queue.put_nowait(_barrier_job)
        else:
            session.event_queue.put_nowait(job_factory)
        return True

    def schedule_follow_wake_job(
        self,
        device_id: str,
        session: DeviceSession,
        job_factory: Callable[[], Awaitable[None]],
    ) -> bool:
        if session.closed or self._sessions.get(device_id) is not session:
            return False
        if session.follow_wake_task is not None and not session.follow_wake_task.done():
            return True

        async def _run_follow_worker() -> None:
            token = _ACTIVE_WS_WORKER_SESSION.set((device_id, session.ws_session_id))
            try:
                await job_factory()
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                logger.warning(
                    "Follow wake worker failed for device %s (error_code=FOLLOW_WAKE_WORKER_ERROR, exc_type=%s)",
                    device_id,
                    type(exc).__name__,
                )
            finally:
                _ACTIVE_WS_WORKER_SESSION.reset(token)
                if session.follow_wake_task is asyncio.current_task():
                    session.follow_wake_task = None

        session.follow_wake_task = asyncio.create_task(
            _run_follow_worker(),
            name=f"ws-follow-wake-{device_id}",
        )
        return True

    def enqueue_contact_verify_job(
        self,
        device_id: str,
        session: DeviceSession,
        job_factory: Callable[[], Awaitable[None]],
    ) -> bool:
        if session.closed or self._sessions.get(device_id) is not session:
            return False
        if session.verify_queue is None:
            session.verify_queue = asyncio.Queue()
        if session.verify_worker_task is None or session.verify_worker_task.done():
            vq = session.verify_queue

            async def _verify_worker() -> None:
                while True:
                    seq_no, fn = await vq.get()
                    ev = session.verify_done_events.get(seq_no)
                    if session.closed or self._sessions.get(device_id) is not session:
                        if ev is not None:
                            ev.set()
                        session.verify_done_events.pop(seq_no, None)
                        vq.task_done()
                        break
                    token = _ACTIVE_WS_WORKER_SESSION.set((device_id, session.ws_session_id))
                    try:
                        await fn()
                    except asyncio.CancelledError:
                        raise
                    except Exception as exc:
                        logger.warning(
                            "Ordered verify job failed for device %s (error_code=ORDERED_VERIFY_JOB_ERROR, exc_type=%s)",
                            device_id,
                            type(exc).__name__,
                        )
                    finally:
                        _ACTIVE_WS_WORKER_SESSION.reset(token)
                        if ev is not None:
                            ev.set()
                        session.verify_done_events.pop(seq_no, None)
                        vq.task_done()

            session.verify_worker_task = asyncio.create_task(_verify_worker(), name=f"ws-verify-{device_id}")
        session.verify_seq += 1
        seq_no = session.verify_seq
        session.verify_done_events[seq_no] = asyncio.Event()
        session.verify_queue.put_nowait((seq_no, job_factory))
        return True

    def _now(self) -> datetime:
        return self._now_fn() if self._now_fn is not None else datetime.now(timezone.utc)

    @staticmethod
    def _clear_store_verifications(
        target: DeviceSession | _DeviceVerificationStore,
        *,
        subscription_id: str | None = None,
        live_role: str | None = None,
    ) -> None:
        if live_role is not None:
            stale_ids = [
                cid
                for cid, item in target.wechat_contact_verifications.items()
                if (subscription_id is None or item.get("subscription_id") == subscription_id)
                and item.get("live_role") == live_role
            ]
            for cid in stale_ids:
                target.wechat_contact_verifications.pop(cid, None)
            stale_sup = [
                old_cid
                for old_cid, item in target.superseded_contact_verifications.items()
                if not isinstance(item, dict)
                or (
                    (subscription_id is None or item.get("subscription_id") == subscription_id)
                    and item.get("live_role") == live_role
                )
            ]
            for old_cid in stale_sup:
                target.superseded_contact_verifications.pop(old_cid, None)
            return
        if subscription_id is None:
            target.wechat_login_verifications.clear()
            target.wechat_contact_verifications.clear()
            target.superseded_contact_verifications.clear()
            return
        target.wechat_login_verifications.pop(subscription_id, None)
        stale_ids = [
            cid
            for cid, item in target.wechat_contact_verifications.items()
            if item.get("subscription_id") == subscription_id
        ]
        for cid in stale_ids:
            target.wechat_contact_verifications.pop(cid, None)
        stale_sup = [
            old_cid
            for old_cid, item in target.superseded_contact_verifications.items()
            if not isinstance(item, dict) or item.get("subscription_id") == subscription_id
        ]
        for old_cid in stale_sup:
            target.superseded_contact_verifications.pop(old_cid, None)

    @classmethod
    def _clear_session_verifications(
        cls,
        sess: DeviceSession,
        *,
        subscription_id: str | None = None,
        live_role: str | None = None,
    ) -> None:
        cls._clear_store_verifications(
            sess,
            subscription_id=subscription_id,
            live_role=live_role,
        )

    @staticmethod
    def _prune_expired_verifications(sess: DeviceSession, now: datetime) -> None:
        expired_subs = [
            sid
            for sid, item in sess.wechat_login_verifications.items()
            if isinstance(item.get("expires_at"), datetime) and item["expires_at"] <= now
        ]
        for sid in expired_subs:
            sess.wechat_login_verifications.pop(sid, None)
        expired_cids = [
            cid
            for cid, item in sess.wechat_contact_verifications.items()
            if isinstance(item.get("expires_at"), datetime) and item["expires_at"] <= now
        ]
        for cid in expired_cids:
            sess.wechat_contact_verifications.pop(cid, None)
        expired_sup = [
            old_cid
            for old_cid, item in sess.superseded_contact_verifications.items()
            if not isinstance(item, dict)
            or (
                item.get("expires_at") is not None
                and (not isinstance(item.get("expires_at"), datetime) or item["expires_at"] <= now)
            )
            or item.get("device_id") != sess.device_id
        ]
        for old_cid in expired_sup:
            sess.superseded_contact_verifications.pop(old_cid, None)
        while sess.superseded_contact_verifications:
            dead_sup = [
                old_cid
                for old_cid, item in sess.superseded_contact_verifications.items()
                if item.get("target_id") not in sess.wechat_contact_verifications
                and item.get("target_id") not in sess.superseded_contact_verifications
            ]
            if not dead_sup:
                break
            for old_cid in dead_sup:
                sess.superseded_contact_verifications.pop(old_cid, None)

    def clear_wechat_verifications(
        self,
        device_id: str | None = None,
        *,
        subscription_id: str | None = None,
        live_role: str | None = None,
    ) -> None:
        stores: list[DeviceSession | _DeviceVerificationStore] = []
        if device_id:
            store = self._device_verifications.get(device_id)
            if store is not None:
                stores.append(store)
            sess = self._sessions.get(device_id)
            if sess is not None and sess.wechat_contact_verifications is not (
                store.wechat_contact_verifications if store is not None else None
            ):
                stores.append(sess)
        else:
            seen_ids: set[int] = set()
            for store in self._device_verifications.values():
                seen_ids.add(id(store.wechat_contact_verifications))
                stores.append(store)
            for sess in self._sessions.values():
                if id(sess.wechat_contact_verifications) not in seen_ids:
                    stores.append(sess)
        for target in stores:
            self._clear_store_verifications(
                target,
                subscription_id=subscription_id,
                live_role=live_role,
            )

    def restore_permanent_wechat_verifications(
        self,
        device_id: str,
        *,
        subscription_id: str,
        binding_version: int,
        verified_wechat_id: str,
        wechat_clone_slot: str = "primary",
        login_source_proof: str = "media_projection_contact_profile",
        login_verified_at: datetime | None = None,
        contacts: list[dict[str, Any]] | None = None,
    ) -> int:
        if not device_id or not subscription_id or int(binding_version or 0) <= 0 or not verified_wechat_id:
            return 0
        sess = self._sessions.get(device_id)
        store = self._get_or_create_verification_store(
            device_id,
            authenticated=sess.authenticated if sess is not None else True,
            auth_token_hash=sess.auth_token_hash if sess is not None else "",
        )
        now = self._now()
        ws_sid = sess.ws_session_id if sess is not None else ""
        existing_login = store.wechat_login_verifications.get(subscription_id)
        if (
            existing_login is None
            or int(existing_login.get("binding_version") or 0) < int(binding_version)
            or existing_login.get("verified_wechat_id") != verified_wechat_id
        ):
            store.wechat_login_verifications[subscription_id] = {
                "subscription_id": subscription_id,
                "device_id": device_id,
                "ws_session_id": ws_sid,
                "binding_version": int(binding_version),
                "verified_wechat_id": verified_wechat_id,
                "wechat_clone_slot": wechat_clone_slot,
                "source_proof": login_source_proof,
                "verified_at": login_verified_at or now,
                "expires_at": None,
            }

        restored_count = 0
        for item in contacts or []:
            if not isinstance(item, dict):
                continue
            ctv_id = str(item.get("contact_verification_id") or "").strip()
            stable_id = str(item.get("stable_contact_id") or "").strip()
            display_name = str(item.get("contact_display_name") or "").strip()
            live_role = str(item.get("live_role") or "").strip()
            source_proof = str(item.get("source_proof") or "").strip()
            if not ctv_id or not stable_id or not display_name or live_role not in ("customer", "operator"):
                continue
            has_newer = any(
                existing.get("subscription_id") == subscription_id
                and int(existing.get("binding_version") or 0) == int(binding_version)
                and existing.get("verified_wechat_id") == verified_wechat_id
                and existing.get("live_role") == live_role
                and existing.get("stable_contact_id") == stable_id
                for existing in store.wechat_contact_verifications.values()
            )
            if has_newer:
                continue
            verified_at = item.get("verified_at")
            if not isinstance(verified_at, datetime):
                verified_at = login_verified_at or now
            store.wechat_contact_verifications[ctv_id] = {
                "contact_verification_id": ctv_id,
                "subscription_id": subscription_id,
                "device_id": device_id,
                "ws_session_id": ws_sid,
                "binding_version": int(binding_version),
                "verified_wechat_id": verified_wechat_id,
                "wechat_clone_slot": wechat_clone_slot,
                "stable_contact_id": stable_id,
                "contact_display_name": display_name,
                "live_role": live_role,
                "source_proof": source_proof,
                "dedupe_key": str(item.get("dedupe_key") or ""),
                "verified_at": verified_at,
                "expires_at": None,
            }
            restored_count += 1
        return restored_count

    def record_wechat_contact_verification(
        self,
        device_id: str,
        *,
        subscription_id: str,
        binding_version: int,
        verified_wechat_id: str,
        wechat_clone_slot: str,
        stable_contact_id: str,
        contact_display_name: str,
        live_role: str,
        source_proof: str,
        dedupe_key: str = "",
        ttl_sec: int | None = DEFAULT_CONTACT_VERIFICATION_TTL_SEC,
        reuse_on_same_dedupe: bool = False,
    ) -> dict[str, Any] | None:
        sess = self._sessions.get(device_id)
        if sess is None or not sess.registered:
            return None
        now = self._now()
        self._prune_expired_verifications(sess, now)
        exp = now + timedelta(seconds=max(1, int(ttl_sec))) if (ttl_sec is not None and int(ttl_sec) > 0) else None

        sess.wechat_login_verifications[subscription_id] = {
            "subscription_id": subscription_id,
            "device_id": device_id,
            "ws_session_id": sess.ws_session_id,
            "binding_version": int(binding_version),
            "verified_wechat_id": verified_wechat_id,
            "wechat_clone_slot": wechat_clone_slot,
            "source_proof": source_proof,
            "verified_at": now,
            "expires_at": exp,
        }

        if reuse_on_same_dedupe and dedupe_key:
            for existing in sess.wechat_contact_verifications.values():
                if (
                    existing.get("subscription_id") == subscription_id
                    and int(existing.get("binding_version") or 0) == int(binding_version)
                    and existing.get("verified_wechat_id") == verified_wechat_id
                    and existing.get("wechat_clone_slot") == wechat_clone_slot
                    and existing.get("stable_contact_id") == stable_contact_id
                    and existing.get("contact_display_name") == contact_display_name
                    and existing.get("live_role") == live_role
                    and existing.get("source_proof") == source_proof
                    and existing.get("dedupe_key") == dedupe_key
                ):
                    existing["verified_at"] = now
                    existing["expires_at"] = exp
                    existing["ws_session_id"] = sess.ws_session_id
                    return dict(existing)

        stale_same_contact = [
            cid
            for cid, item in sess.wechat_contact_verifications.items()
            if item.get("subscription_id") == subscription_id
            and item.get("live_role") == live_role
            and item.get("stable_contact_id") == stable_contact_id
        ]
        ctv_id = f"ctv_{uuid.uuid4().hex[:20]}"
        for old_cid in stale_same_contact:
            old_item = sess.wechat_contact_verifications.get(old_cid) or {}
            old_exp = old_item.get("expires_at")
            old_unexpired = old_exp is None or (isinstance(old_exp, datetime) and old_exp > now)
            if (
                int(old_item.get("binding_version") or 0) == int(binding_version)
                and old_item.get("verified_wechat_id") == verified_wechat_id
                and old_item.get("wechat_clone_slot") == wechat_clone_slot
                and old_item.get("contact_display_name") == contact_display_name
                and old_item.get("source_proof") == source_proof
                and old_item.get("device_id") == device_id
                and old_unexpired
            ):
                sess.superseded_contact_verifications[old_cid] = {
                    "target_id": ctv_id,
                    "subscription_id": subscription_id,
                    "device_id": device_id,
                    "ws_session_id": sess.ws_session_id,
                    "binding_version": int(binding_version),
                    "verified_wechat_id": verified_wechat_id,
                    "wechat_clone_slot": wechat_clone_slot,
                    "stable_contact_id": stable_contact_id,
                    "contact_display_name": contact_display_name,
                    "live_role": live_role,
                    "source_proof": source_proof,
                    "expires_at": old_exp,
                }
        while len(sess.superseded_contact_verifications) > MAX_SUPERSEDED_CONTACT_VERIFICATIONS_PER_DEVICE:
            oldest_cid = next(iter(sess.superseded_contact_verifications))
            sess.superseded_contact_verifications.pop(oldest_cid, None)
        for cid in stale_same_contact:
            sess.wechat_contact_verifications.pop(cid, None)

        rec = {
            "contact_verification_id": ctv_id,
            "subscription_id": subscription_id,
            "device_id": device_id,
            "ws_session_id": sess.ws_session_id,
            "binding_version": int(binding_version),
            "verified_wechat_id": verified_wechat_id,
            "wechat_clone_slot": wechat_clone_slot,
            "stable_contact_id": stable_contact_id,
            "contact_display_name": contact_display_name,
            "live_role": live_role,
            "source_proof": source_proof,
            "dedupe_key": dedupe_key,
            "verified_at": now,
            "expires_at": exp,
        }
        sess.wechat_contact_verifications[ctv_id] = rec
        return dict(rec)

    def get_wechat_contact_verification(
        self,
        device_id: str,
        contact_verification_id: str,
        *,
        allow_superseded: bool = False,
    ) -> dict[str, Any] | None:
        sess = self._sessions.get(device_id)
        if sess is None or not sess.registered:
            return None
        now = self._now()
        self._prune_expired_verifications(sess, now)
        clean_id = (contact_verification_id or "").strip()
        rec = sess.wechat_contact_verifications.get(clean_id)
        superseded_exp: datetime | None = None
        used_superseded = False
        superseded_root: dict[str, Any] | None = None
        if rec is None and allow_superseded and clean_id:
            cur_id = clean_id
            visited: list[str] = []
            visited_set: set[str] = set()
            while cur_id and cur_id not in visited_set:
                sup = sess.superseded_contact_verifications.get(cur_id)
                if not isinstance(sup, dict):
                    break
                if superseded_root is None:
                    superseded_root = sup
                sup_exp = sup.get("expires_at")
                if sup_exp is not None and (not isinstance(sup_exp, datetime) or sup_exp <= now):
                    break
                if sup.get("device_id") != device_id:
                    break
                if isinstance(sup_exp, datetime):
                    if superseded_exp is None or sup_exp < superseded_exp:
                        superseded_exp = sup_exp
                used_superseded = True
                visited.append(cur_id)
                visited_set.add(cur_id)
                target_id = str(sup.get("target_id") or "")
                if not target_id:
                    break
                rec = sess.wechat_contact_verifications.get(target_id)
                if rec is not None:
                    break
                cur_id = target_id
            if rec is None:
                for dead_cid in visited:
                    sess.superseded_contact_verifications.pop(dead_cid, None)
                return None
            if (
                not used_superseded
                or superseded_root is None
                or (superseded_exp is not None and superseded_exp <= now)
                or rec.get("subscription_id") != superseded_root.get("subscription_id")
                or int(rec.get("binding_version") or 0) != int(superseded_root.get("binding_version") or 0)
                or rec.get("verified_wechat_id") != superseded_root.get("verified_wechat_id")
                or rec.get("wechat_clone_slot") != superseded_root.get("wechat_clone_slot")
                or rec.get("stable_contact_id") != superseded_root.get("stable_contact_id")
                or rec.get("contact_display_name") != superseded_root.get("contact_display_name")
                or rec.get("live_role") != superseded_root.get("live_role")
                or rec.get("source_proof") != superseded_root.get("source_proof")
            ):
                for dead_cid in visited:
                    sess.superseded_contact_verifications.pop(dead_cid, None)
                return None
        if rec is None or rec.get("device_id") != device_id:
            return None
        rec_exp = rec.get("expires_at")
        if isinstance(rec_exp, datetime) and rec_exp <= now:
            return None
        out = dict(rec)
        out["ws_session_id"] = sess.ws_session_id
        if superseded_exp is not None:
            out["expires_at"] = min(superseded_exp, rec_exp) if isinstance(rec_exp, datetime) else superseded_exp
        return out

    def invalidate_wechat_contact_verification(self, device_id: str, contact_verification_id: str) -> None:
        clean_id = (contact_verification_id or "").strip()
        store = self._device_verifications.get(device_id)
        if store is not None:
            store.wechat_contact_verifications.pop(clean_id, None)
            store.superseded_contact_verifications.pop(clean_id, None)
        sess = self._sessions.get(device_id)
        if sess is not None:
            sess.wechat_contact_verifications.pop(clean_id, None)
            sess.superseded_contact_verifications.pop(clean_id, None)

    def get_wechat_login_verification(
        self,
        device_id: str,
        subscription_id: str,
        *,
        binding_version: int,
        wechat_id: str,
        clone_slot: str = "primary",
    ) -> dict[str, Any] | None:
        sess = self._sessions.get(device_id)
        if sess is None or not sess.registered:
            return None
        now = self._now()
        self._prune_expired_verifications(sess, now)
        rec = sess.wechat_login_verifications.get(subscription_id)
        if rec is None:
            return None
        if (
            rec.get("device_id") != device_id
            or int(rec.get("binding_version") or 0) != int(binding_version)
            or rec.get("verified_wechat_id") != wechat_id
            or rec.get("wechat_clone_slot") != clone_slot
        ):
            return None
        out = dict(rec)
        out["ws_session_id"] = sess.ws_session_id
        return out

    def refresh_wechat_login_verification(
        self,
        device_id: str,
        subscription_id: str,
        *,
        ttl_sec: int | None = DEFAULT_CONTACT_VERIFICATION_TTL_SEC,
    ) -> None:
        sess = self._sessions.get(device_id)
        if sess is None or not sess.registered:
            return
        rec = sess.wechat_login_verifications.get(subscription_id)
        if rec is not None:
            now = self._now()
            rec["verified_at"] = now
            rec["ws_session_id"] = sess.ws_session_id
            if ttl_sec is not None and int(ttl_sec) > 0:
                rec["expires_at"] = now + timedelta(seconds=max(1, int(ttl_sec)))

    def count_active_contact_verifications(
        self,
        device_id: str,
        subscription_id: str,
        *,
        binding_version: int,
        wechat_id: str,
    ) -> int:
        sess = self._sessions.get(device_id)
        if sess is None or not sess.registered:
            return 0
        now = self._now()
        self._prune_expired_verifications(sess, now)
        return sum(
            1
            for item in sess.wechat_contact_verifications.values()
            if item.get("subscription_id") == subscription_id
            and item.get("device_id") == device_id
            and int(item.get("binding_version") or 0) == int(binding_version)
            and item.get("verified_wechat_id") == wechat_id
        )

    def has_active_wechat_contact_verification(
        self,
        device_id: str,
        *,
        subscription_id: str,
        binding_version: int,
        verified_wechat_id: str,
        stable_contact_id: str,
        contact_display_name: str,
        live_role: str,
        clone_slot: str = "primary",
    ) -> bool:
        sess = self._sessions.get(device_id)
        if sess is None or not sess.registered or sess.closed:
            return False
        now = self._now()
        self._prune_expired_verifications(sess, now)
        return any(
            item.get("device_id") == device_id
            and item.get("subscription_id") == subscription_id
            and int(item.get("binding_version") or 0) == int(binding_version)
            and item.get("verified_wechat_id") == verified_wechat_id
            and item.get("wechat_clone_slot") == clone_slot
            and item.get("live_role") == live_role
            and item.get("stable_contact_id") == stable_contact_id
            and item.get("contact_display_name") == contact_display_name
            and str(item.get("source_proof") or "").strip()
            in ("a11y_contact_profile", "media_projection_contact_profile")
            for item in sess.wechat_contact_verifications.values()
        )

    async def send_session_raw(
        self,
        session: DeviceSession,
        payload: dict[str, Any],
        *,
        require_registered: bool = False,
        timeout: float | None = None,
    ) -> bool:
        if session.closed or self._sessions.get(session.device_id) is not session:
            return False
        if not session.authenticated or (require_registered and not session.registered):
            return False
        send_timeout = timeout if timeout is not None else settings.ws_send_timeout_sec
        try:
            async with session.send_lock:
                if session.closed or self._sessions.get(session.device_id) is not session:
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

    async def send_raw(
        self,
        device_id: str,
        payload: dict[str, Any],
        timeout: float | None = None,
        *,
        session: DeviceSession | None = None,
    ) -> None:
        sess = self._resolve_active_session(device_id, session)
        if sess is None:
            raise RpcCallError(f"Device {device_id} not connected", code=-32010)
        send_timeout = timeout if timeout is not None else settings.ws_send_timeout_sec
        try:
            async with sess.send_lock:
                if sess.closed or self._sessions.get(device_id) is not sess:
                    raise RpcCallError(f"Device {device_id} session disconnected", code=-32010)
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
        *,
        session: DeviceSession | None = None,
    ) -> dict[str, Any]:
        sess = self._resolve_active_session(device_id, session)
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
                if sess.closed or self._sessions.get(device_id) is not sess:
                    raise RpcCallError(f"Device {device_id} session disconnected", code=-32010)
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
