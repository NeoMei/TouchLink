from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Query, Request, status
from pydantic import BaseModel, Field
from sqlalchemy import select, update
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import settings
from app.core.auth import get_current_tenant, get_db_session
from app.core.security import validate_webhook_url
from app.db.models import AppGroup, Task, TaskStep, Tenant

router = APIRouter(prefix="/api/v1/tasks", tags=["tasks"])


class CreateTaskRequest(BaseModel):
    app_group_code: str
    input_payload: dict[str, Any] = Field(default_factory=dict)
    external_ref_id: str | None = None
    priority: int = Field(default=5, ge=1, le=20)
    max_steps: int | None = Field(default=None, ge=1, le=80)
    callback_url: str = ""


@router.post("", status_code=status.HTTP_202_ACCEPTED)
async def create_task(
    req: CreateTaskRequest,
    request: Request,
    tenant: Tenant = Depends(get_current_tenant),
    session: AsyncSession = Depends(get_db_session),
):
    effective_cb = (req.callback_url or tenant.default_callback_url).strip()
    if effective_cb:
        try:
            validate_webhook_url(effective_cb, allow_private=settings.effective_allow_private_webhooks)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=f"Invalid callback_url: {exc}") from exc

    if req.external_ref_id:
        existing_res = await session.execute(
            select(Task).where(
                Task.tenant_id == tenant.id,
                Task.external_ref_id == req.external_ref_id,
            )
        )
        existing = existing_res.scalar_one_or_none()
        if existing is not None:
            return _serialize_task(existing)

    grp_res = await session.execute(
        select(AppGroup).where(
            AppGroup.tenant_id == tenant.id,
            AppGroup.code == req.app_group_code,
            AppGroup.enabled.is_(True),
        )
    )
    grp = grp_res.scalar_one_or_none()
    if grp is None:
        raise HTTPException(status_code=404, detail=f"AppGroup not found or disabled: {req.app_group_code}")

    task = Task(
        tenant_id=tenant.id,
        app_group_id=grp.id,
        external_ref_id=req.external_ref_id,
        priority=req.priority,
        status="queued",
        input_payload=req.input_payload,
        max_steps=req.max_steps or grp.default_max_steps,
        callback_url=req.callback_url or tenant.default_callback_url,
    )
    session.add(task)
    await session.commit()
    await session.refresh(task)

    # Kick dispatcher immediately instead of waiting for next poll tick
    await request.app.state.dispatcher.dispatch_once()
    return _serialize_task(task)


@router.get("")
async def list_tasks(
    limit: int = 30,
    tenant: Tenant = Depends(get_current_tenant),
    session: AsyncSession = Depends(get_db_session),
):
    res = await session.execute(
        select(Task)
        .where(Task.tenant_id == tenant.id)
        .order_by(Task.created_at.desc())
        .limit(min(limit, 100))
    )
    return [_serialize_task(t) for t in res.scalars().all()]


@router.get("/{task_id}")
async def get_task_detail(
    task_id: str,
    tenant: Tenant = Depends(get_current_tenant),
    session: AsyncSession = Depends(get_db_session),
):
    task = await session.get(Task, task_id)
    if task is None or task.tenant_id != tenant.id:
        raise HTTPException(status_code=404, detail="Task not found")
    steps_res = await session.execute(
        select(TaskStep).where(TaskStep.task_id == task.id).order_by(TaskStep.step_no.asc())
    )
    data = _serialize_task(task)
    data["steps"] = [
        {
            "step_no": s.step_no,
            "rpc_method": s.rpc_method,
            "executor_requested": s.executor_requested,
            "executor_actual": s.executor_actual,
            "fallback_reason": s.fallback_reason,
            "status": s.status,
            "latency_ms": s.latency_ms,
            "observation_summary": s.observation_summary,
            "analysis_decision": s.analysis_decision,
            "created_at": s.created_at.isoformat(),
        }
        for s in steps_res.scalars().all()
    ]
    return data


@router.post("/{task_id}/cancel")
async def cancel_task(
    task_id: str,
    request: Request,
    tenant: Tenant = Depends(get_current_tenant),
    session: AsyncSession = Depends(get_db_session),
):
    task = await session.get(Task, task_id)
    if task is None or task.tenant_id != tenant.id:
        raise HTTPException(status_code=404, detail="Task not found")
    ok = await request.app.state.dispatcher.cancel_task(task_id, reason="Cancelled via API")
    return {"ok": ok, "task_id": task_id}


@router.post("/{task_id}/resume")
async def resume_task(
    task_id: str,
    request: Request,
    approve_pending_action: bool = Query(
        default=False,
        description="Approve the pending SafetyGate action once (TOCTOU-bound to the paused screen's tree_hash).",
    ),
    tenant: Tenant = Depends(get_current_tenant),
    session: AsyncSession = Depends(get_db_session),
):
    task = await session.get(Task, task_id)
    if task is None or task.tenant_id != tenant.id:
        raise HTTPException(status_code=404, detail="Task not found")
    if task.status != "human_intervention":
        raise HTTPException(status_code=409, detail=f"Task status is {task.status}, cannot resume")
    ctx_state = dict(task.context_state or {})
    pending_hash = str(ctx_state.pop("_pending_safety_tree_hash", "") or "").strip()
    pending_action = ctx_state.pop("_pending_safety_action", None)
    ctx_state.pop("_approved_safety_tree_hash", None)
    ctx_state.pop("_approved_safety_action", None)
    if approve_pending_action:
        if (
            not pending_hash or pending_hash == "*" or not isinstance(pending_action, dict)
            or not pending_action.get("type") or not ctx_state.get("_preferred_device_id")
        ):
            raise HTTPException(status_code=409, detail="No pending action with a valid screen and device")
        ctx_state["_approved_safety_tree_hash"] = pending_hash
        ctx_state["_approved_safety_action"] = pending_action

    # A concurrent resume must not put an already-dispatched approval back into the queue.
    result = await session.execute(
        update(Task)
        .where(
            Task.id == task_id, Task.tenant_id == tenant.id,
            Task.status == "human_intervention", Task.step_count == task.step_count,
        )
        .values(context_state=ctx_state, status="queued", assigned_device_id=None, error_code="", error_message="")
    )
    if result.rowcount != 1:
        raise HTTPException(status_code=409, detail="Task is no longer paused at this step")
    await session.commit()
    await request.app.state.dispatcher.dispatch_once()
    return _serialize_task(task)


def _serialize_task(t: Task) -> dict[str, Any]:
    return {
        "id": t.id,
        "tenant_id": t.tenant_id,
        "app_group_id": t.app_group_id,
        "digest_batch_id": t.digest_batch_id,
        "external_ref_id": t.external_ref_id,
        "assigned_device_id": t.assigned_device_id,
        "priority": t.priority,
        "status": t.status,
        "step_count": t.step_count,
        "max_steps": t.max_steps,
        "input_payload": t.input_payload,
        "context_state": t.context_state,
        "output_result": t.output_result,
        "error_code": t.error_code,
        "error_message": t.error_message,
        "created_at": t.created_at.isoformat() if t.created_at else None,
        "started_at": t.started_at.isoformat() if t.started_at else None,
        "finished_at": t.finished_at.isoformat() if t.finished_at else None,
    }
