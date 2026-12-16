from __future__ import annotations

from fastapi import Depends, Header, HTTPException, Request, status
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import settings
from app.core.security import constant_time_equals, hash_secret
from app.db.models import Tenant


async def get_db_session(request: Request):
    db_mgr = request.app.state.db
    async with db_mgr.session_factory() as session:
        yield session


async def require_admin(x_admin_key: str = Header(default="", alias="X-Admin-Key")) -> None:
    if not x_admin_key or not constant_time_equals(x_admin_key, settings.admin_api_key):
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Invalid X-Admin-Key")


async def get_current_tenant(
    x_api_key: str = Header(default="", alias="X-API-Key"),
    session: AsyncSession = Depends(get_db_session),
) -> Tenant:
    if not x_api_key:
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Missing X-API-Key")
    key_hash = hash_secret(x_api_key)
    result = await session.execute(
        select(Tenant).where(Tenant.api_key_hash == key_hash, Tenant.status == "active")
    )
    tenant = result.scalar_one_or_none()
    if tenant is None:
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Invalid or inactive Tenant API Key")
    return tenant
