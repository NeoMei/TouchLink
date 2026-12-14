from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Depends, HTTPException
from pydantic import BaseModel, Field
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.auth import get_current_tenant, get_db_session
from app.db.models import AppGroup, Tenant

router = APIRouter(prefix="/api/v1/app-groups", tags=["app-groups"])


class UpsertAppGroupRequest(BaseModel):
    code: str = Field(min_length=2, max_length=64)
    name: str = Field(min_length=1, max_length=128)
    target_packages: list[str] = Field(default_factory=list)
    required_capabilities: list[str] = Field(default_factory=lambda: ["intent", "a11y"])
    policy_json: dict[str, Any] = Field(default_factory=dict)
    handler_type: str = "rule_fsm"
    handler_config_json: dict[str, Any] = Field(default_factory=dict)
    default_max_steps: int = Field(default=12, ge=1, le=50)
    step_timeout_ms: int = Field(default=30000, ge=3000, le=120000)
    enabled: bool = True


@router.post("")
async def upsert_app_group(
    req: UpsertAppGroupRequest,
    tenant: Tenant = Depends(get_current_tenant),
    session: AsyncSession = Depends(get_db_session),
):
    res = await session.execute(
        select(AppGroup).where(AppGroup.tenant_id == tenant.id, AppGroup.code == req.code)
    )
    grp = res.scalar_one_or_none()
    if grp is None:
        grp = AppGroup(tenant_id=tenant.id, code=req.code, name=req.name)
        session.add(grp)

    grp.name = req.name
    grp.target_packages = req.target_packages
    grp.required_capabilities = req.required_capabilities
    grp.policy_json = req.policy_json
    grp.handler_type = req.handler_type
    grp.handler_config_json = req.handler_config_json
    grp.default_max_steps = req.default_max_steps
    grp.step_timeout_ms = req.step_timeout_ms
    grp.enabled = req.enabled

    await session.commit()
    await session.refresh(grp)
    return _serialize(grp)


@router.get("")
async def list_app_groups(
    tenant: Tenant = Depends(get_current_tenant),
    session: AsyncSession = Depends(get_db_session),
):
    res = await session.execute(select(AppGroup).where(AppGroup.tenant_id == tenant.id))
    return [_serialize(g) for g in res.scalars().all()]


@router.get("/{code}")
async def get_app_group(
    code: str,
    tenant: Tenant = Depends(get_current_tenant),
    session: AsyncSession = Depends(get_db_session),
):
    res = await session.execute(
        select(AppGroup).where(AppGroup.tenant_id == tenant.id, AppGroup.code == code)
    )
    grp = res.scalar_one_or_none()
    if grp is None:
        raise HTTPException(status_code=404, detail="AppGroup not found")
    return _serialize(grp)


def _serialize(g: AppGroup) -> dict[str, Any]:
    return {
        "id": g.id,
        "tenant_id": g.tenant_id,
        "code": g.code,
        "name": g.name,
        "target_packages": g.target_packages,
        "required_capabilities": g.required_capabilities,
        "policy_json": g.policy_json,
        "handler_type": g.handler_type,
        "handler_config_json": g.handler_config_json,
        "default_max_steps": g.default_max_steps,
        "step_timeout_ms": g.step_timeout_ms,
        "enabled": g.enabled,
    }
