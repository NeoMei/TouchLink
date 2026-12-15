from __future__ import annotations

import asyncio
import logging
from datetime import timedelta

from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import settings
from app.db.models import AppGroup, DigestBatch, ScheduledJob, Task, Tenant, utcnow
from app.db.session import DatabaseManager

logger = logging.getLogger("agent_server.cron")


class CronScheduler:
    """
    Periodic patrol scheduler: wakes up on interval_seconds, creates a DigestBatch,
    and enqueues per-AppGroup patrol tasks (e.g., wechat_msg_check + douyin_msg_check).
    """

    def __init__(self, db: DatabaseManager) -> None:
        self.db = db
        self._task: asyncio.Task[None] | None = None
        self._stop_event = asyncio.Event()

    def start(self) -> None:
        if self._task is None or self._task.done():
            self._stop_event.clear()
            self._task = asyncio.create_task(self._loop(), name="cron-scheduler")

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
            except Exception as exc:
                logger.exception("Cron scheduler tick error: %s", exc)
            try:
                await asyncio.wait_for(self._stop_event.wait(), timeout=settings.cron_poll_sec)
            except asyncio.TimeoutError:
                pass

    async def tick_once(self) -> list[str]:
        now = utcnow()
        created_batches: list[str] = []
        async with self.db.session_factory() as session:
            res = await session.execute(
                select(ScheduledJob).where(
                    ScheduledJob.enabled.is_(True),
                    (ScheduledJob.next_run_at.is_(None)) | (ScheduledJob.next_run_at <= now),
                )
            )
            due_jobs = list(res.scalars().all())
            for job in due_jobs:
                # Prevent backlog pileup: skip if a previous batch for this job is still running
                running_res = await session.execute(
                    select(DigestBatch.id).where(
                        DigestBatch.scheduled_job_id == job.id,
                        DigestBatch.status == "running",
                    ).limit(1)
                )
                if running_res.scalar_one_or_none() is not None:
                    job.next_run_at = now + timedelta(seconds=max(30, job.interval_seconds))
                    await session.commit()
                    logger.info("Skipping scheduled job %s: previous digest batch still running", job.name)
                    continue

                batch = await self.trigger_job(session, job)
                if batch is not None:
                    created_batches.append(batch.id)
        return created_batches

    async def trigger_job(self, session: AsyncSession, job: ScheduledJob) -> DigestBatch | None:
        tenant = await session.get(Tenant, job.tenant_id)
        if tenant is None or tenant.status != "active":
            return None

        codes = list(job.app_group_codes or [])
        if not codes:
            return None

        grp_res = await session.execute(
            select(AppGroup).where(
                AppGroup.tenant_id == tenant.id,
                AppGroup.code.in_(codes),
                AppGroup.enabled.is_(True),
            )
        )
        groups_by_code = {g.code: g for g in grp_res.scalars().all()}
        ordered_groups = [groups_by_code[c] for c in codes if c in groups_by_code]
        if not ordered_groups:
            return None

        email_to = job.email_to or tenant.default_email_to or settings.default_email_to
        batch = DigestBatch(
            tenant_id=tenant.id,
            scheduled_job_id=job.id,
            status="running",
            app_group_codes=[g.code for g in ordered_groups],
            email_to=email_to,
            email_subject_prefix=job.email_subject_prefix,
            use_llm_summary=job.use_llm_summary,
        )
        session.add(batch)
        await session.flush()

        for idx, grp in enumerate(ordered_groups):
            task = Task(
                tenant_id=tenant.id,
                app_group_id=grp.id,
                digest_batch_id=batch.id,
                priority=max(1, 10 - idx),
                status="queued",
                input_payload=dict(job.input_payload or {}),
                max_steps=grp.default_max_steps,
                callback_url=tenant.default_callback_url,
            )
            session.add(task)

        now = utcnow()
        job.last_run_at = now
        job.next_run_at = now + timedelta(seconds=max(30, job.interval_seconds))
        await session.commit()
        logger.info("Triggered scheduled patrol job %s -> batch %s (%s)", job.name, batch.id, batch.app_group_codes)
        return batch
