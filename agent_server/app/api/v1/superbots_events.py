"""Managed pulls only. Do not fall back to an operator or MCP identity."""
from __future__ import annotations

from typing import Annotated

from fastapi import APIRouter, Depends, Header, HTTPException, Request, Response
from pydantic import BaseModel, ConfigDict, Field
from pydantic_settings import BaseSettings, SettingsConfigDict
from sqlalchemy import text

from app.core.security import hash_secret
from app.services.superbots_ready import confirm_listener
from app.services.superbots_events import acknowledge, lock_source, lock_stream, open_stream, pull, resolve


class EventSettings(BaseSettings):
    model_config = SettingsConfigDict(env_file=".env", extra="ignore")
    superbots_ordered_events: bool = False
    superbots_listener_ready: bool = False


options = EventSettings()
router = APIRouter(prefix="/event-streams")
Identifier = Annotated[str, Field(pattern=r"^[A-Za-z0-9_-]{1,128}$")]
Cursor = Annotated[int, Field(ge=0, le=9007199254740991)]


class Open(BaseModel):
    model_config = ConfigDict(strict=True, extra="forbid")
    verificationId: Identifier
    proofRef: Identifier


class Bound(BaseModel):
    model_config = ConfigDict(strict=True, extra="forbid")
    streamId: Identifier


class Pull(Bound):
    afterSeq: Cursor | None = None
    limit: int = Field(default=50, ge=1, le=100)


class Resolve(Bound):
    seq: int = Field(ge=1, le=9007199254740991)
    eventId: Identifier
    payloadRef: Identifier
    proofRef: Identifier


class Ready(Bound):
    activationId: Identifier
    grantRev: int = Field(ge=1, le=9007199254740991)
    expectedSeq: Cursor


class Ack(Bound):
    ackSeq: Cursor


def _authenticate(request: Request, response: Response, authorization: str = Header("")) -> str:
    if not options.superbots_ordered_events:
        raise HTTPException(404, "NOT_ENABLED")
    response.headers["Cache-Control"] = "no-store"
    scheme, _, token = authorization.partition(" ")
    if scheme.lower() != "bearer" or not token.startswith("tl_sb_") or len(request.headers.getlist("Authorization")) != 1:
        raise HTTPException(401, "INVALID_GRANT")
    return hash_secret(token)


async def _handle(request: Request, token_hash: str, body: Open | Pull | Resolve | Ack) -> dict:
    db = request.app.state.db
    async with db.session_factory() as session, session.begin():
        if session.get_bind().dialect.name == "sqlite":
            await session.execute(text("BEGIN IMMEDIATE"))
        source = await lock_source(session, request.app.state.ws_hub, token_hash)
        if isinstance(body, Open):
            return await open_stream(session, source, body.verificationId, body.proofRef)
        stream = await lock_stream(session, source, body.streamId)
        if isinstance(body, Pull):
            return await pull(session, source, stream, body.afterSeq, body.limit)
        if isinstance(body, Resolve):
            return await resolve(session, source, stream, body.seq, body.eventId, body.payloadRef, body.proofRef)
        return await acknowledge(session, source, stream, body.ackSeq)


@router.post("/open")
async def open_events(request: Request, body: Open, token_hash=Depends(_authenticate)):
    return await _handle(request, token_hash, body)


@router.post("/pull")
async def pull_events(request: Request, body: Pull, token_hash=Depends(_authenticate)):
    return await _handle(request, token_hash, body)


@router.post("/resolve")
async def resolve_event(request: Request, body: Resolve, token_hash=Depends(_authenticate)):
    return await _handle(request, token_hash, body)


@router.post("/ack")
async def ack_events(request: Request, body: Ack, token_hash=Depends(_authenticate)):
    return await _handle(request, token_hash, body)


@router.post("/ready")
async def listener_ready(request: Request, body: Ready, token_hash=Depends(_authenticate)):
    if not options.superbots_listener_ready:
        raise HTTPException(404, "NOT_ENABLED")
    from app.api.v1.services import _reception_snapshot
    return await confirm_listener(request.app.state.db, request.app.state.ws_hub, token_hash,
                                  body.model_dump(), _reception_snapshot)
