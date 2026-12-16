from __future__ import annotations

from fastapi import APIRouter, Depends, HTTPException, Query, Request
from pydantic import BaseModel, Field
from sqlalchemy import or_, select

from app.core.auth import get_current_tenant
from app.db.models import AppSkill, Tenant

router = APIRouter(prefix="/api/v1/skills", tags=["skills"])


class SkillCreateRequest(BaseModel):
    app_package: str = Field(default="*", max_length=128)
    title: str = Field(min_length=1, max_length=128)
    tip_content: str = Field(min_length=1, max_length=2000)
    priority: int = Field(default=5, ge=1, le=20)
    enabled: bool = True


@router.get("")
async def list_skills(
    request: Request,
    app_package: str | None = Query(default=None),
    tenant: Tenant = Depends(get_current_tenant),
):
    db = request.app.state.db
    async with db.session_factory() as session:
        stmt = select(AppSkill).where(
            or_(AppSkill.tenant_id.is_(None), AppSkill.tenant_id == tenant.id)
        )
        if app_package:
            stmt = stmt.where(AppSkill.app_package.in_(["*", app_package]))
        stmt = stmt.order_by(AppSkill.priority.desc(), AppSkill.created_at.desc())
        rows = list((await session.execute(stmt)).scalars().all())
        return [
            {
                "id": s.id,
                "scope": "global" if s.tenant_id is None else "tenant",
                "app_package": s.app_package,
                "title": s.title,
                "tip_content": s.tip_content,
                "priority": s.priority,
                "enabled": s.enabled,
            }
            for s in rows
        ]


@router.post("")
async def create_skill(
    body: SkillCreateRequest,
    request: Request,
    tenant: Tenant = Depends(get_current_tenant),
):
    db = request.app.state.db
    async with db.session_factory() as session:
        skill = AppSkill(
            tenant_id=tenant.id,
            app_package=body.app_package.strip() or "*",
            title=body.title.strip(),
            tip_content=body.tip_content.strip(),
            priority=body.priority,
            enabled=body.enabled,
        )
        session.add(skill)
        await session.commit()
        await session.refresh(skill)
        return {
            "id": skill.id,
            "app_package": skill.app_package,
            "title": skill.title,
            "tip_content": skill.tip_content,
            "priority": skill.priority,
            "enabled": skill.enabled,
        }


@router.delete("/{skill_id}")
async def delete_skill(
    skill_id: str,
    request: Request,
    tenant: Tenant = Depends(get_current_tenant),
):
    db = request.app.state.db
    async with db.session_factory() as session:
        skill = await session.get(AppSkill, skill_id)
        if skill is None or skill.tenant_id != tenant.id:
            raise HTTPException(status_code=404, detail="Skill not found")
        await session.delete(skill)
        await session.commit()
        return {"ok": True, "deleted_id": skill_id}
