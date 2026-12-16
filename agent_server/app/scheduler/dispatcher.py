from __future__ import annotations

import asyncio
import logging
from typing import Any

from sqlalchemy import func, or_, select
from sqlalchemy.ext.asyncio import AsyncSession

from app.callbacks.webhook import WebhookDispatcher
from app.config import settings
from app.core.protocol import ObservationEnvelope, RpcExecutionResult
from app.db.models import AppGroup, AppSkill, Device, Task, TaskStep, Tenant, utcnow
from app.db.session import DatabaseManager
from app.gateway.ws_hub import DeviceWsHub, RpcCallError
from app.handlers.base import AppGroupConfig, HandlerDecision, TaskRuntimeContext
from app.handlers.registry import HandlerRegistry
from app.scheduler.backend import LeaseBackend
from app.services.digest_email import DigestEmailService

logger = logging.getLogger("agent_server.dispatcher")


class TaskDispatcher:
    """
    Multi-tenant scheduler & closed-loop task execution orchestrator:
    Queued Task -> Device Capability Match & Lease -> Reverse WS RPC Loop
    -> Structured Observation & Analysis -> env.reset -> Webhook & Digest Email.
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
        self._loop_task: asyncio.Task[None] | None = None
        self._stop_event = asyncio.Event()

    def start(self) -> None:
        if self._loop_task is None or self._loop_task.done():
            self._stop_event.clear()
            self._loop_task = asyncio.create_task(self._scheduler_loop(), name="task-dispatcher")

    async def stop(self) -> None:
        self._stop_event.set()
        if self._loop_task is not None:
            self._loop_task.cancel()
            try:
                await self._loop_task
            except asyncio.CancelledError:
                pass
        for job in list(self._running_jobs.values()):
            job.cancel()
        if self._running_jobs:
            await asyncio.gather(*self._running_jobs.values(), return_exceptions=True)
        self._running_jobs.clear()

    async def cancel_task(self, task_id: str, reason: str = "Cancelled by caller") -> bool:
        async with self.db.session_factory() as session:
            task = await session.get(Task, task_id)
            if task is None:
                return False
            device_id = task.assigned_device_id
            if task.status in ("queued", "leased", "running", "human_intervention"):
                task.status = "cancelled"
                task.error_code = "CANCELLED"
                task.error_message = reason
                task.finished_at = utcnow()
                await session.commit()
                if task.digest_batch_id:
                    await self.digest.finalize_digest_batch_if_ready(session, task.digest_batch_id)

        if device_id and self.ws_hub.is_connected(device_id):
            try:
                await self.ws_hub.call_rpc(
                    device_id,
                    "task.cancel",
                    {"task_id": task_id, "reason": reason},
                    timeout=5.0,
                )
            except Exception:
                pass

        running = self._running_jobs.get(task_id)
        if running and not running.done():
            running.cancel()
        return True

    async def handle_device_event(self, device_id: str, event_type: str, payload: dict[str, Any]) -> None:
        if event_type == "HUMAN_STOP_TRIGGERED":
            active_task_id = self._device_to_task.get(device_id)
            if active_task_id:
                reason = str(payload.get("reason", "手机端物理急停"))
                logger.warning("Device %s triggered human stop for task %s", device_id, active_task_id)
                await self.cancel_task(active_task_id, reason=reason)

    async def _scheduler_loop(self) -> None:
        while not self._stop_event.is_set():
            try:
                await self.dispatch_once()
                await self._sweep_stale_devices()
            except Exception as exc:
                logger.exception("Scheduler loop error: %s", exc)
            try:
                await asyncio.wait_for(self._stop_event.wait(), timeout=settings.scheduler_poll_sec)
            except asyncio.TimeoutError:
                pass

    async def _sweep_stale_devices(self) -> None:
        stale_ids = self.ws_hub.find_stale_devices(settings.heartbeat_timeout_sec)
        if not stale_ids:
            return
        async with self.db.session_factory() as session:
            for did in stale_ids:
                dev = await session.get(Device, did)
                if dev is not None and dev.status != "offline":
                    dev.status = "offline"
            await session.commit()

    async def dispatch_once(self) -> int:
        """Attempts to match queued tasks to eligible online devices. Returns count launched."""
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
                    task.status = "failed"
                    task.error_code = "INVALID_CONFIG"
                    task.error_message = "Tenant or AppGroup disabled/missing"
                    task.finished_at = utcnow()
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

                device = await self._select_eligible_device(session, tenant, group)
                if device is None:
                    continue

                acquired = await self.lease.acquire(device.id, task.id, settings.lease_ttl_sec)
                if not acquired:
                    continue

                task.status = "running"
                task.assigned_device_id = device.id
                task.started_at = utcnow()
                device.status = "busy"
                await session.commit()

                self._device_to_task[device.id] = task.id
                job = asyncio.create_task(
                    self._run_task(task.id, device.id),
                    name=f"task-{task.id}",
                )
                self._running_jobs[task.id] = job
                job.add_done_callback(lambda _, tid=task.id, did=device.id: self._cleanup_tracking(tid, did))
                launched += 1

        return launched

    def _cleanup_tracking(self, task_id: str, device_id: str) -> None:
        self._running_jobs.pop(task_id, None)
        if self._device_to_task.get(device_id) == task_id:
            self._device_to_task.pop(device_id, None)

    async def _select_eligible_device(
        self,
        session: AsyncSession,
        tenant: Tenant,
        group: AppGroup,
    ) -> Device | None:
        online_ids = self.ws_hub.connected_device_ids()
        if not online_ids:
            return None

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

        scored: list[tuple[tuple[int, int, int, int], Device]] = []
        for dev in candidates:
            # Multi-tenant isolation: dedicated devices belong strictly to their tenant
            if dev.tenant_id is not None and dev.tenant_id != tenant.id:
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

            is_dedicated = 1 if dev.tenant_id == tenant.id else 0
            pref_matches = len(preferred_caps.intersection(dev_caps))
            esp_ready_score = 1 if dev.esp32_touch_ready else (0 if dev.esp32_ready else -1)
            bat_score = dev.esp32_battery if dev.esp32_battery >= 0 else 50
            scored.append(((is_dedicated, pref_matches, esp_ready_score, bat_score), dev))

        if not scored:
            return None
        scored.sort(key=lambda item: item[0], reverse=True)
        return scored[0][1]

    async def _run_task(self, task_id: str, device_id: str) -> None:
        lease_renewer = asyncio.create_task(self._renew_lease_loop(device_id, task_id))
        final_event = "task.failed"
        callback_url = ""
        webhook_secret = ""
        callback_payload: dict[str, Any] = {}
        cleanup_cfg: dict[str, Any] = {"go_home": True, "clear_clipboard": True, "release_ble": True}

        try:
            async with self.db.session_factory() as session:
                task = await session.get(Task, task_id)
                if task is None:
                    return
                tenant = await session.get(Tenant, task.tenant_id)
                group = await session.get(AppGroup, task.app_group_id)
                if tenant is None or group is None:
                    return

                callback_url = task.callback_url or tenant.default_callback_url
                webhook_secret = tenant.webhook_secret
                cleanup_cfg = (group.policy_json or {}).get("cleanup_on_finish", cleanup_cfg)

                handler = self.handlers.get(group.handler_type)
                grp_cfg = AppGroupConfig(
                    code=group.code,
                    name=group.name,
                    target_packages=list(group.target_packages or []),
                    policy=dict(group.policy_json or {}),
                    handler_type=group.handler_type,
                    handler_config=dict(group.handler_config_json or {}),
                )
                device_row = await session.get(Device, device_id)
                dev_caps = list(device_row.capabilities or []) if device_row else []
                dev_pkgs = list(device_row.installed_packages or []) if device_row else []

                # Load matching AppSkill operational tips (for general cross-app groups, load all enabled tips)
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
                        "observe": "observe.snapshot",
                    }[decision.kind]
                    req_params = dict(decision.directive or {})
                    req_params.setdefault("task_id", task.id)
                    req_params.setdefault("step_id", ctx.step_count)

                    timeout_sec = max(10.0, group.step_timeout_ms / 1000.0)
                    raw_res = await self.ws_hub.call_rpc(device_id, rpc_method, req_params, timeout=timeout_sec)
                    parsed_res = RpcExecutionResult.model_validate(raw_res)
                    obs = parsed_res.observation or ObservationEnvelope()

                    next_decision = await handler.on_observation(ctx, grp_cfg, obs, parsed_res)
                    if next_decision.context_patch:
                        ctx.context_state.update(next_decision.context_patch)

                    step_row = TaskStep(
                        task_id=task.id,
                        step_no=ctx.step_count,
                        rpc_method=rpc_method,
                        request_json=req_params,
                        executor_requested=str(req_params.get("executor", "auto")),
                        executor_actual=parsed_res.executor_actual,
                        fallback_reason=parsed_res.fallback_reason,
                        status="ok" if parsed_res.ok else "error",
                        latency_ms=parsed_res.latency_ms,
                        observation_summary={
                            "pkg": obs.pkg,
                            "activity": obs.activity,
                            "node_count": obs.node_count,
                            "ime_visible": obs.ime_visible,
                            "window_count": obs.window_count,
                            "tree_hash": obs.tree_hash,
                            "screenshot_source": obs.screenshot_source,
                            "screenshot_blocked": obs.screenshot_blocked,
                            "som_overlay": obs.som_overlay,
                        },
                        analysis_decision=next_decision.model_dump(exclude={"directive"}),
                    )
                    session.add(step_row)
                    task.step_count = ctx.step_count
                    task.context_state = dict(ctx.context_state)
                    await session.commit()

                    decision = next_decision

                # Finalize task outcome
                if decision.kind == "complete":
                    output = dict(decision.output_result or {})
                    # Automatic cross-run deduplication if handler returned messages[]
                    raw_msgs = output.get("messages")
                    if isinstance(raw_msgs, list):
                        platform = str(output.get("platform") or group.code)
                        new_rows = await self.digest.record_and_filter_new_messages(
                            session=session,
                            tenant_id=task.tenant_id,
                            app_group_code=group.code,
                            platform=platform,
                            raw_messages=raw_msgs,
                            digest_batch_id=task.digest_batch_id,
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

                    task.status = "succeeded"
                    task.output_result = output
                    task.finished_at = utcnow()
                    final_event = "task.succeeded"
                elif decision.kind == "human_intervention":
                    task.status = "human_intervention"
                    task.error_code = "HUMAN_INTERVENTION"
                    task.error_message = decision.reason
                    task.output_result = dict(decision.output_result or {})
                    final_event = "task.human_intervention"
                elif decision.kind == "fail":
                    task.status = "failed"
                    task.error_code = "HANDLER_FAILED"
                    task.error_message = decision.reason
                    task.finished_at = utcnow()
                    final_event = "task.failed"
                else:
                    task.status = "failed"
                    task.error_code = "MAX_STEPS_EXCEEDED"
                    task.error_message = f"Exceeded max_steps={ctx.max_steps}"
                    task.finished_at = utcnow()
                    final_event = "task.failed"

                await session.commit()

                if task.digest_batch_id:
                    await self.digest.finalize_digest_batch_if_ready(session, task.digest_batch_id)

                callback_payload = {
                    "task_id": task.id,
                    "tenant_id": task.tenant_id,
                    "app_group_code": group.code,
                    "status": task.status,
                    "step_count": task.step_count,
                    "output_result": task.output_result,
                    "error_code": task.error_code,
                    "error_message": task.error_message,
                }

        except asyncio.CancelledError:
            logger.info("Task %s execution cancelled", task_id)
            raise
        except RpcCallError as exc:
            logger.warning("Task %s RPC error on device %s: %s", task_id, device_id, exc)
            await self._mark_task_failed(task_id, "DEVICE_RPC_ERROR", str(exc))
            callback_payload = {"task_id": task_id, "status": "failed", "error_code": "DEVICE_RPC_ERROR", "error_message": str(exc)}
        except Exception as exc:
            logger.exception("Task %s unexpected error: %s", task_id, exc)
            await self._mark_task_failed(task_id, "INTERNAL_ERROR", str(exc))
            callback_payload = {"task_id": task_id, "status": "failed", "error_code": "INTERNAL_ERROR", "error_message": str(exc)}
        finally:
            lease_renewer.cancel()
            try:
                await lease_renewer
            except asyncio.CancelledError:
                pass

            # Cross-tenant hygiene: reset device environment before releasing lease
            if self.ws_hub.is_connected(device_id):
                try:
                    await self.ws_hub.call_rpc(device_id, "env.reset", cleanup_cfg, timeout=8.0)
                except Exception:
                    pass

            await self.lease.release(device_id, task_id)

            async with self.db.session_factory() as session:
                dev = await session.get(Device, device_id)
                if dev is not None and dev.status == "busy":
                    dev.status = "idle" if self.ws_hub.is_connected(device_id) else "offline"
                    await session.commit()

            if callback_url and callback_payload:
                await self.webhooks.send(callback_url, webhook_secret, final_event, callback_payload)

    async def _mark_task_failed(self, task_id: str, code: str, message: str) -> None:
        async with self.db.session_factory() as session:
            task = await session.get(Task, task_id)
            if task is not None and task.status in ("queued", "leased", "running"):
                task.status = "failed"
                task.error_code = code
                task.error_message = message
                task.finished_at = utcnow()
                await session.commit()
                if task.digest_batch_id:
                    await self.digest.finalize_digest_batch_if_ready(session, task.digest_batch_id)

    async def _renew_lease_loop(self, device_id: str, task_id: str) -> None:
        interval = max(5.0, settings.lease_ttl_sec / 3.0)
        while True:
            await asyncio.sleep(interval)
            await self.lease.renew(device_id, task_id, settings.lease_ttl_sec)
