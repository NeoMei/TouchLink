from __future__ import annotations

from datetime import timedelta
from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Request
from pydantic import BaseModel, Field
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.auth import get_current_tenant, get_db_session
from app.db.models import DigestBatch, ObservedMessage, ScheduledJob, Tenant, utcnow

router = APIRouter(prefix="/api/v1", tags=["schedules-and-digests"])


class CreateScheduleRequest(BaseModel):
    name: str = Field(min_length=1, max_length=128)
    app_group_codes: list[str] = Field(default_factory=lambda: ["wechat_msg_check", "douyin_msg_check"])
    interval_seconds: int = Field(default=600, ge=30, le=86400)
    email_to: str = ""
    email_subject_prefix: str = "[微信/抖音新消息]"
    use_llm_summary: bool = True
    input_payload: dict[str, Any] = Field(default_factory=dict)
    enabled: bool = True
    run_immediately: bool = False


@router.post("/schedules")
async def create_schedule(
    req: CreateScheduleRequest,
    tenant: Tenant = Depends(get_current_tenant),
    session: AsyncSession = Depends(get_db_session),
):
    now = utcnow()
    job = ScheduledJob(
        tenant_id=tenant.id,
        name=req.name,
        app_group_codes=req.app_group_codes,
        interval_seconds=req.interval_seconds,
        email_to=req.email_to or tenant.default_email_to,
        email_subject_prefix=req.email_subject_prefix,
        use_llm_summary=req.use_llm_summary,
        input_payload=req.input_payload,
        enabled=req.enabled,
        next_run_at=now if req.run_immediately else now + timedelta(seconds=req.interval_seconds),
    )
    session.add(job)
    await session.commit()
    await session.refresh(job)
    return _serialize_job(job)


@router.get("/schedules")
async def list_schedules(
    tenant: Tenant = Depends(get_current_tenant),
    session: AsyncSession = Depends(get_db_session),
):
    res = await session.execute(select(ScheduledJob).where(ScheduledJob.tenant_id == tenant.id))
    return [_serialize_job(j) for j in res.scalars().all()]


@router.post("/schedules/{job_id}/trigger")
async def trigger_schedule_now(
    job_id: str,
    request: Request,
    tenant: Tenant = Depends(get_current_tenant),
    session: AsyncSession = Depends(get_db_session),
):
    job = await session.get(ScheduledJob, job_id)
    if job is None or job.tenant_id != tenant.id:
        raise HTTPException(status_code=404, detail="ScheduledJob not found")
    batch = await request.app.state.cron.trigger_job(session, job)
    if batch is None:
        raise HTTPException(status_code=400, detail="No enabled AppGroups matched for this schedule")
    await request.app.state.dispatcher.dispatch_once()
    return _serialize_batch(batch)


@router.get("/digests")
async def list_digests(
    limit: int = 20,
    tenant: Tenant = Depends(get_current_tenant),
    session: AsyncSession = Depends(get_db_session),
):
    res = await session.execute(
        select(DigestBatch)
        .where(DigestBatch.tenant_id == tenant.id)
        .order_by(DigestBatch.created_at.desc())
        .limit(min(limit, 100))
    )
    return [_serialize_batch(b) for b in res.scalars().all()]


@router.get("/digests/{batch_id}")
async def get_digest_detail(
    batch_id: str,
    tenant: Tenant = Depends(get_current_tenant),
    session: AsyncSession = Depends(get_db_session),
):
    batch = await session.get(DigestBatch, batch_id)
    if batch is None or batch.tenant_id != tenant.id:
        raise HTTPException(status_code=404, detail="DigestBatch not found")
    msg_res = await session.execute(
        select(ObservedMessage).where(ObservedMessage.reported_in_digest_id == batch.id)
    )
    data = _serialize_batch(batch)
    data["messages"] = [
        {
            "id": m.id,
            "platform": m.platform,
            "conversation": m.conversation,
            "content": m.content,
            "unread_count": m.unread_count,
            "msg_time_label": m.msg_time_label,
        }
        for m in msg_res.scalars().all()
    ]
    return data


def _serialize_job(j: ScheduledJob) -> dict[str, Any]:
    return {
        "id": j.id,
        "tenant_id": j.tenant_id,
        "name": j.name,
        "app_group_codes": j.app_group_codes,
        "interval_seconds": j.interval_seconds,
        "email_to": j.email_to,
        "email_subject_prefix": j.email_subject_prefix,
        "use_llm_summary": j.use_llm_summary,
        "enabled": j.enabled,
        "last_run_at": j.last_run_at.isoformat() if j.last_run_at else None,
        "next_run_at": j.next_run_at.isoformat() if j.next_run_at else None,
    }


def _serialize_batch(b: DigestBatch) -> dict[str, Any]:
    return {
        "id": b.id,
        "tenant_id": b.tenant_id,
        "scheduled_job_id": b.scheduled_job_id,
        "status": b.status,
        "app_group_codes": b.app_group_codes,
        "email_to": b.email_to,
        "new_message_count": b.new_message_count,
        "summary_text": b.summary_text,
        "email_subject": b.email_subject,
        "email_delivery_status": b.email_delivery_status,
        "outbox_path": b.outbox_path,
        "created_at": b.created_at.isoformat() if b.created_at else None,
        "finished_at": b.finished_at.isoformat() if b.finished_at else None,
    }
