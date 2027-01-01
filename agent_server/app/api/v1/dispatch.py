"""Internal SB worker adapter. A v14 bearer alone never conveys execution authority."""
import asyncio
import hashlib
import hmac
import re
import time
from typing import Annotated

from fastapi import APIRouter, Depends, Header, HTTPException, Path, Request, Response

from app.api.v1.superbots_events import options as event_options
from app.config import settings
from app.core.security import hash_secret
from app.services.dispatch import OPERATION, ClaimedPart, execute, lookup
from app.services.wechat_attachments import MAX_WIRE
from app.services.wechat_cs_superbots import enforce_rate_limit

router = APIRouter(prefix="/deliveries", tags=["superbots-dispatch"])


def grant(request: Request, response: Response, authorization: str = Header("")):
    response.headers["Cache-Control"] = "no-store"
    scheme, _, token = authorization.partition(" ")
    if (scheme.lower() != "bearer" or not token.startswith("tl_sb_")
            or len(request.headers.getlist("Authorization")) != 1):
        raise HTTPException(401, "INVALID_GRANT")
    return hash_secret(token)


@router.post("")
async def submit(
    request: Request, token_hash: str = Depends(grant),
    x_sb_timestamp: str = Header(""), x_sb_signature: str = Header(""),
):
    secret = settings.superbots_dispatch_secret.strip().encode()
    if (not settings.superbots_dispatch_enabled or not settings.superbots_login_verification
            or not event_options.superbots_ordered_events or len(secret) < 32):
        raise HTTPException(404, "DISPATCH_DISABLED")
    if not re.fullmatch(r"[0-9]{10}", x_sb_timestamp) or not re.fullmatch(r"[0-9a-f]{64}", x_sb_signature):
        raise HTTPException(403, "INVALID_SIGNATURE")
    raw = bytearray()
    async for chunk in request.stream():
        if len(raw) + len(chunk) > MAX_WIRE:
            raise HTTPException(413, "PAYLOAD_TOO_LARGE")
        raw.extend(chunk)
    signed = "\n".join(("POST /deliveries", x_sb_timestamp, token_hash, hashlib.sha256(raw).hexdigest()))
    if abs(time.time() - int(x_sb_timestamp)) > 60 or not hmac.compare_digest(
        hmac.new(secret, signed.encode(), hashlib.sha256).hexdigest(), x_sb_signature,
    ):
        raise HTTPException(403, "INVALID_SIGNATURE")
    enforce_rate_limit(request, scope="sb_dispatch", subject=token_hash, limit=60)
    try:
        cmd = ClaimedPart.model_validate_json(raw)
        media = await asyncio.to_thread(cmd.decode_media)
    except ValueError:
        raise HTTPException(422, "INVALID_DELIVERY") from None
    return await execute(request.app.state.db, request.app.state.ws_hub, token_hash, cmd, media)


@router.get("/{operationId}/{part}")
async def get_original(
    request: Request, operationId: OPERATION, part: Annotated[int, Path(ge=0, le=10)],
    token_hash: str = Depends(grant),
):
    # Read-only recovery stays available when execution is switched off.
    enforce_rate_limit(request, scope="sb_dispatch_lookup", subject=token_hash, limit=120)
    return await lookup(request.app.state.db, request.app.state.ws_hub, token_hash, operationId, part)
