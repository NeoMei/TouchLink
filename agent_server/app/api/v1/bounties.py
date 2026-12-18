from __future__ import annotations

import hashlib
import json
from datetime import timedelta
from pathlib import Path
from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Query, Request, status
from fastapi.responses import FileResponse
from pydantic import BaseModel, Field
from sqlalchemy import func, or_, select
from sqlalchemy.ext.asyncio import AsyncSession

from app.api.v1.blueprints import _check_public_safety, _ensure_workflow_dsl_app_group
from app.config import settings
from app.core.auth import get_current_user, get_db_session
from app.db.models import (
    AppGroup,
    Device,
    Task,
    TaskBlueprint,
    TaskBounty,
    TaskStep,
    TaskSubmission,
    Tenant,
    User,
    Wallet,
    resolve_device_type,
    utcnow,
)
from app.services.wallet_ledger import (
    InsufficientFundsError,
    freeze_bounty_escrow,
    refund_bounty_escrow,
    release_bounty_reward,
)

router = APIRouter(prefix="/api/v1", tags=["bounties-executions"])


def _calc_unit_costs(reward_cents: int, hw_bonus_cents: int, royalty_bps: int) -> tuple[int, int, int]:
    base_and_hw = max(0, reward_cents) + max(0, hw_bonus_cents)
    if base_and_hw == 0:
        return 0, 0, 0
    fee = (base_and_hw * settings.platform_fee_bps) // 10000
    royalty = (base_and_hw * max(0, royalty_bps)) // 10000
    return fee, royalty, base_and_hw + fee + royalty


def _serialize_bounty(
    b: TaskBounty,
    bp: TaskBlueprint | None = None,
    publisher_name: str = "",
    device_caps: set[str] | None = None,
    device_pkgs: set[str] | None = None,
) -> dict[str, Any]:
    remaining = max(0, b.quota_total - b.quota_claimed)
    eligible = True
    ineligible_reason = ""
    if device_caps is not None:
        req_caps = set(b.required_capabilities or [])
        missing_caps = req_caps - device_caps
        if missing_caps:
            eligible = False
            ineligible_reason = f"缺少能力: {', '.join(sorted(missing_caps))}"
    if eligible and device_pkgs is not None and device_pkgs:
        req_pkgs = set(b.required_packages or [])
        missing_pkgs = req_pkgs - device_pkgs
        if missing_pkgs:
            eligible = False
            ineligible_reason = f"未安装目标 App: {', '.join(sorted(missing_pkgs))}"

    return {
        "id": b.id,
        "blueprint_id": b.blueprint_id,
        "blueprint_code": bp.code if bp else "",
        "blueprint_name": bp.name if bp else "",
        "blueprint_source_type": bp.source_type if bp else "",
        "blueprint_version": b.blueprint_version,
        "tenant_id": b.tenant_id,
        "publisher_user_id": b.publisher_user_id,
        "publisher_name": publisher_name or "平台/租户",
        "title": b.title,
        "description": b.description,
        "category": b.category,
        "visibility": b.visibility,
        "dispatch_mode": b.dispatch_mode,
        "input_payload": b.input_payload or {},
        "required_capabilities": b.required_capabilities or [],
        "required_packages": b.required_packages or [],
        "min_reputation": b.min_reputation,
        "quota_total": b.quota_total,
        "quota_claimed": b.quota_claimed,
        "quota_completed": b.quota_completed,
        "remaining_quota": remaining,
        "reward_cents": b.reward_cents,
        "hw_bonus_cents": b.hw_bonus_cents,
        "fee_cents_per_unit": b.fee_cents_per_unit,
        "royalty_cents_per_unit": b.royalty_cents_per_unit,
        "escrow_total_cents": b.escrow_total_cents,
        "escrow_remaining_cents": b.escrow_remaining_cents,
        "claim_ttl_seconds": b.claim_ttl_seconds,
        "verify_mode": b.verify_mode,
        "auto_approve_hours": b.auto_approve_hours,
        "status": b.status,
        "device_eligible": eligible,
        "ineligible_reason": ineligible_reason,
        "expires_at": b.expires_at.isoformat() if b.expires_at else None,
        "created_at": b.created_at.isoformat() if b.created_at else None,
        "published_at": b.published_at.isoformat() if b.published_at else None,
    }


def _evaluate_submission_auto_score(
    task: Task,
    steps: list[TaskStep],
    result_payload: dict[str, Any],
    bp: TaskBlueprint | None,
) -> tuple[int, dict[str, Any]]:
    checks: dict[str, Any] = {}
    score = 0

    # 1. Execution attestation (was it really executed via TouchLink engine?)
    has_steps = len(steps) > 0
    checks["has_execution_steps"] = has_steps
    checks["step_count"] = len(steps)
    if has_steps:
        score += 45
    elif task.status in ("await_submit", "succeeded"):
        score += 30

    # 2. Structured result payload presence
    has_payload = bool(result_payload)
    checks["has_result_payload"] = has_payload
    if has_payload:
        score += 30

    # 3. Blueprint required output fields check
    vpolicy = (bp.verification_policy_json or {}) if bp else {}
    req_fields = list(vpolicy.get("required_fields") or [])
    missing_fields = [f for f in req_fields if not result_payload.get(f)]
    checks["missing_required_fields"] = missing_fields
    if not missing_fields:
        score += 15

    # 4. Screenshot evidence check
    screenshots = [s.screenshot_ref for s in steps if s.screenshot_ref]
    checks["screenshot_count"] = len(screenshots)
    if screenshots or not vpolicy.get("require_evidence_screenshot"):
        score += 10

    return min(100, score), checks


@router.get("/dashboard/overview")
async def get_dashboard_overview(
    request: Request,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    online_ids = set(request.app.state.ws_hub.connected_device_ids())
    devices = list((await session.execute(select(Device))).scalars().all())
    bp_count = int((await session.execute(select(func.count(TaskBlueprint.id)))).scalar() or 0)
    bounty_published = int(
        (await session.execute(select(func.count(TaskBounty.id)).where(TaskBounty.status == "published"))).scalar() or 0
    )
    total_tasks = int((await session.execute(select(func.count(Task.id)))).scalar() or 0)
    running_tasks = int(
        (await session.execute(select(func.count(Task.id)).where(Task.status.in_(["queued", "running", "claimed"])))).scalar()
        or 0
    )
    succeeded_tasks = int(
        (await session.execute(select(func.count(Task.id)).where(Task.status.in_(["succeeded", "await_submit"])))).scalar()
        or 0
    )
    pending_reviews = int(
        (await session.execute(select(func.count(TaskSubmission.id)).where(TaskSubmission.review_status == "pending"))).scalar()
        or 0
    )
    escrow_sum = int((await session.execute(select(func.coalesce(func.sum(Wallet.frozen_escrow_cents), 0)))).scalar() or 0)
    earned_sum = int((await session.execute(select(func.coalesce(func.sum(Wallet.total_earned_cents), 0)))).scalar() or 0)

    recent_tasks = list(
        (await session.execute(select(Task).order_by(Task.created_at.desc()).limit(10))).scalars().all()
    )
    bp_map = {
        bp.id: bp.name
        for bp in (await session.execute(select(TaskBlueprint))).scalars().all()
    }
    grp_map = {
        g.id: g.name
        for g in (await session.execute(select(AppGroup))).scalars().all()
    }

    online_phones = sum(1 for d in devices if d.id in online_ids and resolve_device_type(d) == "phone")
    online_esp32 = sum(1 for d in devices if d.id in online_ids and resolve_device_type(d) == "esp32")
    total_phones = sum(1 for d in devices if resolve_device_type(d) == "phone")
    total_esp32 = sum(1 for d in devices if resolve_device_type(d) == "esp32")

    return {
        "metrics": {
            "total_devices": len(devices),
            "online_devices": len(online_ids),
            "total_phones": total_phones,
            "online_phones": online_phones,
            "total_esp32": total_esp32,
            "online_esp32": online_esp32,
            "esp32_ready_devices": sum(1 for d in devices if d.esp32_touch_ready or d.esp32_ready),
            "total_blueprints": bp_count,
            "published_bounties": bounty_published,
            "total_tasks": total_tasks,
            "running_tasks": running_tasks,
            "succeeded_tasks": succeeded_tasks,
            "pending_reviews": pending_reviews,
            "total_escrow_cents": escrow_sum,
            "total_rewards_earned_cents": earned_sum,
        },
        "recent_executions": [
            {
                "id": t.id,
                "title": bp_map.get(t.blueprint_id or "", "") or grp_map.get(t.app_group_id, t.app_group_id),
                "status": t.status,
                "assigned_device_id": t.assigned_device_id,
                "step_count": t.step_count,
                "bounty_id": t.bounty_id,
                "created_at": t.created_at.isoformat() if t.created_at else None,
            }
            for t in recent_tasks
        ],
    }


class CreateBountyRequest(BaseModel):
    blueprint_id: str
    title: str = Field(..., min_length=1, max_length=200)
    description: str = ""
    category: str = ""
    visibility: str = "private"  # private | tenant | public
    dispatch_mode: str = "pull_marketplace"  # pull_marketplace | push_managed
    input_payload: dict[str, Any] = Field(default_factory=dict)
    required_capabilities: list[str] | None = None
    required_packages: list[str] | None = None
    min_reputation: int = Field(default=0, ge=0, le=100)
    quota_total: int = Field(default=1, ge=1, le=500)
    reward_cents: int = Field(default=0, ge=0, le=1000000)
    hw_bonus_cents: int = Field(default=0, ge=0, le=500000)
    claim_ttl_seconds: int = Field(default=900, ge=120, le=7200)
    verify_mode: str = "auto"  # auto | vlm_assisted | manual
    auto_approve_hours: int = Field(default=24, ge=1, le=168)
    expires_hours: int = Field(default=72, ge=1, le=720)
    publish_immediately: bool = True
    auto_trigger_push_task: bool = False
    preferred_device_id: str = ""


@router.post("/bounties", status_code=status.HTTP_201_CREATED)
async def create_bounty(
    req: CreateBountyRequest,
    request: Request,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    bp = await session.get(TaskBlueprint, req.blueprint_id)
    if bp is None:
        raise HTTPException(status_code=404, detail=f"Blueprint not found: {req.blueprint_id}")
    if req.visibility not in ("private", "tenant", "public"):
        raise HTTPException(status_code=400, detail="Invalid visibility")
    if req.dispatch_mode not in ("pull_marketplace", "push_managed"):
        raise HTTPException(status_code=400, detail="Invalid dispatch_mode")

    req_pkgs = req.required_packages if req.required_packages is not None else list(bp.target_packages or [])
    _check_public_safety(req.visibility, req_pkgs)
    if req.visibility == "public" and bp.visibility == "private" and bp.source_type == "builtin_handler" and "wechat" in bp.code:
        raise HTTPException(
            status_code=400,
            detail="涉及个人微信数据的内置蓝图默认仅允许 private/tenant 私有发布，禁止公开悬赏",
        )

    req_caps = req.required_capabilities if req.required_capabilities is not None else list(bp.required_capabilities or ["intent", "a11y"])
    fee_unit, royalty_unit, unit_total = _calc_unit_costs(req.reward_cents, req.hw_bonus_cents, bp.royalty_bps)
    escrow_total = unit_total * req.quota_total

    now = utcnow()
    bounty = TaskBounty(
        blueprint_id=bp.id,
        blueprint_version=bp.version,
        tenant_id=bp.tenant_id or user.tenant_id,
        publisher_user_id=user.id,
        title=req.title.strip(),
        description=req.description.strip() or bp.description,
        category=req.category.strip() or bp.category,
        visibility=req.visibility,
        dispatch_mode=req.dispatch_mode,
        input_payload=req.input_payload,
        required_capabilities=req_caps,
        required_packages=req_pkgs,
        min_reputation=req.min_reputation,
        quota_total=req.quota_total,
        reward_cents=req.reward_cents,
        hw_bonus_cents=req.hw_bonus_cents,
        fee_cents_per_unit=fee_unit,
        royalty_cents_per_unit=royalty_unit,
        escrow_total_cents=escrow_total if req.publish_immediately else 0,
        escrow_remaining_cents=escrow_total if req.publish_immediately else 0,
        claim_ttl_seconds=req.claim_ttl_seconds,
        verify_mode=req.verify_mode,
        auto_approve_hours=req.auto_approve_hours,
        status="published" if req.publish_immediately else "draft",
        expires_at=now + timedelta(hours=req.expires_hours),
        published_at=now if req.publish_immediately else None,
    )
    session.add(bounty)
    await session.flush()

    if req.publish_immediately and escrow_total > 0:
        try:
            await freeze_bounty_escrow(
                session,
                publisher_user_id=user.id,
                bounty_id=bounty.id,
                amount_cents=escrow_total,
                memo=f"发布悬赏《{bounty.title}》({bounty.quota_total} 份)",
            )
        except InsufficientFundsError as exc:
            await session.rollback()
            raise HTTPException(status_code=402, detail=str(exc)) from exc

    spawned_task_id = None
    if req.publish_immediately and req.dispatch_mode == "push_managed" and req.auto_trigger_push_task:
        task = await _spawn_execution_task(
            session,
            bounty=bounty,
            bp=bp,
            worker_user_id=user.id,
            status_val="queued",
            preferred_device_id=req.preferred_device_id,
        )
        bounty.quota_claimed += 1
        spawned_task_id = task.id

    await session.commit()
    await session.refresh(bounty)
    if spawned_task_id:
        await request.app.state.dispatcher.dispatch_once()

    out = _serialize_bounty(bounty, bp, publisher_name=user.display_name or user.username)
    if spawned_task_id:
        out["spawned_task_id"] = spawned_task_id
    return out


async def _spawn_execution_task(
    session: AsyncSession,
    *,
    bounty: TaskBounty,
    bp: TaskBlueprint,
    worker_user_id: str,
    status_val: str = "claimed",
    preferred_device_id: str = "",
) -> Task:
    tenant_id = bounty.tenant_id or bp.tenant_id
    if not tenant_id:
        t = (await session.execute(select(Tenant).limit(1))).scalar_one_or_none()
        if t is None:
            raise HTTPException(status_code=400, detail="No tenant found")
        tenant_id = t.id

    grp: AppGroup | None = None
    if bp.app_group_code and bp.app_group_code != "workflow_dsl_runner":
        grp = (
            await session.execute(
                select(AppGroup).where(AppGroup.tenant_id == tenant_id, AppGroup.code == bp.app_group_code)
            )
        ).scalar_one_or_none()
    if grp is None:
        grp = await _ensure_workflow_dsl_app_group(session, tenant_id)

    ctx: dict[str, Any] = {}
    if preferred_device_id.strip():
        ctx["_preferred_device_id"] = preferred_device_id.strip()

    task = Task(
        tenant_id=tenant_id,
        app_group_id=grp.id,
        bounty_id=bounty.id,
        blueprint_id=bp.id,
        worker_user_id=worker_user_id,
        priority=8 if bounty.reward_cents > 0 else 5,
        status=status_val,
        input_payload=dict(bounty.input_payload or {}),
        context_state=ctx,
        max_steps=grp.default_max_steps,
        claim_expires_at=utcnow() + timedelta(seconds=bounty.claim_ttl_seconds) if status_val == "claimed" else None,
    )
    session.add(task)
    await session.flush()
    return task


@router.get("/bounties")
async def list_bounties(
    scope: str = Query(default="all"),  # all | marketplace | private | mine
    category: str = Query(default=""),
    status_filter: str = Query(default="", alias="status"),
    device_id: str = Query(default=""),
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    q = select(TaskBounty)
    if scope == "marketplace":
        q = q.where(TaskBounty.visibility == "public", TaskBounty.status == "published")
    elif scope == "private":
        conds = [TaskBounty.publisher_user_id == user.id]
        if user.tenant_id:
            conds.append(TaskBounty.tenant_id == user.tenant_id)
        q = q.where(TaskBounty.visibility.in_(["private", "tenant"]), or_(*conds))
    elif scope == "mine":
        q = q.where(TaskBounty.publisher_user_id == user.id)
    elif user.role != "admin":
        conds = [
            TaskBounty.visibility == "public",
            TaskBounty.publisher_user_id == user.id,
        ]
        if user.tenant_id:
            conds.append(TaskBounty.tenant_id == user.tenant_id)
        q = q.where(or_(*conds))

    if category.strip():
        q = q.where(TaskBounty.category == category.strip())
    if status_filter.strip():
        q = q.where(TaskBounty.status == status_filter.strip())

    rows = list((await session.execute(q.order_by(TaskBounty.created_at.desc()).limit(100))).scalars().all())
    bp_map = {bp.id: bp for bp in (await session.execute(select(TaskBlueprint))).scalars().all()}
    user_map = {u.id: (u.display_name or u.username) for u in (await session.execute(select(User))).scalars().all()}

    dev_caps: set[str] | None = None
    dev_pkgs: set[str] | None = None
    if device_id.strip():
        dev = await session.get(Device, device_id.strip())
        if dev is not None:
            dev_caps = set(dev.capabilities or [])
            dev_pkgs = set(dev.installed_packages or [])

    return [
        _serialize_bounty(
            b,
            bp=bp_map.get(b.blueprint_id),
            publisher_name=user_map.get(b.publisher_user_id or "", "平台/租户"),
            device_caps=dev_caps,
            device_pkgs=dev_pkgs,
        )
        for b in rows
    ]


@router.get("/bounties/{bounty_id}")
async def get_bounty_detail(
    bounty_id: str,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    b = await session.get(TaskBounty, bounty_id)
    if b is None:
        raise HTTPException(status_code=404, detail="Bounty not found")
    bp = await session.get(TaskBlueprint, b.blueprint_id)
    pub = await session.get(User, b.publisher_user_id) if b.publisher_user_id else None
    out = _serialize_bounty(b, bp=bp, publisher_name=(pub.display_name or pub.username) if pub else "平台/租户")
    out["blueprint"] = {
        "id": bp.id,
        "code": bp.code,
        "name": bp.name,
        "source_type": bp.source_type,
        "input_schema_json": bp.input_schema_json,
        "output_schema_json": bp.output_schema_json,
        "dsl_steps_count": len((bp.dsl_json or {}).get("steps") or []),
    } if bp else None
    return out


@router.post("/bounties/{bounty_id}/publish")
async def publish_bounty(
    bounty_id: str,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    b = await session.get(TaskBounty, bounty_id)
    if b is None:
        raise HTTPException(status_code=404, detail="Bounty not found")
    if user.role != "admin" and b.publisher_user_id != user.id:
        raise HTTPException(status_code=403, detail="Only publisher or admin can publish")
    if b.status not in ("draft", "paused"):
        raise HTTPException(status_code=409, detail=f"Cannot publish bounty in status {b.status}")

    bp = await session.get(TaskBlueprint, b.blueprint_id)
    if b.status == "draft":
        _, _, unit_total = _calc_unit_costs(b.reward_cents, b.hw_bonus_cents, bp.royalty_bps if bp else 0)
        escrow_total = unit_total * b.quota_total
        if escrow_total > 0:
            try:
                await freeze_bounty_escrow(
                    session,
                    publisher_user_id=b.publisher_user_id or user.id,
                    bounty_id=b.id,
                    amount_cents=escrow_total,
                    memo=f"上架悬赏《{b.title}》冻结托管金",
                )
            except InsufficientFundsError as exc:
                raise HTTPException(status_code=402, detail=str(exc)) from exc
            b.escrow_total_cents = escrow_total
            b.escrow_remaining_cents = escrow_total
        b.published_at = utcnow()
    b.status = "published"
    await session.commit()
    return _serialize_bounty(b, bp=bp)


@router.post("/bounties/{bounty_id}/pause")
async def pause_bounty(
    bounty_id: str,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    b = await session.get(TaskBounty, bounty_id)
    if b is None:
        raise HTTPException(status_code=404, detail="Bounty not found")
    if user.role != "admin" and b.publisher_user_id != user.id:
        raise HTTPException(status_code=403, detail="Forbidden")
    b.status = "paused"
    await session.commit()
    return _serialize_bounty(b)


@router.post("/bounties/{bounty_id}/cancel")
async def cancel_bounty(
    bounty_id: str,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    b = await session.get(TaskBounty, bounty_id)
    if b is None:
        raise HTTPException(status_code=404, detail="Bounty not found")
    if user.role != "admin" and b.publisher_user_id != user.id:
        raise HTTPException(status_code=403, detail="Forbidden")
    if b.status in ("cancelled", "completed"):
        return _serialize_bounty(b)

    refund_amt = b.escrow_remaining_cents
    b.status = "cancelled"
    b.escrow_remaining_cents = 0
    if refund_amt > 0:
        await refund_bounty_escrow(
            session,
            publisher_user_id=b.publisher_user_id,
            bounty_id=b.id,
            amount_cents=refund_amt,
            reason=f"下架悬赏《{b.title}》退回剩余托管金",
        )
    await session.commit()
    return _serialize_bounty(b)


class ClaimBountyRequest(BaseModel):
    device_id: str = ""
    start_immediately: bool = False


@router.post("/bounties/{bounty_id}/claim", status_code=status.HTTP_201_CREATED)
async def claim_bounty(
    bounty_id: str,
    req: ClaimBountyRequest,
    request: Request,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    b = await session.get(TaskBounty, bounty_id)
    if b is None:
        raise HTTPException(status_code=404, detail="Bounty not found")
    if b.status != "published":
        raise HTTPException(status_code=409, detail=f"Bounty is not open for claims (status={b.status})")
    if b.quota_claimed >= b.quota_total:
        raise HTTPException(status_code=409, detail="该任务名额已被抢光")
    if user.reputation_score < b.min_reputation:
        raise HTTPException(status_code=403, detail=f"信誉分不足（要求 {b.min_reputation}）")

    bp = await session.get(TaskBlueprint, b.blueprint_id)
    if bp is None:
        raise HTTPException(status_code=500, detail="Associated blueprint missing")

    b.quota_claimed += 1
    task = await _spawn_execution_task(
        session,
        bounty=b,
        bp=bp,
        worker_user_id=user.id,
        status_val="queued" if req.start_immediately else "claimed",
        preferred_device_id=req.device_id,
    )
    await session.commit()
    await session.refresh(task)
    if req.start_immediately:
        await request.app.state.dispatcher.dispatch_once()
    return {
        "task_id": task.id,
        "bounty_id": b.id,
        "status": task.status,
        "claim_expires_at": task.claim_expires_at.isoformat() if task.claim_expires_at else None,
        "reward_cents": b.reward_cents,
        "hw_bonus_cents": b.hw_bonus_cents,
    }


class StartExecutionRequest(BaseModel):
    device_id: str = ""


@router.post("/executions/{task_id}/start")
async def start_claimed_execution(
    task_id: str,
    req: StartExecutionRequest,
    request: Request,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    task = await session.get(Task, task_id)
    if task is None:
        raise HTTPException(status_code=404, detail="Execution task not found")
    if user.role != "admin" and task.worker_user_id not in (None, user.id):
        raise HTTPException(status_code=403, detail="Not your claimed task")
    if task.status not in ("claimed", "failed", "human_intervention"):
        raise HTTPException(status_code=409, detail=f"Task status {task.status} cannot be started")

    ctx = dict(task.context_state or {})
    if req.device_id.strip():
        ctx["_preferred_device_id"] = req.device_id.strip()
    task.context_state = ctx
    task.status = "queued"
    task.error_code = ""
    task.error_message = ""
    await session.commit()
    await request.app.state.dispatcher.dispatch_once()
    return {"task_id": task.id, "status": task.status}


class SubmitExecutionRequest(BaseModel):
    result_payload: dict[str, Any] = Field(default_factory=dict)
    worker_note: str = ""
    evidence_screenshots: list[str] = Field(default_factory=list)


@router.post("/executions/{task_id}/submit")
async def submit_execution_feedback(
    task_id: str,
    req: SubmitExecutionRequest,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    task = await session.get(Task, task_id)
    if task is None:
        raise HTTPException(status_code=404, detail="Execution task not found")
    if user.role != "admin" and task.worker_user_id not in (None, user.id):
        raise HTTPException(status_code=403, detail="Not your claimed task")
    if task.status not in ("await_submit", "succeeded", "claimed", "running"):
        raise HTTPException(status_code=409, detail=f"Task in status {task.status} cannot submit feedback")

    existing_sub = (
        await session.execute(select(TaskSubmission).where(TaskSubmission.task_id == task.id))
    ).scalar_one_or_none()
    if existing_sub is not None:
        return _serialize_submission(existing_sub)

    bounty = await session.get(TaskBounty, task.bounty_id) if task.bounty_id else None
    bp = await session.get(TaskBlueprint, task.blueprint_id) if task.blueprint_id else None
    steps = list(
        (await session.execute(select(TaskStep).where(TaskStep.task_id == task.id).order_by(TaskStep.step_no.asc())))
        .scalars()
        .all()
    )

    merged_result = dict(task.output_result or {})
    merged_result.update(req.result_payload or {})
    if not task.attestation_hash:
        raw_att = json.dumps({"task_id": task.id, "steps": len(steps), "result": merged_result}, sort_keys=True, default=str)
        task.attestation_hash = hashlib.sha256(raw_att.encode("utf-8")).hexdigest()[:40]

    score, checks = _evaluate_submission_auto_score(task, steps, merged_result, bp)
    hw_verified = False
    if task.assigned_device_id:
        dev = await session.get(Device, task.assigned_device_id)
        if dev is not None and (dev.trust_tier == "hardware_verified" or dev.esp32_touch_ready):
            hw_verified = True

    worker_reward = 0
    if bounty is not None:
        worker_reward = bounty.reward_cents + (bounty.hw_bonus_cents if hw_verified else 0)

    evidence_summary = {
        "attestation_hash": task.attestation_hash,
        "step_count": len(steps),
        "device_id": task.assigned_device_id,
        "hardware_verified": hw_verified,
        "executors_used": sorted({s.executor_actual for s in steps if s.executor_actual}),
        "screenshots": [s.screenshot_ref for s in steps if s.screenshot_ref] + list(req.evidence_screenshots),
    }

    auto_approve = bounty is None or (bounty.verify_mode == "auto" and score >= 60)
    sub = TaskSubmission(
        task_id=task.id,
        bounty_id=bounty.id if bounty else "",
        worker_user_id=user.id,
        result_payload=merged_result,
        worker_note=req.worker_note.strip(),
        evidence_summary_json=evidence_summary,
        auto_verify_score=score,
        auto_verify_detail=checks,
        review_status="approved" if auto_approve else "pending",
        reviewed_at=utcnow() if auto_approve else None,
        review_comment="系统自动验真通过" if auto_approve else "",
        reward_status="claimable" if (auto_approve and worker_reward > 0) else "unearned",
        reward_amount_cents=worker_reward if auto_approve else 0,
    )
    session.add(sub)
    task.output_result = merged_result
    task.status = "succeeded"
    task.finished_at = task.finished_at or utcnow()
    await session.flush()

    if auto_approve and bounty is not None:
        await _finalize_approved_bounty_payout(session, bounty=bounty, bp=bp, sub=sub, worker_reward=worker_reward)

    await session.commit()
    await session.refresh(sub)
    return _serialize_submission(sub)


async def _finalize_approved_bounty_payout(
    session: AsyncSession,
    *,
    bounty: TaskBounty,
    bp: TaskBlueprint | None,
    sub: TaskSubmission,
    worker_reward: int,
) -> None:
    bounty.quota_completed += 1
    if bounty.quota_completed >= bounty.quota_total:
        bounty.status = "completed"
    unit_deduct = worker_reward + bounty.royalty_cents_per_unit + bounty.fee_cents_per_unit
    bounty.escrow_remaining_cents = max(0, bounty.escrow_remaining_cents - unit_deduct)
    if worker_reward > 0:
        await release_bounty_reward(
            session,
            publisher_user_id=bounty.publisher_user_id,
            worker_user_id=sub.worker_user_id,
            submission_id=sub.id,
            bounty_id=bounty.id,
            worker_reward_cents=worker_reward,
            royalty_user_id=bp.creator_user_id if bp else None,
            royalty_cents=bounty.royalty_cents_per_unit,
            fee_cents=bounty.fee_cents_per_unit,
        )


@router.post("/executions/{task_id}/abandon")
async def abandon_execution(
    task_id: str,
    reason: str = Query(default="User abandoned"),
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    task = await session.get(Task, task_id)
    if task is None:
        raise HTTPException(status_code=404, detail="Task not found")
    if user.role != "admin" and task.worker_user_id not in (None, user.id):
        raise HTTPException(status_code=403, detail="Forbidden")
    if task.status in ("succeeded", "cancelled"):
        return {"ok": True, "status": task.status}
    task.status = "cancelled"
    task.error_code = "ABANDONED"
    task.error_message = reason
    task.finished_at = utcnow()
    if task.bounty_id:
        b = await session.get(TaskBounty, task.bounty_id)
        if b is not None and b.quota_claimed > b.quota_completed:
            b.quota_claimed = max(b.quota_completed, b.quota_claimed - 1)
    await session.commit()
    return {"ok": True, "task_id": task.id, "status": task.status}


@router.get("/executions")
async def list_executions(
    mine_only: bool = Query(default=False),
    bounty_id: str = Query(default=""),
    status_filter: str = Query(default="", alias="status"),
    limit: int = Query(default=50, ge=1, le=200),
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    q = select(Task)
    if mine_only or user.role == "user":
        q = q.where(Task.worker_user_id == user.id)
    if bounty_id.strip():
        q = q.where(Task.bounty_id == bounty_id.strip())
    if status_filter.strip():
        q = q.where(Task.status == status_filter.strip())

    tasks = list((await session.execute(q.order_by(Task.created_at.desc()).limit(limit))).scalars().all())
    bp_map = {bp.id: bp for bp in (await session.execute(select(TaskBlueprint))).scalars().all()}
    bnt_map = {b.id: b for b in (await session.execute(select(TaskBounty))).scalars().all()}
    grp_map = {g.id: g for g in (await session.execute(select(AppGroup))).scalars().all()}
    sub_map = {
        s.task_id: s
        for s in (
            await session.execute(select(TaskSubmission).where(TaskSubmission.task_id.in_([t.id for t in tasks] or [""])))
        )
        .scalars()
        .all()
    }

    out = []
    for t in tasks:
        bp = bp_map.get(t.blueprint_id or "")
        bnt = bnt_map.get(t.bounty_id or "")
        grp = grp_map.get(t.app_group_id)
        sub = sub_map.get(t.id)
        out.append(
            {
                "id": t.id,
                "bounty_id": t.bounty_id,
                "bounty_title": bnt.title if bnt else (bp.name if bp else (grp.name if grp else t.app_group_id)),
                "blueprint_id": t.blueprint_id,
                "blueprint_code": bp.code if bp else (grp.code if grp else ""),
                "worker_user_id": t.worker_user_id,
                "assigned_device_id": t.assigned_device_id,
                "status": t.status,
                "step_count": t.step_count,
                "max_steps": t.max_steps,
                "reward_cents": bnt.reward_cents if bnt else 0,
                "output_result": t.output_result or {},
                "error_code": t.error_code,
                "error_message": t.error_message,
                "submission": _serialize_submission(sub) if sub else None,
                "created_at": t.created_at.isoformat() if t.created_at else None,
                "started_at": t.started_at.isoformat() if t.started_at else None,
                "finished_at": t.finished_at.isoformat() if t.finished_at else None,
            }
        )
    return out


@router.get("/executions/{task_id}")
async def get_execution_replay(
    task_id: str,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    task = await session.get(Task, task_id)
    if task is None:
        raise HTTPException(status_code=404, detail="Execution not found")
    bp = await session.get(TaskBlueprint, task.blueprint_id) if task.blueprint_id else None
    bnt = await session.get(TaskBounty, task.bounty_id) if task.bounty_id else None
    grp = await session.get(AppGroup, task.app_group_id)
    sub = (await session.execute(select(TaskSubmission).where(TaskSubmission.task_id == task.id))).scalar_one_or_none()
    steps = list(
        (await session.execute(select(TaskStep).where(TaskStep.task_id == task.id).order_by(TaskStep.step_no.asc())))
        .scalars()
        .all()
    )
    return {
        "id": task.id,
        "bounty_id": task.bounty_id,
        "bounty_title": bnt.title if bnt else (bp.name if bp else (grp.name if grp else task.app_group_id)),
        "blueprint_id": task.blueprint_id,
        "blueprint_code": bp.code if bp else (grp.code if grp else ""),
        "assigned_device_id": task.assigned_device_id,
        "worker_user_id": task.worker_user_id,
        "status": task.status,
        "step_count": task.step_count,
        "max_steps": task.max_steps,
        "input_payload": task.input_payload or {},
        "output_result": task.output_result or {},
        "attestation_hash": task.attestation_hash,
        "error_code": task.error_code,
        "error_message": task.error_message,
        "created_at": task.created_at.isoformat() if task.created_at else None,
        "started_at": task.started_at.isoformat() if task.started_at else None,
        "finished_at": task.finished_at.isoformat() if task.finished_at else None,
        "submission": _serialize_submission(sub) if sub else None,
        "steps": [
            {
                "id": s.id,
                "step_no": s.step_no,
                "rpc_method": s.rpc_method,
                "request_json": s.request_json,
                "executor_requested": s.executor_requested,
                "executor_actual": s.executor_actual,
                "fallback_reason": s.fallback_reason,
                "status": s.status,
                "latency_ms": s.latency_ms,
                "observation_summary": s.observation_summary,
                "screenshot_ref": s.screenshot_ref,
                "analysis_decision": s.analysis_decision,
                "created_at": s.created_at.isoformat() if s.created_at else None,
            }
            for s in steps
        ],
    }


@router.post("/executions/{task_id}/cancel")
async def cancel_execution_console(
    task_id: str,
    request: Request,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    task = await session.get(Task, task_id)
    if task is None:
        raise HTTPException(status_code=404, detail="Execution not found")
    ok = await request.app.state.dispatcher.cancel_task(task_id, reason=f"Cancelled by {user.username}")
    return {"ok": ok, "task_id": task_id}


@router.post("/executions/{task_id}/resume")
async def resume_execution_console(
    task_id: str,
    request: Request,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    task = await session.get(Task, task_id)
    if task is None:
        raise HTTPException(status_code=404, detail="Execution not found")
    if task.status != "human_intervention":
        raise HTTPException(status_code=409, detail=f"Task status is {task.status}, cannot resume")
    task.status = "queued"
    task.assigned_device_id = None
    task.error_code = ""
    task.error_message = ""
    await session.commit()
    await request.app.state.dispatcher.dispatch_once()
    return {"ok": True, "task_id": task.id, "status": task.status}


@router.get("/executions/evidence/{filename}")
async def get_evidence_screenshot(filename: str):
    if "/" in filename or "\\" in filename or ".." in filename:
        raise HTTPException(status_code=400, detail="Invalid filename")
    path = Path(settings.evidence_dir) / filename
    if not path.is_file():
        raise HTTPException(status_code=404, detail="Evidence file not found")
    return FileResponse(path, media_type="image/jpeg")


def _serialize_submission(s: TaskSubmission) -> dict[str, Any]:
    return {
        "id": s.id,
        "task_id": s.task_id,
        "bounty_id": s.bounty_id,
        "worker_user_id": s.worker_user_id,
        "result_payload": s.result_payload or {},
        "worker_note": s.worker_note,
        "evidence_summary_json": s.evidence_summary_json or {},
        "auto_verify_score": s.auto_verify_score,
        "auto_verify_detail": s.auto_verify_detail or {},
        "review_status": s.review_status,
        "reviewer_user_id": s.reviewer_user_id,
        "review_comment": s.review_comment,
        "reviewed_at": s.reviewed_at.isoformat() if s.reviewed_at else None,
        "reward_status": s.reward_status,
        "reward_amount_cents": s.reward_amount_cents,
        "reward_claimed_at": s.reward_claimed_at.isoformat() if s.reward_claimed_at else None,
        "submitted_at": s.submitted_at.isoformat() if s.submitted_at else None,
    }


@router.get("/submissions")
async def list_submissions(
    bounty_id: str = Query(default=""),
    review_status: str = Query(default=""),
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    q = select(TaskSubmission)
    if bounty_id.strip():
        q = q.where(TaskSubmission.bounty_id == bounty_id.strip())
    if review_status.strip():
        q = q.where(TaskSubmission.review_status == review_status.strip())
    rows = list((await session.execute(q.order_by(TaskSubmission.submitted_at.desc()).limit(100))).scalars().all())
    if user.role != "admin":
        bnt_ids = {r.bounty_id for r in rows if r.bounty_id}
        bnt_owners = {
            b.id: b.publisher_user_id
            for b in (await session.execute(select(TaskBounty).where(TaskBounty.id.in_(list(bnt_ids) or [""])))).scalars().all()
        }
        rows = [r for r in rows if r.worker_user_id == user.id or bnt_owners.get(r.bounty_id) == user.id]
    return [_serialize_submission(r) for r in rows]


class ReviewSubmissionRequest(BaseModel):
    decision: str  # approve | reject
    comment: str = ""


@router.post("/submissions/{submission_id}/review")
async def review_submission(
    submission_id: str,
    req: ReviewSubmissionRequest,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    sub = await session.get(TaskSubmission, submission_id)
    if sub is None:
        raise HTTPException(status_code=404, detail="Submission not found")
    bounty = await session.get(TaskBounty, sub.bounty_id) if sub.bounty_id else None
    if user.role != "admin" and (bounty is None or bounty.publisher_user_id != user.id):
        raise HTTPException(status_code=403, detail="Only bounty publisher or admin can review")
    if sub.review_status != "pending":
        raise HTTPException(status_code=409, detail=f"Submission already {sub.review_status}")
    if req.decision not in ("approve", "reject"):
        raise HTTPException(status_code=400, detail="decision must be approve or reject")

    now = utcnow()
    sub.reviewer_user_id = user.id
    sub.review_comment = req.comment.strip()
    sub.reviewed_at = now

    if req.decision == "approve":
        bp = await session.get(TaskBlueprint, bounty.blueprint_id) if bounty else None
        hw_verified = bool((sub.evidence_summary_json or {}).get("hardware_verified"))
        worker_reward = (bounty.reward_cents + (bounty.hw_bonus_cents if hw_verified else 0)) if bounty else 0
        sub.review_status = "approved"
        sub.reward_amount_cents = worker_reward
        sub.reward_status = "claimable" if worker_reward > 0 else "unearned"
        if bounty is not None:
            await _finalize_approved_bounty_payout(session, bounty=bounty, bp=bp, sub=sub, worker_reward=worker_reward)
    else:
        sub.review_status = "rejected"
        if bounty is not None and bounty.quota_claimed > bounty.quota_completed:
            bounty.quota_claimed = max(bounty.quota_completed, bounty.quota_claimed - 1)

    await session.commit()
    await session.refresh(sub)
    return _serialize_submission(sub)


@router.get("/console/devices")
async def list_console_devices(
    request: Request,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    q = select(Device)
    if user.role == "user":
        q = q.where(or_(Device.owner_user_id == user.id, Device.owner_user_id.is_(None)))
    devs = list((await session.execute(q.order_by(Device.created_at.desc()))).scalars().all())
    hub = request.app.state.ws_hub
    return [
        {
            "id": d.id,
            "device_type": resolve_device_type(d),
            "owner_user_id": d.owner_user_id,
            "pool_name": d.pool_name,
            "trust_tier": d.trust_tier,
            "model_name": d.model_name,
            "android_api": d.android_api,
            "screen_w": d.screen_w,
            "screen_h": d.screen_h,
            "capabilities": d.capabilities or [],
            "installed_packages": d.installed_packages or [],
            "status": d.status,
            "ws_connected": hub.is_connected(d.id),
            "foreground_pkg": d.foreground_pkg,
            "phone_battery": d.phone_battery,
            "esp32_battery": d.esp32_battery,
            "esp32_ready": d.esp32_ready,
            "esp32_touch_ready": d.esp32_touch_ready,
            "last_heartbeat_at": d.last_heartbeat_at.isoformat() if d.last_heartbeat_at else None,
        }
        for d in devs
    ]
