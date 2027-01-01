"""Session-bound, read-only device evidence. No dispatcher fallback or queued writes."""
import secrets
import time
from typing import Annotated, TypeVar

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field, ValidationError
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import settings
from app.core.security import constant_time_equals
from app.db.models import Device, Tenant, User, resolve_device_type, utcnow
from app.gateway.ws_hub import DeviceSession, RpcCallError

Digest = Annotated[str, Field(pattern=r"^[0-9a-f]{64}$")]
Sequence = Annotated[int, Field(ge=0, le=9007199254740991)]


class Strict(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)


class Observation(Strict):
    challenge: Digest
    observedDigest: Digest
    loginRef: Digest


T = TypeVar("T", bound=Observation)


async def owned_phone(session: AsyncSession, hub, uid: str, device_id: str, method: str,
                      capability: str) -> tuple[User, Device, DeviceSession]:
    user = await session.get(User, uid, with_for_update=True)
    device = await session.get(Device, device_id, with_for_update=True)
    if (not user or user.status != "active" or not device or device.owner_user_id != uid
            or (device.tenant_id and device.tenant_id != user.tenant_id)
            or resolve_device_type(device) != "phone" or device.android_api < 29
            or device.pool_name.strip().lower() in {"shared", "public", "shared_pool", "clean_hw"}):
        raise HTTPException(403, "DEVICE_FORBIDDEN")
    if user.tenant_id:
        team = await session.get(Tenant, user.tenant_id, with_for_update=True)
        if not team or team.status != "active":
            raise HTTPException(403, "DEVICE_FORBIDDEN")
    phone = hub.get_session(device.id)
    ttl = settings.heartbeat_timeout_sec
    if (not phone or phone.closed or phone.paused or not phone.authenticated or not phone.registered
            or phone.device_id != device.id or device.status != "idle"
            or not constant_time_equals(device.token_hash, phone.auth_token_hash)
            or not 0 <= (utcnow() - phone.last_seen).total_seconds() <= ttl
            or not 0 <= time.monotonic() - phone.reception_mono <= ttl
            or method not in phone.supported_methods or capability not in phone.registered_readers
            or capability not in phone.reception.get("readers", ())
            or "simulated_test_device" in phone.capabilities or "simulated_test_device" in device.capabilities
            or not phone.reception.get("screen_on") or not phone.reception.get("a11y")):
        raise HTTPException(409, "DEVICE_UNAVAILABLE")
    return user, device, phone


async def observe(hub, phone: DeviceSession, method: str, params: dict, schema: type[T]) -> T:
    challenge = secrets.token_hex(32)
    request = {**params, "deviceId": phone.device_id, "challenge": challenge}
    try:
        data = await hub.call_rpc(phone.device_id, method, request, session=phone, timeout=4)
        proof = schema.model_validate(data)
    except (RpcCallError, ValidationError):
        raise HTTPException(409, "UNCONFIRMED") from None
    if not constant_time_equals(challenge, proof.challenge):
        raise HTTPException(409, "UNCONFIRMED")
    return proof
