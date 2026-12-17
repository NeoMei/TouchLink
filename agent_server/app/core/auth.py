from __future__ import annotations

from fastapi import Depends, Header, HTTPException, Request, status
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import settings
from app.core.security import constant_time_equals, hash_secret, verify_session_token
from app.db.models import Tenant, User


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


async def get_optional_user(
    authorization: str = Header(default="", alias="Authorization"),
    session: AsyncSession = Depends(get_db_session),
) -> User | None:
    raw = authorization.strip()
    if not raw.lower().startswith("bearer "):
        return None
    token = raw[7:].strip()
    if not token:
        return None
    claims = verify_session_token(token, settings.effective_jwt_secret)
    if not claims or not claims.get("sub"):
        return None
    user = await session.get(User, str(claims["sub"]))
    if user is None or user.status != "active":
        return None
    return user


async def get_current_user(
    user: User | None = Depends(get_optional_user),
) -> User:
    if user is None:
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Missing or expired TouchLink session token",
        )
    return user


async def require_ops_or_admin(
    user: User = Depends(get_current_user),
) -> User:
    if user.role not in ("admin", "tenant_ops"):
        raise HTTPException(
            status_code=status.HTTP_403_FORBIDDEN,
            detail="Requires tenant_ops or admin role",
        )
    return user
