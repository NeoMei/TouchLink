from __future__ import annotations

import re
import secrets
from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Query, Request, status
from pydantic import BaseModel, Field
from sqlalchemy import or_, select
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.auth import get_current_user, get_db_session
from app.db.models import AppGroup, Task, TaskBlueprint, Tenant, User, utcnow

router = APIRouter(prefix="/api/v1/blueprints", tags=["blueprints"])

# Sensitive package prefixes blocked from public crowdsourced blueprints
FORBIDDEN_PUBLIC_PACKAGE_PREFIXES = (
    "com.icbc",
    "com.chinamworld",
    "com.cmbchina",
    "com.eg.android.alipay",
    "com.android.mms",
    "com.google.android.apps.messaging",
    "com.android.contacts",
)


def _check_public_safety(visibility: str, target_packages: list[str]) -> None:
    if visibility != "public":
        return
    for pkg in target_packages:
        low = pkg.strip().lower()
        if any(low.startswith(prefix) for prefix in FORBIDDEN_PUBLIC_PACKAGE_PREFIXES):
            raise HTTPException(
                status_code=400,
                detail=f"敏感包名 {pkg} 禁止设为公开蓝图（仅允许 private / tenant 私有模式）",
            )


def _slugify_code(raw: str) -> str:
    cleaned = re.sub(r"[^a-zA-Z0-9_-]+", "_", raw.strip().lower()).strip("_")
    if not cleaned:
        cleaned = f"bp_{secrets.token_hex(4)}"
    return cleaned[:72]


async def _ensure_workflow_dsl_app_group(session: AsyncSession, tenant_id: str) -> AppGroup:
    res = await session.execute(
        select(AppGroup).where(AppGroup.tenant_id == tenant_id, AppGroup.code == "workflow_dsl_runner")
    )
    grp = res.scalar_one_or_none()
    if grp is None:
        grp = AppGroup(
            tenant_id=tenant_id,
            code="workflow_dsl_runner",
            name="通用声明式任务蓝图执行器 (Workflow DSL)",
            target_packages=[],
            required_capabilities=["intent", "a11y"],
            policy_json={
                "preferred_capabilities": ["esp32_touch"],
                "executor_priority": ["intent", "a11y", "esp32"],
                "auto_fallback_to_esp32": True,
                "humanize": "natural",
                "cleanup_on_finish": {"go_home": True, "clear_clipboard": True, "release_ble": True},
            },
            handler_type="workflow_dsl",
            handler_config_json={},
            default_max_steps=30,
        )
        session.add(grp)
        await session.flush()
    return grp


def serialize_blueprint(bp: TaskBlueprint) -> dict[str, Any]:
    success_rate = round((bp.success_count / bp.run_count) * 100, 1) if bp.run_count > 0 else 100.0
    return {
        "id": bp.id,
        "tenant_id": bp.tenant_id,
        "creator_user_id": bp.creator_user_id,
        "code": bp.code,
        "name": bp.name,
        "description": bp.description,
        "category": bp.category,
        "version": bp.version,
        "source_type": bp.source_type,
        "app_group_code": bp.app_group_code,
        "target_packages": bp.target_packages or [],
        "required_capabilities": bp.required_capabilities or [],
        "policy_json": bp.policy_json or {},
        "dsl_json": bp.dsl_json or {},
        "input_schema_json": bp.input_schema_json or {},
        "output_schema_json": bp.output_schema_json or {},
        "verification_policy_json": bp.verification_policy_json or {},
        "visibility": bp.visibility,
        "royalty_bps": bp.royalty_bps,
        "review_status": bp.review_status,
        "run_count": bp.run_count,
        "success_count": bp.success_count,
        "success_rate": success_rate,
        "created_at": bp.created_at.isoformat() if bp.created_at else None,
        "updated_at": bp.updated_at.isoformat() if bp.updated_at else None,
    }


@router.get("")
async def list_blueprints(
    source_type: str = Query(default=""),
    category: str = Query(default=""),
    visibility: str = Query(default=""),
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    q = select(TaskBlueprint)
    if user.role != "admin":
        conds = [
            TaskBlueprint.visibility == "public",
            TaskBlueprint.creator_user_id == user.id,
        ]
        if user.tenant_id:
            conds.append(TaskBlueprint.tenant_id == user.tenant_id)
        q = q.where(or_(*conds))
    if source_type.strip():
        q = q.where(TaskBlueprint.source_type == source_type.strip())
    if category.strip():
        q = q.where(TaskBlueprint.category == category.strip())
    if visibility.strip():
        q = q.where(TaskBlueprint.visibility == visibility.strip())

    res = await session.execute(q.order_by(TaskBlueprint.created_at.desc()).limit(100))
    return [serialize_blueprint(bp) for bp in res.scalars().all()]


@router.get("/{blueprint_id}")
async def get_blueprint_detail(
    blueprint_id: str,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    bp = await session.get(TaskBlueprint, blueprint_id)
    if bp is None:
        raise HTTPException(status_code=404, detail="Blueprint not found")
    if (
        user.role != "admin"
        and bp.visibility == "private"
        and bp.creator_user_id != user.id
        and bp.tenant_id != user.tenant_id
    ):
        raise HTTPException(status_code=403, detail="No access to private blueprint")
    return serialize_blueprint(bp)


class UploadBlueprintRequest(BaseModel):
    code: str = ""
    name: str = Field(..., min_length=1, max_length=160)
    description: str = ""
    category: str = "general"
    source_type: str = "uploaded_dsl"  # uploaded_dsl | agentic_prompt | recorded_dsl
    target_packages: list[str] = Field(default_factory=list)
    required_capabilities: list[str] = Field(default_factory=lambda: ["intent", "a11y"])
    policy_json: dict[str, Any] = Field(default_factory=dict)
    dsl_json: dict[str, Any] = Field(default_factory=dict)
    input_schema_json: dict[str, Any] = Field(default_factory=dict)
    output_schema_json: dict[str, Any] = Field(default_factory=dict)
    verification_policy_json: dict[str, Any] = Field(default_factory=dict)
    visibility: str = "private"  # private | tenant | public
    royalty_bps: int = Field(default=0, ge=0, le=2000)


@router.post("/upload", status_code=status.HTTP_201_CREATED)
async def upload_blueprint(
    req: UploadBlueprintRequest,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    if req.visibility not in ("private", "tenant", "public"):
        raise HTTPException(status_code=400, detail="visibility must be private, tenant, or public")
    _check_public_safety(req.visibility, req.target_packages)

    if req.source_type == "uploaded_dsl":
        steps = req.dsl_json.get("steps") if isinstance(req.dsl_json, dict) else None
        if not isinstance(steps, list) or len(steps) == 0:
            raise HTTPException(status_code=400, detail="uploaded_dsl requires non-empty dsl_json.steps")

    code = _slugify_code(req.code or req.name)
    exists = (await session.execute(select(TaskBlueprint).where(TaskBlueprint.code == code))).scalar_one_or_none()
    if exists is not None:
        code = f"{code}_{secrets.token_hex(3)}"

    app_group_code = "general_agent" if req.source_type == "agentic_prompt" else "workflow_dsl_runner"
    bp = TaskBlueprint(
        tenant_id=user.tenant_id,
        creator_user_id=user.id,
        code=code,
        name=req.name.strip(),
        description=req.description.strip(),
        category=req.category.strip() or "general",
        version=1,
        source_type=req.source_type,
        app_group_code=app_group_code,
        target_packages=req.target_packages,
        required_capabilities=req.required_capabilities,
        policy_json=req.policy_json,
        dsl_json=req.dsl_json,
        input_schema_json=req.input_schema_json or (req.dsl_json.get("input_schema") if isinstance(req.dsl_json, dict) else {}) or {},
        output_schema_json=req.output_schema_json or (req.dsl_json.get("output_schema") if isinstance(req.dsl_json, dict) else {}) or {},
        verification_policy_json=req.verification_policy_json or (req.dsl_json.get("verification") if isinstance(req.dsl_json, dict) else {}) or {},
        visibility=req.visibility,
        royalty_bps=req.royalty_bps,
        review_status="approved",
    )
    session.add(bp)
    await session.commit()
    await session.refresh(bp)
    return serialize_blueprint(bp)


class RecordedEventItem(BaseModel):
    op: str  # open_app | tap | long_click | set_text | swipe | back | clipboard_get | extract_text | vlm_extract
    name: str = ""
    pkg: str = ""
    text: str = ""
    res_id: str = ""
    desc: str = ""
    cls: str = ""
    x: int = 500
    y: int = 500
    x2: int | None = None
    y2: int | None = None
    wait_after_ms: int = 900
    is_variable: bool = False
    var_name: str = ""
    is_extract: bool = False
    extract_key: str = ""
    extract_prompt: str = ""


class UploadRecordingRequest(BaseModel):
    name: str = Field(..., min_length=1, max_length=160)
    description: str = ""
    category: str = "recorded"
    visibility: str = "private"
    humanize: str = "natural"
    events: list[RecordedEventItem] = Field(..., min_length=1, max_length=80)


@router.post("/recordings", status_code=status.HTTP_201_CREATED)
async def upload_app_recording(
    req: UploadRecordingRequest,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    """
    Accepts recorded touch/accessibility actions from the Android App Studio and compiles
    them into a reusable, parameterized Workflow DSL v1 TaskBlueprint.
    """
    target_pkgs: list[str] = []
    input_schema: dict[str, Any] = {}
    output_schema: dict[str, Any] = {}
    compiled_steps: list[dict[str, Any]] = []

    for idx, ev in enumerate(req.events, start=1):
        if ev.pkg and ev.pkg not in target_pkgs and ev.pkg != "com.touchlink.android":
            target_pkgs.append(ev.pkg)

        step: dict[str, Any] = {
            "id": f"s{idx}",
            "name": ev.name.strip() or f"步骤 {idx}: {ev.op}",
            "op": ev.op,
            "wait_after_ms": [max(250, ev.wait_after_ms - 180), ev.wait_after_ms + 260],
            "params": {},
        }
        semantic: dict[str, Any] = {}
        if ev.res_id:
            semantic["res_id"] = ev.res_id
        if ev.text and ev.op != "set_text":
            semantic["text"] = ev.text
        if ev.desc:
            semantic["desc"] = ev.desc
        if ev.cls:
            semantic["cls"] = ev.cls
        if semantic or ev.op in ("tap", "long_click", "set_text"):
            step["locator"] = {"semantic": semantic, "fallback_coord": [ev.x, ev.y]}

        if ev.op == "open_app":
            step["params"] = {"pkg": ev.pkg}
        elif ev.op == "set_text":
            if ev.is_variable:
                vname = _slugify_code(ev.var_name or f"input_{idx}")
                input_schema[vname] = {"type": "string", "title": ev.name or vname, "default": ev.text}
                step["params"] = {"text": f"{{{{input.{vname}}}}}"}
            else:
                step["params"] = {"text": ev.text}
        elif ev.op == "swipe":
            step["params"] = {"x1": ev.x, "y1": ev.y, "x2": ev.x2 if ev.x2 is not None else ev.x, "y2": ev.y2 if ev.y2 is not None else max(100, ev.y - 450), "duration_ms": 420}
        elif ev.op in ("extract_text", "vlm_extract", "clipboard_get") or ev.is_extract:
            ekey = _slugify_code(ev.extract_key or f"field_{idx}")
            output_schema[ekey] = {"type": "string", "title": ev.name or ekey}
            step["save_to"] = f"ctx.{ekey}"
            if ev.extract_prompt:
                step["params"]["prompt"] = ev.extract_prompt

        compiled_steps.append(step)

    _check_public_safety(req.visibility, target_pkgs)
    dsl = {
        "dsl_version": "1.0",
        "meta": {
            "name": req.name.strip(),
            "target_packages": target_pkgs,
            "humanize": req.humanize,
            "default_executor": "auto",
            "fallback": "esp32",
        },
        "input_schema": input_schema,
        "output_schema": output_schema,
        "steps": compiled_steps,
        "verification": {"mode": "auto", "require_evidence_screenshot": True},
    }

    code = f"rec_{_slugify_code(req.name)}_{secrets.token_hex(3)}"
    bp = TaskBlueprint(
        tenant_id=user.tenant_id,
        creator_user_id=user.id,
        code=code,
        name=req.name.strip(),
        description=req.description.strip() or f"由 Android 端录制编译（共 {len(compiled_steps)} 步）",
        category=req.category.strip() or "recorded",
        version=1,
        source_type="recorded_dsl",
        app_group_code="workflow_dsl_runner",
        target_packages=target_pkgs,
        required_capabilities=["intent", "a11y"],
        policy_json={"preferred_capabilities": ["esp32_touch"], "humanize": req.humanize},
        dsl_json=dsl,
        input_schema_json=input_schema,
        output_schema_json=output_schema,
        verification_policy_json=dsl["verification"],
        visibility=req.visibility,
        review_status="approved",
    )
    session.add(bp)
    await session.commit()
    await session.refresh(bp)
    return serialize_blueprint(bp)


class UpdateBlueprintRequest(BaseModel):
    name: str | None = None
    description: str | None = None
    category: str | None = None
    visibility: str | None = None
    dsl_json: dict[str, Any] | None = None
    input_schema_json: dict[str, Any] | None = None
    output_schema_json: dict[str, Any] | None = None
    verification_policy_json: dict[str, Any] | None = None


@router.put("/{blueprint_id}")
async def update_blueprint(
    blueprint_id: str,
    req: UpdateBlueprintRequest,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    bp = await session.get(TaskBlueprint, blueprint_id)
    if bp is None:
        raise HTTPException(status_code=404, detail="Blueprint not found")
    if user.role != "admin" and bp.creator_user_id != user.id:
        raise HTTPException(status_code=403, detail="Only owner or admin can edit this blueprint")
    if req.visibility is not None:
        _check_public_safety(req.visibility, bp.target_packages or [])
        bp.visibility = req.visibility
    if req.name is not None:
        bp.name = req.name.strip()
    if req.description is not None:
        bp.description = req.description.strip()
    if req.category is not None:
        bp.category = req.category.strip()
    if req.dsl_json is not None:
        bp.dsl_json = req.dsl_json
        bp.version += 1
    if req.input_schema_json is not None:
        bp.input_schema_json = req.input_schema_json
    if req.output_schema_json is not None:
        bp.output_schema_json = req.output_schema_json
    if req.verification_policy_json is not None:
        bp.verification_policy_json = req.verification_policy_json
    bp.updated_at = utcnow()
    await session.commit()
    await session.refresh(bp)
    return serialize_blueprint(bp)


class DryRunBlueprintRequest(BaseModel):
    input_payload: dict[str, Any] = Field(default_factory=dict)
    device_id: str = ""
    max_steps: int = Field(default=30, ge=1, le=80)


@router.post("/{blueprint_id}/dry-run", status_code=status.HTTP_202_ACCEPTED)
async def dry_run_blueprint(
    blueprint_id: str,
    req: DryRunBlueprintRequest,
    request: Request,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    bp = await session.get(TaskBlueprint, blueprint_id)
    if bp is None:
        raise HTTPException(status_code=404, detail="Blueprint not found")

    tenant_id = bp.tenant_id or user.tenant_id
    if not tenant_id:
        t = (await session.execute(select(Tenant).limit(1))).scalar_one_or_none()
        if t is None:
            raise HTTPException(status_code=400, detail="No tenant available for dry-run")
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

    ctx_state: dict[str, Any] = {}
    if req.device_id.strip():
        ctx_state["_preferred_device_id"] = req.device_id.strip()

    task = Task(
        tenant_id=tenant_id,
        app_group_id=grp.id,
        blueprint_id=bp.id,
        worker_user_id=user.id,
        priority=10,
        status="queued",
        input_payload=req.input_payload,
        context_state=ctx_state,
        max_steps=req.max_steps,
    )
    session.add(task)
    await session.commit()
    await session.refresh(task)
    await request.app.state.dispatcher.dispatch_once()
    return {
        "task_id": task.id,
        "blueprint_id": bp.id,
        "status": task.status,
        "message": f"已触发蓝图《{bp.name}》试跑任务",
    }
