from __future__ import annotations

import asyncio
import logging
from datetime import datetime, timedelta, timezone

from sqlalchemy import select

from app.config import settings
from app.db.models import AppGroup, Device, ServiceSubscription, Task, User, utcnow
from app.db.session import DatabaseManager
from app.gateway.ws_hub import DeviceWsHub
from app.services.wechat_ui_locator import device_exec_lock

logger = logging.getLogger("agent_server.wechat_cs_patrol")


def _as_utc(dt: datetime | None) -> datetime | None:
    if dt is None:
        return None
    if dt.tzinfo is None:
        return dt.replace(tzinfo=timezone.utc)
    return dt


class WeChatCsAutoPatrolScheduler:
    """
    24h automatic patrol scheduler for Official Managed WeChat Customer Service subscriptions.
    Evaluates `auto_reply_enabled`, `mode`, `poll_interval_sec`, device availability,
    and active task / MCP device mutex before enqueuing a `wechat_cs_agent` Task.
    """

    def __init__(
        self,
        db: DatabaseManager,
        ws_hub: DeviceWsHub,
        dispatcher=None,
    ) -> None:
        self.db = db
        self.ws_hub = ws_hub
        self.dispatcher = dispatcher
        self._task: asyncio.Task[None] | None = None
        self._stop_event = asyncio.Event()

    def start(self) -> None:
        if self._task is None or self._task.done():
            self._stop_event.clear()
            self._task = asyncio.create_task(self._loop(), name="wechat-cs-auto-patrol")

    async def stop(self) -> None:
        self._stop_event.set()
        if self._task is not None:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
                pass

    async def _loop(self) -> None:
        while not self._stop_event.is_set():
            try:
                await self.tick_once()
                from app.services.wechat_operator_relay import retry_pending_customer_forwards
                await retry_pending_customer_forwards(self.db, self.ws_hub)
            except Exception as exc:
                logger.exception("WeChat CS auto-patrol tick error: %s", exc)
            try:
                await asyncio.wait_for(self._stop_event.wait(), timeout=settings.wechat_cs_patrol_tick_sec)
            except asyncio.TimeoutError:
                pass

    async def tick_once(self, *, now: datetime | None = None) -> list[str]:
        cur = _as_utc(now) or utcnow()
        created_task_ids: list[str] = []

        async with self.db.session_factory() as session:
            res = await session.execute(
                select(ServiceSubscription).where(
                    ServiceSubscription.service_code == "wechat_cs",
                    ServiceSubscription.status == "active",
                    ServiceSubscription.auto_reply_enabled.is_(True),
                    ServiceSubscription.external_reply_only.is_(False),
                    ServiceSubscription.channel_type == "device_wechat",
                    ServiceSubscription.mode.in_(["official_agent", "hybrid"]),
                )
            )
            subs = list(res.scalars().all())
            for sub in subs:
                exp = _as_utc(sub.expires_at)
                if exp is not None and exp < cur:
                    continue

                interval = max(10, int(sub.poll_interval_sec or 30))
                last_at = _as_utc(sub.last_patrol_at)
                if last_at is not None and (cur - last_at) < timedelta(seconds=interval):
                    continue

                user = await session.get(User, sub.user_id)
                if user is None:
                    continue

                # Deterministic routing: MUST use the bound device only; NEVER fall back to another online phone
                target_dev_id = (sub.bound_device_id or "").strip()
                if not target_dev_id or not self.ws_hub.is_connected(target_dev_id):
                    continue
                bound_dev = await session.get(Device, target_dev_id)
                if bound_dev is not None and user.role != "admin":
                    owner_ok = bound_dev.owner_user_id in (None, user.id)
                    tenant_ok = bool(user.tenant_id and bound_dev.tenant_id == user.tenant_id)
                    if not (owner_ok or tenant_ok):
                        continue

                # Skip if external MCP / outbound API is actively operating this phone
                if device_exec_lock.is_locked(target_dev_id):
                    continue

                # Prevent backlog pileup: skip if there is already a queued/leased/running task on this device
                busy_res = await session.execute(
                    select(Task.id)
                    .where(
                        Task.assigned_device_id == target_dev_id,
                        Task.status.in_(["queued", "leased", "running"]),
                    )
                    .limit(1)
                )
                if busy_res.scalar_one_or_none() is not None:
                    continue

                tenant_id = user.tenant_id or ""
                ag = None
                if tenant_id:
                    ag = (
                        await session.execute(
                            select(AppGroup).where(
                                AppGroup.tenant_id == tenant_id,
                                AppGroup.code == "wechat_cs_agent",
                            )
                        )
                    ).scalar_one_or_none()
                    if ag is None:
                        ag = AppGroup(
                            tenant_id=tenant_id,
                            code="wechat_cs_agent",
                            name="微信智能客服托管 Agent",
                            target_packages=["com.tencent.mm"],
                            required_capabilities=["intent", "a11y"],
                            policy_json={"preferred_capabilities": ["esp32_touch"], "humanize": "stealth"},
                            handler_type="wechat_cs_agent",
                            handler_config_json={},
                        )
                        session.add(ag)
                        await session.flush()

                task = Task(
                    tenant_id=tenant_id,
                    app_group_id=ag.id if ag else "",
                    assigned_device_id=target_dev_id,
                    status="queued",
                    input_payload={
                        "subscription_id": sub.id,
                        "user_id": user.id,
                        "wechat_account_name": sub.wechat_account_name,
                        "wechat_clone_slot": sub.wechat_clone_slot,
                        "binding_version": int(sub.binding_version or 1),
                        "strict_device_id": target_dev_id,
                        "dry_run": False,
                        "max_replies": 3,
                        "trigger": "auto_patrol",
                    },
                    max_steps=24,
                )
                session.add(task)
                sub.last_patrol_at = cur
                await session.flush()
                created_task_ids.append(task.id)

            if created_task_ids:
                await session.commit()

        if created_task_ids and self.dispatcher is not None:
            self.dispatcher.request_dispatch()
            logger.info("WeChat CS auto-patrol dispatched %d tasks: %s", len(created_task_ids), created_task_ids)
        return created_task_ids
