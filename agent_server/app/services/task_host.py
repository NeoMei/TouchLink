"""Opt-in TouchLink host wiring for SuperBots proactive tasks (B26/B30-B34).

Default-off: main.py imports and mounts TaskHost only when
SUPERBOTS_TASK_ENABLED=true. Even when mounted, submit stays disabled for every
action unless explicitly listed in SUPERBOTS_TASK_SUBMIT_ACTIONS, while lookup
of already-reserved orders remains available to authorized readActions bearers.
"""
from __future__ import annotations

import os
import secrets
import time
from typing import Any, Literal

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field, ValidationError
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import settings
from app.core.security import constant_time_equals, hash_secret
from app.db.models import Device, Tenant, User, resolve_device_type, utcnow
from app.gateway.ws_hub import DeviceSession, RpcCallError
from app.api.v1.task_actions import task_router
from app.services.dispatch import OPERATION, authorize, digest
from app.services.task_actions import (
    Action,
    Adapter,
    Observation,
    TaskCommand,
    TaskOrder,
    TaskService,
    require,
)
from app.services.task_sources import Source, SourceVersion, TaskSources
from app.services.task_wechat_followup import WechatFollowup
from app.services.task_wechat_group import WechatGroupNotice
from app.services.task_wechat_moments import WechatMoments
from app.services.task_xhs_comment import XhsCommentReply
from app.services.task_xhs_dm import XhsDirectMessage
from app.services.task_xhs_note import XhsNote
from app.services.wechat_cs_device_assignment import SHARED_POOL_NAMES
from app.services.wechat_ui_locator import device_exec_lock

# Ensure ORM models are registered on Base.metadata before init_db() runs.
_TASK_TABLES = (TaskOrder, SourceVersion)

ROOT = "/api/v1/services/wechat-cs/superbots"
PERFORM_METHOD = "superbots.taskPerform"
LOOKUP_METHOD = "superbots.taskLookup"

RULES = (
    WechatFollowup(),
    WechatGroupNotice(),
    WechatMoments(),
    XhsDirectMessage(),
    XhsCommentReply(),
    XhsNote(),
)
VALID_ACTIONS: frozenset[str] = frozenset(rule.action for rule in RULES)


def capability_for(action: str) -> str:
    return f"superbots_task_{action.replace('.', '_')}_v1"


class _TaskReply(BaseModel):
    model_config = ConfigDict(strict=True, extra="forbid", hide_input_in_errors=True)
    challenge: str = Field(pattern=r"^[0-9a-f]{64}$")
    operation: OPERATION
    context: str = Field(pattern=r"^[0-9a-f]{64}$")
    kind: Literal["observed", "not_executed", "unknown", "in_review", "rejected"]
    details: dict[str, Any] = Field(repr=False)
    native: str | None = Field(default=None, pattern=r"^[a-zA-Z0-9_-]{1,128}$")


class _HostTaskService(TaskService):
    """Refreshes the signed TaskSources high-water mark before every DB read."""

    def __init__(self, db, hub, adapters, *, sources: TaskSources, enabled: bool, timeout: float = 15.0):
        super().__init__(db, hub, adapters, enabled=enabled, timeout=timeout)
        self._sources = sources

    async def submit(self, credential: str, cmd: TaskCommand):
        await self._sources.refresh(self.db)
        return await super().submit(credential, cmd)

    async def lookup(self, credential: str, operation: str):
        await self._sources.refresh(self.db)
        return await super().lookup(credential, operation)

    async def _record(self, credential: str, operation: str, evidence: Observation | None):
        await self._sources.refresh(self.db)
        return await super()._record(credential, operation, evidence)


class TaskHost:
    def __init__(self, cfg, database_url: str, *, timeout: float = 15.0):
        if not isinstance(database_url, str) or not database_url.startswith(("postgresql://", "postgresql+asyncpg://")):
            raise ValueError("superbots_task_enabled requires a PostgreSQL database URL")
        secret = (cfg.superbots_task_secret or "").encode("utf-8")
        issuer = (cfg.superbots_task_issuer_secret or "").encode("utf-8")
        if len(secret) < 32:
            raise ValueError("superbots_task_secret must be at least 32 bytes")
        if len(issuer) < 32:
            raise ValueError("superbots_task_issuer_secret must be at least 32 bytes")
        if constant_time_equals(secret.decode("utf-8"), issuer.decode("utf-8")):
            raise ValueError("superbots_task_secret and superbots_task_issuer_secret must differ")
        sources_file = (cfg.superbots_task_sources_file or "").strip()
        if not sources_file or not os.path.isabs(sources_file):
            raise ValueError("superbots_task_sources_file must be an absolute path")
        raw_actions = list(cfg.superbots_task_submit_actions or ())
        if len(set(raw_actions)) != len(raw_actions) or any(a not in VALID_ACTIONS for a in raw_actions):
            raise ValueError("invalid superbots_task_submit_actions")

        self._cfg = cfg
        self._secret = secret
        self._submit_actions = frozenset(raw_actions)
        self._timeout = timeout
        self._rules = {rule.action: rule for rule in RULES}
        self.sources = TaskSources(sources_file, issuer)
        self._db = None
        self._hub = None
        self.service: _HostTaskService | None = None

    def mount(self, app, db_mgr, ws_hub) -> None:
        self._db = db_mgr
        self._hub = ws_hub
        adapters = tuple(self._adapter(rule) for rule in RULES)
        self.service = _HostTaskService(
            db_mgr,
            ws_hub,
            adapters,
            sources=self.sources,
            enabled=bool(self._submit_actions),
            timeout=self._timeout,
        )
        app.state.task_host = self
        app.include_router(task_router(self.service, self._secret), prefix=ROOT)

    async def start(self) -> None:
        if self._db is None:
            raise RuntimeError("TaskHost must be mounted before start()")
        await self.sources.refresh(self._db)

    def _adapter(self, rule) -> Adapter:
        action: Action = rule.action

        async def lock(session: AsyncSession, credential: str, tenant: str, account: str,
                       target: str, requested: str):
            if requested != action:
                return None
            source = await self.sources.locked(session, credential, action, account)
            if (source.tenantId != tenant or source.accountId != account
                    or not action.startswith(source.platform + ".")):
                return None
            if action == "wechat.followup":
                scope = await authorize(session, credential)
                require(scope.dev.id == source.phoneId and scope.grant.user_id == source.userId,
                        "TASK_DEVICE_MISMATCH")
            await self._phone(session, source, action, require_perform=True)
            return source.permit(action, target)

        async def can_read(session: AsyncSession, credential: str, account: str) -> bool:
            try:
                await self.sources.locked(session, credential, action, account)
                return True
            except HTTPException as exc:
                if exc.status_code == 404:
                    return False
                raise

        async def perform(cmd: TaskCommand, context: str) -> Observation | None:
            return await self._perform(cmd, context)

        async def lookup(operation: str, context: str) -> Observation | None:
            return await self._lookup(operation, context)

        return Adapter(
            rule=rule,
            lock=lock,
            can_read=can_read,
            perform=perform,
            lookup=lookup,
            enabled=action in self._submit_actions,
        )

    async def _phone(self, session: AsyncSession, source: Source, action: str, *,
                     require_perform: bool) -> tuple[Device, DeviceSession]:
        user = await session.get(User, source.userId, with_for_update=True)
        device = await session.get(Device, source.phoneId, with_for_update=True)
        if (not user or user.status != "active" or not device or device.owner_user_id != user.id
                or (device.tenant_id and device.tenant_id != user.tenant_id)
                or resolve_device_type(device) != "phone" or device.android_api < 29
                or device.pool_name.strip().lower() in SHARED_POOL_NAMES | {"clean_hw"}
                or "simulated_test_device" in device.capabilities
                or not constant_time_equals(source.phoneDigest, hash_secret(f"{device.id}:{device.token_hash}"))):
            raise HTTPException(403, "DEVICE_FORBIDDEN")
        if user.tenant_id:
            team = await session.get(Tenant, user.tenant_id, with_for_update=True)
            if not team or team.status != "active":
                raise HTTPException(403, "DEVICE_FORBIDDEN")

        phone = self._hub.get_session(device.id)
        ttl = self._cfg.heartbeat_timeout_sec
        cap = capability_for(action)
        methods_ok = LOOKUP_METHOD in (phone.supported_methods if phone else ())
        if require_perform:
            methods_ok = methods_ok and PERFORM_METHOD in (phone.supported_methods if phone else ())
        if (not phone or phone.closed or phone.paused or not phone.authenticated or not phone.registered
                or phone.device_id != device.id or device.status != "idle"
                or not constant_time_equals(device.token_hash, phone.auth_token_hash)
                or not 0 <= (utcnow() - phone.last_seen).total_seconds() <= ttl
                or not 0 <= time.monotonic() - phone.reception_mono <= ttl
                or not methods_ok
                or cap not in phone.registered_tasks
                or cap not in phone.reception.get("tasks", ())
                or "simulated_test_device" in phone.capabilities
                or not phone.reception.get("screen_on")
                or phone.reception.get("unlocked") is not True
                or not phone.reception.get("a11y")
                or (require_perform and bool(phone.login_cancel_params))):
            raise HTTPException(409, "DEVICE_UNAVAILABLE")
        return device, phone

    def _parse_reply(self, data: Any, *, challenge: str, operation: str, context: str,
                     device_id: str, phone: DeviceSession) -> Observation | None:
        if self._hub.get_session(device_id) is not phone or phone.closed:
            return None
        try:
            reply = _TaskReply.model_validate(data)
        except ValidationError:
            return None
        if (not constant_time_equals(challenge, reply.challenge)
                or reply.operation != operation or reply.context != context):
            return None
        return Observation(
            operation=reply.operation,
            context=reply.context,
            kind=reply.kind,
            details=reply.details,
            native=reply.native,
        )

    async def _perform(self, cmd: TaskCommand, context: str) -> Observation | None:
        d = cmd.delivery
        try:
            await self.sources.refresh(self._db)
            async with self._db.session_factory.begin() as session:
                row = await session.get(TaskOrder, d.operationId)
                if not row or row.context != context or row.receipt["proof"]["kind"] != "unknown":
                    return None
                source = await self.sources.locked(session, row.credential, d.action, cmd.accountId)
                permit = source.permit(d.action, d.targetRef)
                require(permit is not None, "TASK_NOT_GRANTED")
                permit.validate(cmd)
                device, phone = await self._phone(session, source, d.action, require_perform=True)
                device_id = device.id
                credential = row.credential

            remaining_lock = min(self._timeout, (d.expiresAt - utcnow()).total_seconds())
            if remaining_lock <= 0:
                return None
            async with device_exec_lock.serial_hold(device_id, "task:" + d.operationId,
                                                    wait_timeout_sec=remaining_lock):
                await self.sources.refresh(self._db)
                async with self._db.session_factory.begin() as session:
                    source = await self.sources.locked(session, credential, d.action, cmd.accountId)
                    permit = source.permit(d.action, d.targetRef)
                    require(permit is not None, "TASK_NOT_GRANTED")
                    permit.validate(cmd)
                    if d.action == "wechat.followup":
                        scope = await authorize(session, credential)
                        require(scope.dev.id == source.phoneId and scope.grant.user_id == source.userId,
                                "TASK_DEVICE_MISMATCH")
                    _, current_phone = await self._phone(session, source, d.action, require_perform=True)
                    if current_phone is not phone:
                        return None
                    check = await self._rules[d.action].verify(
                        session, self._hub, credential, cmd, permit, reserve=False,
                    )
                    active = await session.get(TaskOrder, d.operationId, with_for_update=True)
                    if (not active or active.context != context or active.credential != credential
                            or active.occupied != check.occupancy
                            or active.expected != digest(check.expected)
                            or active.receipt["proof"]["kind"] != "unknown"):
                        return None
                    login_proof = source.loginProofRef

                remaining = min(self._timeout, (d.expiresAt - utcnow()).total_seconds())
                if remaining <= 0:
                    return None
                challenge = secrets.token_hex(32)
                payload = {
                    "challenge": challenge,
                    "operationId": d.operationId,
                    "context": context,
                    "action": d.action,
                    "accountId": cmd.accountId,
                    "instanceRef": d.instanceRef,
                    "epoch": d.epoch,
                    "authRev": d.authRev,
                    "executionEpoch": d.executionEpoch,
                    "targetRef": d.targetRef,
                    "targetRev": cmd.targetRev,
                    "subjectRef": cmd.subjectRef,
                    "snapshotRef": d.snapshotRef,
                    "snapshotDigest": d.snapshotDigest,
                    "expiresMs": int(d.expiresAt.timestamp() * 1000),
                    "loginProofRef": login_proof,
                    "manual": cmd.manual.model_dump(mode="json", exclude_none=True),
                }
                if cmd.sendId:
                    payload["sendId"] = cmd.sendId
                raw = await self._hub.call_rpc(
                    device_id,
                    PERFORM_METHOD,
                    payload,
                    timeout=remaining,
                    session=phone,
                )
                return self._parse_reply(
                    raw,
                    challenge=challenge,
                    operation=d.operationId,
                    context=context,
                    device_id=device_id,
                    phone=phone,
                )
        except (HTTPException, RpcCallError, TimeoutError, OSError, RuntimeError):
            return None

    async def _lookup(self, operation: str, context: str) -> Observation | None:
        try:
            await self.sources.refresh(self._db)
            async with self._db.session_factory.begin() as session:
                row = await session.get(TaskOrder, operation)
                if (not row or row.context != context
                        or row.receipt["proof"]["kind"] in ("observed", "not_executed")):
                    return None
                action = row.receipt["action"]
                account = row.receipt["accountId"]
                source = await self.sources.locked(session, row.credential, action, account)
                device, phone = await self._phone(session, source, action, require_perform=False)
                device_id = device.id
                params = {
                    "operationId": operation,
                    "context": context,
                    "action": action,
                    "accountId": account,
                    "instanceRef": source.instanceRef,
                    "epoch": source.epoch,
                    "authRev": source.authRev,
                    "loginProofRef": source.loginProofRef,
                }
            challenge = secrets.token_hex(32)
            raw = await self._hub.call_rpc(
                device_id,
                LOOKUP_METHOD,
                {"challenge": challenge, **params},
                timeout=min(self._timeout, 10.0),
                session=phone,
            )
            return self._parse_reply(
                raw,
                challenge=challenge,
                operation=operation,
                context=context,
                device_id=device_id,
                phone=phone,
            )
        except (HTTPException, RpcCallError, TimeoutError, OSError, RuntimeError):
            return None
