from __future__ import annotations

from fastapi import APIRouter, Depends, HTTPException
from pydantic import BaseModel, Field
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.auth import get_current_tenant, get_db_session, require_admin
from app.core.security import generate_token, hash_secret
from app.db.models import Tenant

router = APIRouter(prefix="/api/v1/tenants", tags=["tenants"])


class CreateTenantRequest(BaseModel):
    code: str = Field(min_length=2, max_length=64)
    name: str = Field(min_length=1, max_length=128)
    default_callback_url: str = ""
    default_email_to: str = ""
    max_concurrency: int = Field(default=3, ge=1, le=100)


@router.post("", dependencies=[Depends(require_admin)])
async def create_tenant(
    req: CreateTenantRequest,
    session: AsyncSession = Depends(get_db_session),
):
    exists = await session.execute(select(Tenant).where(Tenant.code == req.code))
    if exists.scalar_one_or_none() is not None:
        raise HTTPException(status_code=409, detail=f"Tenant code already exists: {req.code}")

    raw_api_key = generate_token("tk")
    webhook_secret = generate_token("whsec")
    tenant = Tenant(
        code=req.code,
        name=req.name,
        api_key_hash=hash_secret(raw_api_key),
        webhook_secret=webhook_secret,
        default_callback_url=req.default_callback_url,
        default_email_to=req.default_email_to,
        max_concurrency=req.max_concurrency,
    )
    session.add(tenant)
    await session.commit()
    await session.refresh(tenant)

    return {
        "id": tenant.id,
        "code": tenant.code,
        "name": tenant.name,
        "api_key": raw_api_key,  # Returned once at creation time
        "webhook_secret": webhook_secret,
        "default_callback_url": tenant.default_callback_url,
        "default_email_to": tenant.default_email_to,
        "max_concurrency": tenant.max_concurrency,
    }


@router.get("/me")
async def get_my_tenant(tenant: Tenant = Depends(get_current_tenant)):
    return {
        "id": tenant.id,
        "code": tenant.code,
        "name": tenant.name,
        "default_callback_url": tenant.default_callback_url,
        "default_email_to": tenant.default_email_to,
        "max_concurrency": tenant.max_concurrency,
        "status": tenant.status,
    }
