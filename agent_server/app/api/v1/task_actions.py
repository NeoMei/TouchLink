"""Opt-in SB worker routes. Mount under the dedicated SuperBots prefix."""
import hashlib
import hmac
import re
import time

from fastapi import APIRouter, HTTPException, Request, Response

from app.core.security import hash_secret
from app.services.dispatch import OPERATION
from app.services.task_actions import TaskCommand, TaskService


def task_router(service: TaskService, secret: bytes = b"") -> APIRouter:
    router = APIRouter(prefix="/task-deliveries", tags=["superbots-tasks"])

    async def verify(request, response):
        response.headers["Cache-Control"] = "no-store"
        if len(secret) < 32:
            raise HTTPException(404, "TASK_DISABLED")
        auth = request.headers.get("authorization", "")
        stamp = request.headers.get("x-sb-timestamp", "")
        signature = request.headers.get("x-sb-signature", "")
        if (any(len(request.headers.getlist(h)) != 1 for h in
                ("authorization", "x-sb-timestamp", "x-sb-signature"))
                or not re.fullmatch(r"Bearer tl_sb_[a-zA-Z0-9_-]{12,256}", auth)
                or not re.fullmatch("[0-9]{10}", stamp) or abs(time.time() - int(stamp)) > 60
                or not re.fullmatch("[a-f0-9]{64}", signature)):
            raise HTTPException(403, "INVALID_TASK_SIGNATURE")
        raw = bytearray()
        async for chunk in request.stream():
            if len(raw) + len(chunk) > 32768:
                raise HTTPException(413, "TASK_TOO_LARGE")
            raw.extend(chunk)
        credential = hash_secret(auth[7:])
        signed = "\n".join((request.method + " " + request.url.path, stamp, credential,
                            hashlib.sha256(raw).hexdigest()))
        if not hmac.compare_digest(hmac.new(secret, signed.encode(), hashlib.sha256).hexdigest(), signature):
            raise HTTPException(403, "INVALID_TASK_SIGNATURE")
        return credential, raw

    @router.post("")
    async def submit(request: Request, response: Response):
        credential, raw = await verify(request, response)
        try:
            command = TaskCommand.model_validate_json(raw)
        except ValueError:
            raise HTTPException(422, "INVALID_TASK") from None
        return await service.submit(credential, command)

    @router.get("/{operation}")
    async def lookup(operation: OPERATION, request: Request, response: Response):
        credential, _ = await verify(request, response)
        return await service.lookup(credential, operation)

    return router
