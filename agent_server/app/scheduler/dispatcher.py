from __future__ import annotations

import asyncio
import base64
import hashlib
import json
import logging
import time
from pathlib import Path
from typing import Any

from sqlalchemy import func, or_, select, update
from sqlalchemy.ext.asyncio import AsyncSession

from app.callbacks.webhook import WebhookDispatcher
from app.config import settings
from app.core.protocol import ObservationEnvelope, RpcExecutionResult
from app.core.safety_gate import blocked_action_from_rpc, mask_sensitive_otp_text, redact_observation
from app.db.models import AppGroup, AppSkill, Device, Task, TaskBlueprint, TaskBounty, TaskStep, Tenant, utcnow
from app.db.session import DatabaseManager
from app.gateway.ws_hub import DeviceWsHub, RpcCallError
from app.handlers.base import AppGroupConfig, HandlerDecision, TaskRuntimeContext
from app.handlers.registry import HandlerRegistry
from app.scheduler.backend import LeaseBackend
from app.services.digest_email import DigestEmailService

logger = logging.getLogger("agent_server.dispatcher")


def _device_stop_decision(
    result: RpcExecutionResult, request: dict[str, Any], response: dict[str, Any],
) -> HandlerDecision | None:
    """Stop before planning another step, including for a failed element of a batch."""
    if result.error_code == "SAFETY_GATE_BLOCKED":
        return HandlerDecision(
            kind="human_intervention",
            reason=result.detail or "端侧安全门禁拦截高危操作，已暂停等待人工接管",
            context_patch=blocked_action_from_rpc(request, response),
        )
    if result.error_code in {"TEXT_DROP_STOPPED", "TEXT_EDIT_UNVERIFIED"}:
        reason = "输入框不支持拖放，已停止自动输入" if result.fallback_reason == "a11y_drop_unsupported" else (
            "无法确认输入结果，已停止后续操作，请核对当前输入框"
        )
        return HandlerDecision(
            kind="human_intervention",
            reason=reason,
            context_patch={
                "_pending_safety_tree_hash": "", "_pending_safety_action": None,
                "_approved_safety_tree_hash": "", "_approved_safety_action": None,
            },
        )
    if result.error_code in {"DISPATCHED_UNVERIFIED_DISCONNECT", "STALE_GENERATION"}:
        return HandlerDecision(
            kind="human_intervention",
            reason="任务代际已结束或断线时动作结果未确认，请核对设备后再继续",
            context_patch={"_approved_safety_tree_hash": "", "_approved_safety_action": None,
                           "_pending_safety_tree_hash": "", "_pending_safety_action": None},
        )
    return None


class TaskDispatcher:
    """
    Multi-tenant scheduler & closed-loop task execution orchestrator:
    Queued Task -> Atomic Claim & Device Capability Match & Lease -> Reverse WS RPC Loop (short DB tx)
    -> Structured Observation & Analysis -> CAS Finalize -> env.reset -> Webhook & Digest Email.
    """

    def __init__(
        self,
        db: DatabaseManager,
        ws_hub: DeviceWsHub,
        lease_backend: LeaseBackend,
        handlers: HandlerRegistry,
        webhooks: WebhookDispatcher,
        digest_service: DigestEmailService,
    ) -> None:
        self.db = db
        self.ws_hub = ws_hub
        self.lease = lease_backend
        self.handlers = handlers
        self.webhooks = webhooks
        self.digest = digest_service

        self._running_jobs: dict[str, asyncio.Task[None]] = {}
        self._device_to_task: dict[str, str] = {}
        self._device_generations: dict[str, int] = {}
        self._dispatch_lock = asyncio.Lock()
        self._dispatch_event = asyncio.Event()
        self._loop_task: asyncio.Task[None] | None = None
        self._stop_event = asyncio.Event()

    def _bump_device_generation(self, device_id: str) -> int:
        # Devices keep their fence across WS reconnects and scheduler restarts.
        # Epoch microseconds fit exactly in JSON's safe integer range.
        next_gen = max(time.time_ns() // 1000, self._device_generations.get(device_id, 0) + 1)
        self._device_generations[device_id] = next_gen
        return next_gen

    @staticmethod
    def _is_disconnect_replay_safe(rpc_method: str, req_params: dict[str, Any]) -> bool:
        # Neither a missing policy nor an idempotent hint proves delivery.
        # In particular a batch can contain one-use approvals and partial writes.
        return rpc_method in {"observe.snapshot", "device.list_apps", "device.capabilities", "list_packages"}

    def start(self) -> None:
        if self._loop_task is None or self._loop_task.done():
            self._stop_event.clear()
            self._loop_task = asyncio.create_task(self._scheduler_loop(), name="task-dispatcher")

    def request_dispatch(self) -> None:
        """Non-blocking wake-up for the scheduler loop (safe to call from WS receive loops)."""
        self._dispatch_event.set()

    async def reconcile_orphaned_tasks(self) -> int:
        """Startup reaper: recovers tasks & devices left stuck in running/busy by a previous crash."""
        recovered = 0
        async with self.db.session_factory() as session:
            stuck_res = await session.execute(
                select(Task).where(Task.status.in_(["running", "leased"]))
            )
            stuck_tasks = list(stuck_res.scalars().all())
            for t in stuck_tasks:
                t.status = "failed"
                t.error_code = "SERVER_RESTARTED"
                t.error_message = "Task interrupted by server restart"
                t.finished_at = utcnow()
                recovered += 1

            # Any device marked idle/busy in DB at cold start has no live WS yet
            await session.execute(
                update(Device)
                .where(Device.status.in_(["idle", "busy", "paused"]))
                .values(status="offline")
            )
            # Pre-restart in-flight accepted outbound sends cannot be confirmed blindly: mark fail-closed unknown
            from app.db.models import WeChatCsOutboundMessage

            await session.execute(
                update(WeChatCsOutboundMessage)
                .where(WeChatCsOutboundMessage.status == "accepted")
                .values(
                    status="unknown",
                    delivery_confidence="unknown",
                    error_code="SERVER_RESTARTED_SEND_UNKNOWN",
                    error_detail="服务重启中断了外发状态确认，请人工核对界面，禁止自动重发",
                    updated_at=utcnow(),
                )
            )
            await session.commit()

            for t in stuck_tasks:
                if t.digest_batch_id:
                    await self.digest.finalize_digest_batch_if_ready(session, t.digest_batch_id)

        if recovered:
            logger.warning("Startup reaper recovered %d orphaned running/leased tasks", recovered)
        return recovered

    async def stop(self) -> None:
        self._stop_event.set()
        self._dispatch_event.set()
        if self._loop_task is not None:
            self._loop_task.cancel()
            try:
                await self._loop_task
            except asyncio.CancelledError:
                pass
        await self.ws_hub.broadcast_draining()
        for job in list(self._running_jobs.values()):
            job.cancel()
        if self._running_jobs:
            await asyncio.gather(*self._running_jobs.values(), return_exceptions=True)
        self._running_jobs.clear()

    async def cancel_task(self, task_id: str, reason: str = "Cancelled by caller") -> bool:
        device_id: str | None = None
        callback_url = ""
        webhook_secret = ""
        callback_payload: dict[str, Any] = {}
        transitioned = False

        async with self.db.session_factory() as session:
            task = await session.get(Task, task_id)
            if task is None:
                return False
            device_id = task.assigned_device_id
            tenant = await session.get(Tenant, task.tenant_id)
            group = await session.get(AppGroup, task.app_group_id)

            res = await session.execute(
                update(Task)
                .where(
                    Task.id == task_id,
                    Task.status.in_(["queued", "leased", "running", "human_intervention"]),
                )
                .values(
                    status="cancelled",
                    error_code="CANCELLED",
                    error_message=reason,
                    finished_at=utcnow(),
                )
            )
            transitioned = (res.rowcount or 0) > 0
            await session.commit()

            if transitioned:
                if task.digest_batch_id:
                    await self.digest.finalize_digest_batch_if_ready(session, task.digest_batch_id)
                if tenant is not None:
                    callback_url = task.callback_url or tenant.default_callback_url
                    webhook_secret = tenant.webhook_secret
                callback_payload = {
                    "task_id": task.id,
                    "tenant_id": task.tenant_id,
                    "app_group_code": group.code if group else "",
                    "status": "cancelled",
                    "step_count": task.step_count,
                    "output_result": task.output_result,
                    "error_code": "CANCELLED",
                    "error_message": reason,
                }

        # Cancel in-flight orchestrator job IMMEDIATELY before awaiting device RPC
        running = self._running_jobs.get(task_id)
        if running and not running.done():
            running.cancel()

        if device_id and self.ws_hub.is_connected(device_id):
            cancel_gen = self._bump_device_generation(device_id)
            try:
                await self.ws_hub.call_rpc(
                    device_id,
                    "task.cancel",
                    {"task_id": task_id, "reason": reason, "generation_id": cancel_gen},
                    timeout=5.0,
                )
            except Exception:
                pass

        if transitioned and callback_url and callback_payload:
            await self.webhooks.send(callback_url, webhook_secret, "task.cancelled", callback_payload)

        return True

    async def handle_device_event(
        self,
        device_id: str,
        event_type: str,
        payload: dict[str, Any],
        *,
        ack_sender=None,
    ) -> dict[str, Any] | None:
        if event_type == "HUMAN_STOP_TRIGGERED":
            self._bump_device_generation(device_id)
            if payload.get("pause_device", False):
                self.ws_hub.set_paused(device_id, True)
                async with self.db.session_factory() as session:
                    dev = await session.get(Device, device_id)
                    if dev is not None and dev.status == "idle":
                        dev.status = "paused"
                        await session.commit()

            active_task_id = self._device_to_task.get(device_id)
            if active_task_id:
                reason = str(payload.get("reason", "手机端物理急停"))
                logger.warning("Device %s triggered human stop for task %s", device_id, active_task_id)
                await self.cancel_task(active_task_id, reason=reason)
        elif event_type == "DEVICE_PAUSED":
            self.ws_hub.set_paused(device_id, True)
            async with self.db.session_factory() as session:
                dev = await session.get(Device, device_id)
                if dev is not None and dev.status == "idle":
                    dev.status = "paused"
                    await session.commit()
        elif event_type == "DEVICE_RESUMED":
            self.ws_hub.set_paused(device_id, False)
            async with self.db.session_factory() as session:
                dev = await session.get(Device, device_id)
                if dev is not None and dev.status == "paused":
                    dev.status = "idle"
                    await session.commit()
            self.request_dispatch()
        elif event_type == "NOTIFICATION_RECEIVED":
            try:
                from app.services.wechat_cs_channel import record_device_notification_event

                wake_subs = await record_device_notification_event(
                    self.db,
                    device_id=device_id,
                    pkg=str(payload.get("pkg") or ""),
                    title=str(payload.get("title") or ""),
                    text=str(payload.get("text") or ""),
                    ts_ms=int(payload.get("ts_ms") or 0),
                    payload=payload,
                    ws_hub=self.ws_hub,
                )
                if wake_subs:
                    self.request_dispatch()
            except Exception as exc:
                logger.warning(
                    "Failed to ingest NOTIFICATION_RECEIVED for device %s (error_code=NOTIFICATION_INGEST_ERROR, exc_type=%s)",
                    device_id,
                    type(exc).__name__,
                )
        elif event_type == "WECHAT_PATROL_HOME_CLEAN":
            try:
                from app.services.wechat_cs_channel import record_device_home_patrol_clean

                applied = await record_device_home_patrol_clean(
                    self.db,
                    self.ws_hub,
                    device_id=device_id,
                    payload=payload,
                )
                return {"ok": applied, "applied": applied}
            except Exception as exc:
                logger.warning(
                    "Failed to process WECHAT_PATROL_HOME_CLEAN for device %s (exc_type=%s)",
                    device_id,
                    type(exc).__name__,
                )
                return {"ok": False, "applied": False}
        elif event_type == "WECHAT_CHAT_BACKFILL":
            try:
                from app.services.wechat_cs_channel import record_device_chat_backfill_event

                return await record_device_chat_backfill_event(
                    self.db,
                    device_id=device_id,
                    payload=payload,
                    ws_hub=self.ws_hub,
                )
            except Exception as exc:
                logger.warning(
                    "Failed to ingest WECHAT_CHAT_BACKFILL for device %s (error_code=BACKFILL_SERVER_ERROR, exc_type=%s)",
                    device_id,
                    type(exc).__name__,
                )
                return {
                    "ok": False,
                    "error_code": "BACKFILL_SERVER_ERROR",
                    "error_detail": "服务端处理历史补收异常，请稍后重试",
                }
        elif event_type == "WECHAT_CONTACT_VERIFIED":
            try:
                from app.services.wechat_cs_channel import record_device_contact_verified_event

                return await record_device_contact_verified_event(
                    self.db,
                    self.ws_hub,
                    device_id=device_id,
                    payload=payload,
                )
            except Exception as exc:
                logger.warning(
                    "Failed to ingest WECHAT_CONTACT_VERIFIED for device %s (error_code=CONTACT_VERIFY_SERVER_ERROR, exc_type=%s)",
                    device_id,
                    type(exc).__name__,
                )
                return {
                    "ok": False,
                    "error_code": "CONTACT_VERIFY_SERVER_ERROR",
                    "error_detail": "服务端处理联系人核验异常，请稍后重试",
                }
        elif event_type == "WECHAT_CHAT_LIVE":
            try:
                from app.services.wechat_cs_channel import record_device_chat_live_event

                return await record_device_chat_live_event(
                    self.db,
                    self.ws_hub,
                    device_id=device_id,
                    payload=payload,
                    dispatcher=self,
                    webhooks=self.webhooks,
                    ack_sender=ack_sender,
                )
            except Exception as exc:
                logger.warning(
                    "Failed to ingest WECHAT_CHAT_LIVE for device %s (error_code=LIVE_CHAT_SERVER_ERROR, exc_type=%s)",
                    device_id,
                    type(exc).__name__,
                )
                err_res = {
                    "ok": False,
                    "accepted": False,
                    "error_code": "LIVE_CHAT_SERVER_ERROR",
                    "error_detail": "服务端处理实时消息失败，请稍后重试",
                    "recovery_hint": "请稍后重试或重新核验当前联系人",
                }
                if ack_sender is not None:
                    await ack_sender(err_res)
                return err_res
        elif event_type == "WECHAT_OPERATOR_COMMAND":
            try:
                from app.services.wechat_operator_relay import record_device_operator_command_event

                return await record_device_operator_command_event(
                    self.db,
                    self.ws_hub,
                    device_id=device_id,
                    payload=payload,
                    dispatcher=self,
                    webhooks=self.webhooks,
                )
            except Exception as exc:
                logger.warning(
                    "Failed to ingest WECHAT_OPERATOR_COMMAND for device %s (error_code=OPERATOR_COMMAND_SERVER_ERROR, exc_type=%s)",
                    device_id,
                    type(exc).__name__,
                )
                return {
                    "ok": False,
                    "error_code": "OPERATOR_COMMAND_SERVER_ERROR",
                    "error_detail": "服务端处理经理指令异常，请稍后重试",
                }
        elif event_type == "WECHAT_OPERATOR_RESOLVE_HANDLE":
            try:
                from app.services.wechat_operator_relay import resolve_device_operator_reply_handle

                return await resolve_device_operator_reply_handle(
                    self.db,
                    self.ws_hub,
                    device_id=device_id,
                    payload=payload,
                )
            except Exception as exc:
                logger.warning(
                    "Failed to resolve WECHAT_OPERATOR_RESOLVE_HANDLE for device %s (error_code=RESOLVE_HANDLE_SERVER_ERROR, exc_type=%s)",
                    device_id,
                    type(exc).__name__,
                )
                return {
                    "ok": False,
                    "accepted": False,
                    "error_code": "RESOLVE_HANDLE_SERVER_ERROR",
                    "error_detail": "服务端解析经理代回短号异常，请稍后重试",
                }
        return None

    async def _scheduler_loop(self) -> None:
        while not self._stop_event.is_set():
            try:
                self._dispatch_event.clear()
                await self.dispatch_once()
                await self._sweep_stale_devices()
            except Exception as exc:
                logger.exception("Scheduler loop error: %s", exc)
            try:
                wait_dispatch = asyncio.create_task(self._dispatch_event.wait())
                wait_stop = asyncio.create_task(self._stop_event.wait())
                done, pending = await asyncio.wait(
                    {wait_dispatch, wait_stop},
                    timeout=settings.scheduler_poll_sec,
                    return_when=asyncio.FIRST_COMPLETED,
                )
                for p in pending:
                    p.cancel()
            except asyncio.CancelledError:
                raise
            except Exception:
                pass

    async def _sweep_stale_devices(self) -> None:
        stale_ids = await self.ws_hub.close_stale_devices(settings.heartbeat_timeout_sec)
        if not stale_ids:
            return
        actually_offline: list[str] = []
        async with self.db.session_factory() as session:
            for did in stale_ids:
                if self.ws_hub.is_connected(did):
                    continue
                dev = await session.get(Device, did)
                if dev is not None and dev.status not in ("offline", "busy"):
                    dev.status = "offline"
                actually_offline.append(did)
            await session.commit()
        if actually_offline:
            from app.services.wechat_cs_channel import record_device_connection_change

            for did in actually_offline:
                if self.ws_hub.is_connected(did):
                    continue
                try:
                    await record_device_connection_change(self.db, device_id=did, connected=False)
                except Exception:
                    logger.warning("Failed to record stale-heartbeat disconnect for device %s", did)

    async def dispatch_once(self) -> int:
        """
        Atomically matches queued tasks to eligible online devices.
        Guarded by _dispatch_lock + SQL conditional UPDATE so concurrent callers NEVER duplicate-launch a task.
        """
        async with self._dispatch_lock:
            launched = 0
            async with self.db.session_factory() as session:
                queued_res = await session.execute(
                    select(Task)
                    .where(Task.status == "queued")
                    .order_by(Task.priority.desc(), Task.created_at.asc())
                    .limit(20)
                )
                queued_tasks = list(queued_res.scalars().all())
                if not queued_tasks:
                    return 0

                for task in queued_tasks:
                    if task.id in self._running_jobs:
                        continue
                    tenant = await session.get(Tenant, task.tenant_id)
                    group = await session.get(AppGroup, task.app_group_id)
                    if tenant is None or group is None or not group.enabled:
                        await session.execute(
                            update(Task)
                            .where(Task.id == task.id, Task.status == "queued")
                            .values(
                                status="failed",
                                error_code="INVALID_CONFIG",
                                error_message="Tenant or AppGroup disabled/missing",
                                finished_at=utcnow(),
                            )
                        )
                        await session.commit()
                        continue

                    # Enforce per-tenant concurrency quota
                    active_cnt_res = await session.execute(
                        select(func.count(Task.id)).where(
                            Task.tenant_id == tenant.id,
                            Task.status.in_(["leased", "running"]),
                        )
                    )
                    active_cnt = int(active_cnt_res.scalar() or 0)
                    if active_cnt >= tenant.max_concurrency:
                        continue

                    preferred_dev_id = (task.context_state or {}).get("_preferred_device_id")
                    strict_dev_id = (task.input_payload or {}).get("strict_device_id") or (
                        task.assigned_device_id if group.handler_type == "wechat_cs_agent" else None
                    )
                    if (task.context_state or {}).get("_approved_safety_tree_hash"):
                        strict_dev_id = preferred_dev_id
                    device = await self._select_eligible_device(
                        session,
                        tenant,
                        group,
                        preferred_device_id=preferred_dev_id,
                        strict_device_id=strict_dev_id,
                    )
                    if device is None:
                        continue

                    acquired = await self.lease.acquire(device.id, task.id, settings.lease_ttl_sec)
                    if not acquired:
                        continue

                    # Atomic CAS claim in DB (protects even across multi-process instances sharing PG)
                    claim_res = await session.execute(
                        update(Task)
                        .where(Task.id == task.id, Task.status == "queued")
                        .values(
                            status="running",
                            assigned_device_id=device.id,
                            started_at=task.started_at or utcnow(),
                        )
                    )
                    if (claim_res.rowcount or 0) != 1:
                        await session.rollback()
                        await self.lease.release(device.id, task.id)
                        continue

                    await session.execute(
                        update(Device).where(Device.id == device.id).values(status="busy")
                    )
                    await session.commit()

                    self._device_to_task[device.id] = task.id
                    job = asyncio.create_task(
                        self._run_task(task.id, device.id),
                        name=f"task-{task.id}",
                    )
                    self._running_jobs[task.id] = job
                    job.add_done_callback(lambda _, tid=task.id, did=device.id: self._cleanup_tracking(tid, did))
                    self.ws_hub.record_feature(device.id, "task_started")
                    launched += 1

            return launched

    def _cleanup_tracking(self, task_id: str, device_id: str) -> None:
        self._running_jobs.pop(task_id, None)
        if self._device_to_task.get(device_id) == task_id:
            self._device_to_task.pop(device_id, None)
        self.request_dispatch()

    async def _select_eligible_device(
        self,
        session: AsyncSession,
        tenant: Tenant,
        group: AppGroup,
        *,
        preferred_device_id: str | None = None,
        strict_device_id: str | None = None,
    ) -> Device | None:
        online_ids = [did for did in self.ws_hub.connected_device_ids() if not self.ws_hub.is_paused(did)]
        if not online_ids:
            return None
        if strict_device_id:
            if strict_device_id not in online_ids:
                return None
            online_ids = [strict_device_id]

        res = await session.execute(
            select(Device).where(
                Device.id.in_(online_ids),
                Device.status == "idle",
            )
        )
        candidates = list(res.scalars().all())
        required_caps = set(group.required_capabilities or [])
        policy = group.policy_json or {}
        preferred_caps = set(policy.get("preferred_capabilities") or [])
        target_pkgs = set(group.target_packages or [])

        from app.services.wechat_ui_locator import device_exec_lock

        scored: list[tuple[tuple[int, int, int, int, int], Device]] = []
        for dev in candidates:
            if strict_device_id and dev.id != strict_device_id:
                continue
            if group.handler_type == "wechat_cs_agent" and device_exec_lock.is_locked(dev.id):
                continue
            # Multi-tenant isolation: dedicated devices belong strictly to their tenant,
            # and personal user-owned devices (owner_user_id != None, tenant_id == None) are never shared pool
            if dev.tenant_id is not None and dev.tenant_id != tenant.id:
                continue
            if dev.tenant_id is None and dev.owner_user_id is not None and strict_device_id != dev.id:
                continue
            if await self.lease.owner(dev.id) is not None:
                continue

            dev_caps = set(dev.capabilities or [])
            if not required_caps.issubset(dev_caps):
                continue

            # If device reported installed packages and AppGroup specifies targets, verify installation
            dev_pkgs = set(dev.installed_packages or [])
            if target_pkgs and dev_pkgs and not target_pkgs.issubset(dev_pkgs):
                continue

            if dev.supported_app_groups and group.code not in dev.supported_app_groups:
                continue

            is_preferred_resume = 1 if (preferred_device_id and dev.id == preferred_device_id) else 0
            is_dedicated = 1 if dev.tenant_id == tenant.id else 0
            pref_matches = len(preferred_caps.intersection(dev_caps))
            esp_ready_score = 1 if dev.esp32_touch_ready else (0 if dev.esp32_ready else -1)
            bat_score = dev.esp32_battery if dev.esp32_battery >= 0 else 50
            scored.append(((is_preferred_resume, is_dedicated, pref_matches, esp_ready_score, bat_score), dev))

        if not scored:
            return None
        scored.sort(key=lambda item: item[0], reverse=True)
        return scored[0][1]

    async def _call_rpc_with_grace(
        self,
        device_id: str,
        task_id: str,
        rpc_method: str,
        req_params: dict[str, Any],
        timeout_sec: float,
    ) -> dict[str, Any]:
        """Calls device RPC; on transient disconnect (-32010), waits up to disconnect_grace_sec and retries once."""
        try:
            return await self.ws_hub.call_rpc(device_id, rpc_method, req_params, timeout=timeout_sec)
        except RpcCallError as exc:
            if exc.code == -32008 and self.ws_hub.is_connected(device_id):
                # Timeout: proactively tell device to abort the hung step so it won't collide with subsequent work
                try:
                    await self.ws_hub.call_rpc(
                        device_id,
                        "task.cancel",
                        {"task_id": task_id, "reason": f"Step timeout ({timeout_sec:.0f}s)",
                         "generation_id": self._bump_device_generation(device_id)},
                        timeout=3.0,
                    )
                except Exception:
                    pass
                raise

            grace = settings.disconnect_grace_sec
            policy_obj = req_params.get("policy")
            has_approval_hash = bool(
                req_params.get("approval_tree_hash")
                or (isinstance(policy_obj, dict) and policy_obj.get("approval_tree_hash"))
            )
            steps = req_params.get("steps")
            if isinstance(steps, list):
                has_approval_hash |= any(
                    bool(step.get("approval_tree_hash")) or
                    (isinstance(step.get("policy"), dict) and bool(step["policy"].get("approval_tree_hash")))
                    for step in steps if isinstance(step, dict)
                )
            if exc.code == -32010 and grace > 0 and not has_approval_hash:
                replay_safe = self._is_disconnect_replay_safe(rpc_method, req_params)
                logger.warning(
                    "Task %s lost connection to device %s (replay_safe=%s); waiting up to %.1fs for reconnect",
                    task_id,
                    device_id,
                    replay_safe,
                    grace,
                )
                reconnected = await self.ws_hub.wait_for_reconnect(device_id, grace)
                if reconnected:
                    if not replay_safe:
                        logger.warning(
                            "Device %s reconnected after mid-flight disconnect on non-idempotent %s; refusing blind replay",
                            device_id,
                            rpc_method,
                        )
                        return {
                            "ok": False,
                            "executor_actual": "dispatcher",
                            "fallback_reason": "disconnect_non_idempotent",
                            "error_code": "DISPATCHED_UNVERIFIED_DISCONNECT",
                            "delivery_state": "dispatched_unverified",
                            "retry_disposition": "unsafe",
                            "detail": f"Device disconnected mid-flight during non-idempotent {rpc_method}; re-observe before deciding",
                        }
                    logger.info("Device %s reconnected within grace window; retrying %s idempotently", device_id, rpc_method)
                    return await self.ws_hub.call_rpc(device_id, rpc_method, req_params, timeout=timeout_sec)
            raise

    async def _run_task(self, task_id: str, device_id: str) -> None:
        current_job = asyncio.current_task()
        lease_renewer = asyncio.create_task(self._renew_lease_loop(device_id, task_id, current_job))
        final_event = "task.failed"
        callback_url = ""
        webhook_secret = ""
        callback_payload: dict[str, Any] = {}
        cleanup_cfg: dict[str, Any] = {"go_home": True, "clear_clipboard": True, "release_ble": True}
        should_env_reset = True
        acquired_device_lock = False
        device_lock_owner = f"task:{task_id}"
        task_generation_id = self._bump_device_generation(device_id)

        try:
            # --- Phase 1: Short DB read to load initial task/tenant/group/device/skills ---
            async with self.db.session_factory() as session:
                task = await session.get(Task, task_id)
                if task is None or task.status != "running":
                    return
                tenant = await session.get(Tenant, task.tenant_id)
                group = await session.get(AppGroup, task.app_group_id)
                if tenant is None or group is None:
                    return

                callback_url = task.callback_url or tenant.default_callback_url
                webhook_secret = tenant.webhook_secret
                cleanup_cfg = (group.policy_json or {}).get("cleanup_on_finish", cleanup_cfg)
                step_timeout_ms = group.step_timeout_ms
                digest_batch_id = task.digest_batch_id
                bounty_dispatch_mode = ""
                if task.bounty_id:
                    bnt_row = await session.get(TaskBounty, task.bounty_id)
                    if bnt_row is not None:
                        bounty_dispatch_mode = bnt_row.dispatch_mode

                eff_handler_type = group.handler_type
                if eff_handler_type == "wechat_cs_agent":
                    from app.services.wechat_ui_locator import device_exec_lock

                    ok_lock, holder = await device_exec_lock.try_acquire(device_id, device_lock_owner)
                    if not ok_lock:
                        raise RuntimeError(f"DEVICE_BUSY:{holder}")
                    acquired_device_lock = True
                eff_handler_cfg = dict(group.handler_config_json or {})
                eff_policy = dict(group.policy_json or {})
                eff_pkgs = list(group.target_packages or [])
                if task.blueprint_id:
                    bp_row = await session.get(TaskBlueprint, task.blueprint_id)
                    if bp_row is not None:
                        if bp_row.source_type in ("recorded_dsl", "uploaded_dsl") and bp_row.dsl_json:
                            eff_handler_type = "workflow_dsl"
                            eff_handler_cfg["dsl_json"] = bp_row.dsl_json
                        if bp_row.policy_json:
                            eff_policy.update(bp_row.policy_json)
                        if bp_row.target_packages:
                            eff_pkgs = list(bp_row.target_packages)

                handler = self.handlers.get(eff_handler_type)
                grp_cfg = AppGroupConfig(
                    code=group.code,
                    name=group.name,
                    target_packages=eff_pkgs,
                    policy=eff_policy,
                    handler_type=eff_handler_type,
                    handler_config=eff_handler_cfg,
                )
                device_row = await session.get(Device, device_id)
                dev_caps = list(device_row.capabilities or []) if device_row else []
                dev_pkgs = list(device_row.installed_packages or []) if device_row else []

                pkg_filter = {"*"} | set(group.target_packages or [])
                inp_pkg = str((task.input_payload or {}).get("package") or "").strip()
                if inp_pkg:
                    pkg_filter.add(inp_pkg)
                skill_stmt = select(AppSkill).where(
                    AppSkill.enabled.is_(True),
                    or_(AppSkill.tenant_id.is_(None), AppSkill.tenant_id == task.tenant_id),
                )
                if group.target_packages:
                    skill_stmt = skill_stmt.where(AppSkill.app_package.in_(list(pkg_filter)))
                skills_res = await session.execute(
                    skill_stmt.order_by(AppSkill.priority.desc(), AppSkill.created_at.desc()).limit(12)
                )
                skill_tips = [f"[{s.app_package}] {s.title}: {s.tip_content}" for s in skills_res.scalars().all()]

                ctx = TaskRuntimeContext(
                    task_id=task.id,
                    tenant_id=task.tenant_id,
                    app_group_code=group.code,
                    input_payload=dict(task.input_payload or {}),
                    context_state=dict(task.context_state or {}),
                    step_count=task.step_count,
                    max_steps=task.max_steps,
                    device_id=device_id,
                    device_capabilities=dev_caps,
                    installed_packages=dev_pkgs,
                    skill_tips=skill_tips,
                )

            # --- Phase 2: Step loop with ZERO open DB sessions during network/LLM I/O ---
            decision: HandlerDecision = await handler.on_start(ctx, grp_cfg)
            if decision.context_patch:
                ctx.context_state.update(decision.context_patch)

            while ctx.step_count < ctx.max_steps:
                if decision.kind in ("complete", "fail", "human_intervention"):
                    break

                ctx.step_count += 1
                rpc_method = {
                    "exec": "action.exec",
                    "batch": "action.batch",
                    "read_list": "action.read_list",
                    "observe": "observe.snapshot",
                }[decision.kind]
                req_params = dict(decision.directive or {})
                req_params.setdefault("task_id", ctx.task_id)
                req_params.setdefault("step_id", ctx.step_count)
                if rpc_method in ("action.exec", "action.batch", "action.read_list"):
                    req_params["generation_id"] = task_generation_id

                base_timeout = max(10.0, step_timeout_ms / 1000.0)
                if rpc_method == "action.batch":
                    batch_steps = req_params.get("steps")
                    n_steps = len(batch_steps) if isinstance(batch_steps, list) else 1
                    timeout_sec = min(180.0, max(base_timeout, n_steps * 12.0 + 10.0))
                elif rpc_method == "action.read_list":
                    timeout_sec = min(180.0, max(base_timeout, 75.0))
                else:
                    timeout_sec = base_timeout
                req_params.setdefault("deadline_ms", int(timeout_sec * 1000))

                raw_res = await self._call_rpc_with_grace(device_id, ctx.task_id, rpc_method, req_params, timeout_sec)
                parsed_res = RpcExecutionResult.model_validate(raw_res)
                if parsed_res.error_code == "DISPATCHED_UNVERIFIED_DISCONNECT":
                    # Record fresh evidence even for deterministic handlers. Never let
                    # a missing or stale observation authorize another write.
                    try:
                        evidence = await self.ws_hub.call_rpc(
                            device_id, "observe.snapshot",
                            {"task_id": ctx.task_id, "include_tree": True, "include_screenshot": False},
                            timeout=base_timeout,
                        )
                        parsed_res.observation = RpcExecutionResult.model_validate(evidence).observation
                    except Exception as exc:
                        # A second disconnect must not turn an uncertain write into
                        # a failure followed by env.reset. Cancellation still propagates.
                        logger.warning("Reconciliation observation unavailable (%s)", type(exc).__name__)
                        parsed_res.observation = None
                obs = redact_observation(
                    parsed_res.observation or ObservationEnvelope(),
                    mask_otp=bool(eff_policy.get("mask_otp", True)),
                )

                if parsed_res.items and eff_policy.get("mask_otp", True):
                    for item in parsed_res.items:
                        if isinstance(item.get("text"), str):
                            item["text"] = mask_sensitive_otp_text(item["text"])[0]

                next_decision = _device_stop_decision(parsed_res, req_params, raw_res)
                if next_decision is None:
                    next_decision = await handler.on_observation(ctx, grp_cfg, obs, parsed_res)
                if next_decision.context_patch:
                    ctx.context_state.update(next_decision.context_patch)

                screenshot_ref = ""
                if obs.screenshot_b64:
                    try:
                        ev_dir = Path(settings.evidence_dir)
                        ev_dir.mkdir(parents=True, exist_ok=True)
                        fname = f"{ctx.task_id}_step_{ctx.step_count:02d}.jpg"
                        raw_b64 = obs.screenshot_b64.split(",", 1)[-1]
                        (ev_dir / fname).write_bytes(base64.b64decode(raw_b64))
                        screenshot_ref = f"/api/v1/executions/evidence/{fname}"
                    except Exception:
                        screenshot_ref = ""

                # Short DB write per step + cancellation check
                async with self.db.session_factory() as session:
                    current_task = await session.get(Task, ctx.task_id)
                    if current_task is None or current_task.status != "running":
                        logger.info("Task %s is no longer running (status=%s); stopping loop", ctx.task_id, current_task.status if current_task else "deleted")
                        return

                    step_row = TaskStep(
                        task_id=ctx.task_id,
                        step_no=ctx.step_count,
                        rpc_method=rpc_method,
                        request_json=req_params,
                        executor_requested=str(req_params.get("executor", "auto")),
                        executor_actual=parsed_res.executor_actual,
                        fallback_reason=parsed_res.fallback_reason,
                        status="ok" if parsed_res.ok else "error",
                        latency_ms=parsed_res.latency_ms,
                        observation_summary={
                            "snapshot_id": obs.snapshot_id,
                            "pkg": obs.pkg,
                            "activity": obs.activity,
                            "node_count": obs.node_count,
                            "ime_visible": obs.ime_visible,
                            "window_count": obs.window_count,
                            "tree_hash": obs.tree_hash,
                            "screenshot_source": obs.screenshot_source,
                            "screenshot_blocked": obs.screenshot_blocked,
                            "som_overlay": obs.som_overlay,
                            "recent_toasts": obs.recent_toasts[:3],
                            "expect_met": parsed_res.expect_met,
                            "delivery_state": parsed_res.delivery_state,
                            "retry_disposition": parsed_res.retry_disposition,
                        },
                        screenshot_ref=screenshot_ref,
                        analysis_decision=next_decision.model_dump(exclude={"directive"}),
                    )
                    session.add(step_row)
                    current_task.step_count = ctx.step_count
                    current_task.context_state = dict(ctx.context_state)
                    await session.commit()

                decision = next_decision

            # --- Phase 3: CAS Finalize task outcome in short DB transaction ---
            async with self.db.session_factory() as session:
                task = await session.get(Task, ctx.task_id)
                if task is None or task.status != "running":
                    # Task was already cancelled externally — do NOT overwrite!
                    return

                new_status = "failed"
                new_output: dict[str, Any] = dict(task.output_result or {})
                new_err_code = ""
                new_err_msg = ""
                new_finished_at = utcnow()
                new_ctx = dict(ctx.context_state)

                if decision.kind == "complete":
                    output = dict(decision.output_result or {})
                    raw_msgs = output.get("messages")
                    if isinstance(raw_msgs, list):
                        platform = str(output.get("platform") or grp_cfg.code)
                        new_rows = await self.digest.record_and_filter_new_messages(
                            session=session,
                            tenant_id=ctx.tenant_id,
                            app_group_code=grp_cfg.code,
                            platform=platform,
                            raw_messages=raw_msgs,
                            digest_batch_id=digest_batch_id,
                        )
                        output["new_messages"] = [
                            {
                                "id": r.id,
                                "platform": r.platform,
                                "conversation": r.conversation,
                                "content": r.content,
                                "unread_count": r.unread_count,
                                "msg_time_label": r.msg_time_label,
                            }
                            for r in new_rows
                        ]
                        output["new_message_count"] = len(new_rows)

                    new_status = "await_submit" if bounty_dispatch_mode == "pull_marketplace" else "succeeded"
                    new_output = output
                    final_event = "task.succeeded"
                elif decision.kind == "human_intervention":
                    new_status = "human_intervention"
                    new_err_code = "HUMAN_INTERVENTION"
                    new_err_msg = decision.reason
                    new_output = dict(decision.output_result or {})
                    new_finished_at = None
                    new_ctx["_preferred_device_id"] = device_id
                    # Keep the device screen intact so the human can actually see & complete verification!
                    should_env_reset = False
                    final_event = "task.human_intervention"
                elif decision.kind == "fail":
                    new_status = "failed"
                    new_err_code = "HANDLER_FAILED"
                    new_err_msg = decision.reason
                    final_event = "task.failed"
                else:
                    new_status = "failed"
                    new_err_code = "MAX_STEPS_EXCEEDED"
                    new_err_msg = f"Exceeded max_steps={ctx.max_steps}"
                    final_event = "task.failed"

                attest_raw = json.dumps(
                    {
                        "task_id": ctx.task_id,
                        "device_id": device_id,
                        "step_count": ctx.step_count,
                        "status": new_status,
                        "output": new_output,
                    },
                    sort_keys=True,
                    ensure_ascii=False,
                    default=str,
                )
                attest_hash = hashlib.sha256(attest_raw.encode("utf-8")).hexdigest()[:40]

                cas = await session.execute(
                    update(Task)
                    .where(Task.id == ctx.task_id, Task.status == "running")
                    .values(
                        status=new_status,
                        step_count=ctx.step_count,
                        context_state=new_ctx,
                        output_result=new_output,
                        error_code=new_err_code,
                        error_message=new_err_msg,
                        attestation_hash=attest_hash,
                        finished_at=new_finished_at,
                    )
                )
                if task.blueprint_id:
                    bp = await session.get(TaskBlueprint, task.blueprint_id)
                    if bp is not None:
                        bp.run_count = int(bp.run_count or 0) + 1
                        if new_status in ("succeeded", "await_submit"):
                            bp.success_count = int(bp.success_count or 0) + 1
                await session.commit()
                if (cas.rowcount or 0) != 1:
                    return

                if new_status in ("succeeded", "await_submit"):
                    self.ws_hub.record_feature(device_id, "task_succeeded")

                if digest_batch_id:
                    await self.digest.finalize_digest_batch_if_ready(session, digest_batch_id)

                callback_payload = {
                    "task_id": ctx.task_id,
                    "tenant_id": ctx.tenant_id,
                    "app_group_code": grp_cfg.code,
                    "status": new_status,
                    "step_count": ctx.step_count,
                    "output_result": new_output,
                    "error_code": new_err_code,
                    "error_message": new_err_msg,
                }

        except asyncio.CancelledError:
            logger.info("Task %s execution cancelled", task_id)
            raise
        except RpcCallError as exc:
            logger.warning("Task %s RPC error on device %s: %s", task_id, device_id, exc)
            marked = await self._mark_task_failed(task_id, "DEVICE_RPC_ERROR", str(exc))
            if marked:
                callback_payload = {"task_id": task_id, "status": "failed", "error_code": "DEVICE_RPC_ERROR", "error_message": str(exc)}
        except Exception as exc:
            logger.exception("Task %s unexpected error: %s", task_id, exc)
            marked = await self._mark_task_failed(task_id, "INTERNAL_ERROR", str(exc))
            if marked:
                callback_payload = {"task_id": task_id, "status": "failed", "error_code": "INTERNAL_ERROR", "error_message": str(exc)}
        finally:
            lease_renewer.cancel()
            try:
                await lease_renewer
            except asyncio.CancelledError:
                pass

            # Cross-tenant hygiene: reset device environment before releasing lease (skipped on human_intervention)
            if should_env_reset and self.ws_hub.is_connected(device_id):
                try:
                    await self.ws_hub.call_rpc(device_id, "env.reset", cleanup_cfg, timeout=8.0)
                except Exception:
                    pass

            await self.lease.release(device_id, task_id)
            if acquired_device_lock:
                from app.services.wechat_ui_locator import device_exec_lock

                await device_exec_lock.release(device_id, device_lock_owner)

            async with self.db.session_factory() as session:
                dev = await session.get(Device, device_id)
                if dev is not None and dev.status == "busy":
                    if not self.ws_hub.is_connected(device_id):
                        dev.status = "offline"
                    elif self.ws_hub.is_paused(device_id):
                        dev.status = "paused"
                    else:
                        dev.status = "idle"
                    await session.commit()

            if callback_url and callback_payload:
                await self.webhooks.send(callback_url, webhook_secret, final_event, callback_payload)

    async def _mark_task_failed(self, task_id: str, code: str, message: str) -> bool:
        async with self.db.session_factory() as session:
            task = await session.get(Task, task_id)
            if task is None:
                return False
            res = await session.execute(
                update(Task)
                .where(Task.id == task_id, Task.status.in_(["queued", "leased", "running"]))
                .values(
                    status="failed",
                    error_code=code,
                    error_message=message,
                    finished_at=utcnow(),
                )
            )
            await session.commit()
            if (res.rowcount or 0) == 1:
                if task.digest_batch_id:
                    await self.digest.finalize_digest_batch_if_ready(session, task.digest_batch_id)
                return True
            return False

    async def _renew_lease_loop(
        self,
        device_id: str,
        task_id: str,
        owner_job: asyncio.Task[Any] | None,
    ) -> None:
        interval = max(5.0, settings.lease_ttl_sec / 3.0)
        while True:
            await asyncio.sleep(interval)
            ok = await self.lease.renew(device_id, task_id, settings.lease_ttl_sec)
            if not ok:
                logger.error("Lost lease for device %s on task %s; aborting execution", device_id, task_id)
                await self._mark_task_failed(task_id, "LEASE_LOST", f"Lost exclusive lease on device {device_id}")
                if owner_job is not None and not owner_job.done():
                    owner_job.cancel()
                return

    def metrics_snapshot(self) -> dict[str, Any]:
        return {
            "active_tasks": len(self._running_jobs),
            "leased_devices": len(self._device_to_task),
        }
