"""Only a signed workbench worker can change control or submit a manager notice."""
import hashlib
import hmac
import re
import time
from typing import Literal

from fastapi import APIRouter, Depends, HTTPException, Request

from app.api.v1.dispatch import grant
from app.api.v1.superbots_events import options
from app.config import settings
from app.services.handoff_bridge import REF, Notice, Step, apply, lookup
from app.services.wechat_cs_superbots import enforce_rate_limit

router = APIRouter(prefix="/handoff", tags=["superbots-handoff"])
Kind = Literal["steps", "notices"]


@router.post("/{kind}")
async def command(kind: Kind, request: Request, token: str = Depends(grant)):
    secret = settings.superbots_dispatch_secret.strip().encode()
    if (not settings.superbots_handoff_enabled or not settings.superbots_login_verification
            or not options.superbots_ordered_events or len(secret) < 32
            or (kind == "notices" and not settings.superbots_handoff_notices)):
        raise HTTPException(404, "HANDOFF_DISABLED")
    stamp = request.headers.get("x-sb-timestamp", "")
    signature = request.headers.get("x-sb-signature", "")
    if (not re.fullmatch(r"[0-9]{10}", stamp) or abs(time.time() - int(stamp)) > 60
            or not re.fullmatch(r"[0-9a-f]{64}", signature)):
        raise HTTPException(403, "INVALID_SIGNATURE")
    raw = bytearray()
    async for chunk in request.stream():
        if len(raw) + len(chunk) > 8192:
            raise HTTPException(413, "PAYLOAD_TOO_LARGE")
        raw.extend(chunk)
    signed = "\n".join(("POST /handoff/" + kind, stamp, token, hashlib.sha256(raw).hexdigest()))
    if not hmac.compare_digest(hmac.new(secret, signed.encode(), hashlib.sha256).hexdigest(), signature):
        raise HTTPException(403, "INVALID_SIGNATURE")
    enforce_rate_limit(request, scope="sb_handoff", subject=token, limit=60)
    try:
        model = Step if kind == "steps" else Notice
        cmd = model.model_validate_json(raw)
    except ValueError:
        raise HTTPException(422, "INVALID_HANDOFF") from None
    return await apply(request.app.state.db, request.app.state.ws_hub, token, cmd)


@router.get("/{kind}/{key}")
async def original(kind: Kind, key: REF, request: Request, token: str = Depends(grant)):
    # Reading an original must not require a new device command, even after shutdown.
    enforce_rate_limit(request, scope="sb_handoff_lookup", subject=token, limit=120)
    return await lookup(request.app.state.db, token, kind, key)
