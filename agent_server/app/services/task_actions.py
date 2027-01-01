"""Single-use SuperBots proactive actions. No device client or timer is started here."""
from __future__ import annotations

import asyncio
import re
import secrets
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Awaitable, Callable, Literal, Protocol

from fastapi import HTTPException
from pydantic import AwareDatetime, BaseModel, ConfigDict, Field, model_validator
from sqlalchemy import JSON, DateTime, String
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import Mapped, mapped_column

from app.core.security import hash_secret
from app.db.models import Base, utcnow
from app.services.dispatch import HEX, OPERATION, REF, VERSION, digest

Action = Literal["wechat.followup", "wechat.group_notice", "wechat.moments",
                 "xiaohongshu.dm", "xiaohongshu.comment", "xiaohongshu.note"]


def require(ok, code="STALE_TASK"):
    if not ok:
        raise HTTPException(409, code)


def ref(value) -> bool:
    return isinstance(value, str) and bool(re.fullmatch(r"[a-zA-Z0-9_-]{1,128}", value))


def sha(value) -> bool:
    return isinstance(value, str) and bool(re.fullmatch(r"[a-f0-9]{64}", value))


def length(value: str) -> int:
    return len(value.encode("utf-16-le")) // 2


class Wire(BaseModel):
    model_config = ConfigDict(strict=True, extra="forbid", hide_input_in_errors=True, frozen=True)


class Claim(Wire):
    operationId: OPERATION
    action: Action
    executionEpoch: VERSION
    instanceRef: REF
    epoch: VERSION
    authRev: VERSION
    targetRef: REF
    snapshotRef: REF
    snapshotDigest: HEX
    expiresAt: AwareDatetime


class Manual(Wire):
    action: Action
    accountId: REF
    epoch: VERSION
    authRev: VERSION
    grantRev: VERSION
    agentRev: VERSION
    body: str = Field(min_length=1, max_length=1000, repr=False)
    conversationId: REF | None = None
    assignmentRev: VERSION | None = None
    consentRef: REF | None = None
    groupRef: REF | None = None
    audienceRef: REF | None = None
    audienceRev: VERSION | None = None
    noteRef: REF | None = None
    commentRef: REF | None = None
    title: str | None = Field(default=None, min_length=1, max_length=20, repr=False)
    coverRef: REF | None = None

    @model_validator(mode="after")
    def fields_for_action(self):
        private = {"conversationId", "assignmentRev", "consentRef"}
        public = {"audienceRef", "audienceRev"}
        needed, maximum = {
            "wechat.followup": (private, 239),
            "wechat.group_notice": ({"groupRef", "assignmentRev"}, 239),
            "wechat.moments": (public, 500),
            "xiaohongshu.dm": (private, 500),
            "xiaohongshu.comment": ({"noteRef", "commentRef"}, 300),
            "xiaohongshu.note": (public | {"title", "coverRef"}, 1000),
        }[self.action]
        optional = {k for k, v in type(self).model_fields.items() if not v.is_required()}
        if self.model_fields_set & optional != needed or any(getattr(self, k) is None for k in needed):
            raise ValueError("wrong task fields")
        if not self.body.strip() or "\x00" in self.body or length(self.body) > maximum:
            raise ValueError("invalid text")
        if self.title and (not self.title.strip() or "\x00" in self.title or length(self.title) > 20):
            raise ValueError("invalid title")
        return self


class TaskCommand(Wire):
    tenantId: REF
    accountId: REF
    deviceId: REF
    approvalId: REF
    approvalDigest: HEX
    requestId: REF
    challengeRef: REF
    part: Literal[0]
    delivery: Claim
    manual: Manual
    targetRev: VERSION
    subjectRef: REF
    sendId: REF | None = None

    @model_validator(mode="after")
    def check_claim(self):
        d, m = self.delivery, self.manual
        legacy = d.action == "wechat.followup"
        expected = hash_secret(m.body) if legacy else digest(m.model_dump(exclude_none=True))
        if (type(self.part) is not int or d.action != m.action or d.epoch != m.epoch or d.authRev != m.authRev
                or self.accountId != m.accountId or legacy != bool(self.sendId) or d.snapshotDigest != expected
                or (m.groupRef or m.commentRef or m.audienceRef or d.targetRef) != d.targetRef
                or (m.audienceRev and m.audienceRev != self.targetRev)):
            raise ValueError("claim mismatch")
        return self

    def context(self):
        return digest(self.model_dump(mode="json", exclude_none=True))


@dataclass(frozen=True)
class Permit:
    """Independent issuer snapshot, locked by the host; never decoded from the POST."""
    tenant: str
    account: str
    device: str
    instance: str
    action: str
    epoch: int
    auth_rev: int
    grant_rev: int
    agent_rev: int
    execution_epoch: int
    target: str
    target_rev: int
    subject: str
    starts: datetime
    ends: datetime
    enabled: bool
    facts: dict

    def validate(self, cmd: TaskCommand):
        d = cmd.delivery
        require(self.enabled is True and self.starts <= utcnow() < d.expiresAt <= self.ends)
        require((self.tenant, self.account, self.device, self.instance, self.action, self.epoch, self.auth_rev,
                 self.grant_rev, self.agent_rev, self.execution_epoch, self.target, self.target_rev, self.subject)
                == (cmd.tenantId, cmd.accountId, cmd.deviceId, d.instanceRef, d.action, d.epoch, d.authRev,
                    cmd.manual.grantRev, cmd.manual.agentRev, d.executionEpoch, d.targetRef,
                    cmd.targetRev, cmd.subjectRef))


class TaskOrder(Base):
    """Persist no command, message, raw customer identifier or bearer."""
    __tablename__ = "sb_proactive_orders"
    operation: Mapped[str] = mapped_column(String(36), primary_key=True)
    credential: Mapped[str] = mapped_column(String(64))
    context: Mapped[str] = mapped_column(String(64))
    approval: Mapped[str] = mapped_column(String(64), unique=True)
    request: Mapped[str] = mapped_column(String(64), unique=True)
    challenge: Mapped[str] = mapped_column(String(64), unique=True)
    occupied: Mapped[str | None] = mapped_column(String(64), unique=True)
    native: Mapped[str | None] = mapped_column(String(64), unique=True)
    expected: Mapped[str] = mapped_column(String(64))
    lookup_after: Mapped[datetime | None] = mapped_column(DateTime(timezone=True))
    receipt: Mapped[dict] = mapped_column(JSON)
    legacy: Mapped[str | None] = mapped_column(String(64))


@dataclass(frozen=True)
class Plan:
    expected: dict
    occupancy: str
    legacy: str | None = None


class Rule(Protocol):
    action: str

    async def verify(self, session, hub, credential: str, cmd: TaskCommand,
                     permit: Permit, *, reserve: bool) -> Plan: ...


@dataclass(frozen=True)
class Observation:
    operation: str
    context: str
    kind: Literal["observed", "not_executed", "unknown", "in_review", "rejected"]
    details: dict
    native: str | None = None


@dataclass(frozen=True)
class Adapter:
    """The host provides an authenticated, account-specific database reader and
    a single guarded native operation. Lookup never receives executable content.
    The native adapter must atomically enforce context, identity and expiry.
    """
    rule: Rule
    lock: Callable[..., Awaitable[Permit | None]]
    can_read: Callable[..., Awaitable[bool]]
    perform: Callable[[TaskCommand, str], Awaitable[Observation | None]]
    lookup: Callable[[str, str], Awaitable[Observation | None]]
    enabled: bool = False


def initial(cmd: TaskCommand) -> dict:
    d = cmd.delivery
    proof = dict(instanceRef=d.instanceRef, epoch=d.epoch, authRev=d.authRev,
                 executionEpoch=d.executionEpoch, targetRef=d.targetRef, snapshotDigest=d.snapshotDigest,
                 requestId=cmd.requestId, part=0, proofRef=secrets.token_hex(24), observedAt=utcnow().isoformat(),
                 kind="unknown", basis="transport")
    if cmd.sendId:
        proof["sendId"] = cmd.sendId
    details = dict(subjectRef=cmd.subjectRef, targetRev=cmd.targetRev, accountId=cmd.accountId,
                   action=d.action, requestId=cmd.requestId, snapshotDigest=d.snapshotDigest)
    return dict(operationId=d.operationId, accountId=cmd.accountId, action=d.action, proof=proof, details=details)


class TaskService:
    def __init__(self, db, hub, adapters: tuple[Adapter, ...] = (), *, enabled=False, timeout=15.0):
        self.db, self.hub, self.enabled, self.timeout = db, hub, enabled, timeout
        self.adapters = {a.rule.action: a for a in adapters}
        if len(self.adapters) != len(adapters):
            raise ValueError("duplicate task rule")

    async def _access(self, session, credential, operation):
        row = await session.get(TaskOrder, operation)
        if not row or row.credential != credential:
            raise HTTPException(404, "TASK_NOT_FOUND")
        adapter = self.adapters.get(row.receipt["action"])
        if not adapter or not await adapter.can_read(session, credential, row.receipt["accountId"]):
            raise HTTPException(404, "TASK_NOT_FOUND")
        row = await session.get(TaskOrder, operation, with_for_update=True, populate_existing=True)
        return row, adapter

    async def _check(self, session, adapter, credential, cmd, reserve):
        if self.enabled is not True or not adapter or adapter.enabled is not True:
            raise HTTPException(404, "TASK_DISABLED")
        p = await adapter.lock(session, credential, cmd.tenantId, cmd.accountId,
                               cmd.delivery.targetRef, cmd.delivery.action)
        require(p is not None, "TASK_NOT_GRANTED")
        p.validate(cmd)
        return await adapter.rule.verify(session, self.hub, credential, cmd, p, reserve=reserve)

    async def submit(self, credential: str, cmd: TaskCommand):
        d, context = cmd.delivery, cmd.context()
        adapter = self.adapters.get(d.action)
        try:
            async with self.db.session_factory.begin() as session:
                if await session.get(TaskOrder, d.operationId):
                    current, _ = await self._access(session, credential, d.operationId)
                    require(current.context == context, "TASK_CONFLICT")
                    return current.receipt
                plan = await self._check(session, adapter, credential, cmd, True)
                row = TaskOrder(operation=d.operationId, credential=credential, context=context,
                                approval=digest([cmd.tenantId, cmd.approvalId]),
                                request=digest([cmd.tenantId, cmd.requestId]),
                                challenge=hash_secret(cmd.challengeRef), occupied=plan.occupancy,
                                expected=digest(plan.expected), receipt=initial(cmd), legacy=plan.legacy,
                                lookup_after=d.expiresAt)
                session.add(row)
        except IntegrityError:
            async with self.db.session_factory.begin() as session:
                current = await session.get(TaskOrder, d.operationId)
                if not current or current.context != context or current.credential != credential:
                    raise HTTPException(409, "TASK_OCCUPIED") from None
                return (await self._access(session, credential, d.operationId))[0].receipt

        # A crash from here on leaves only lookup authority. Never retry the effect.
        async with self.db.session_factory.begin() as session:
            check = await self._check(session, adapter, credential, cmd, False)
            require(check.occupancy == row.occupied and digest(check.expected) == row.expected)
            require((await session.get(TaskOrder, d.operationId, with_for_update=True)).receipt["proof"]["kind"] == "unknown")
        remaining = min(self.timeout, (d.expiresAt - utcnow()).total_seconds())
        if remaining <= 0:
            return row.receipt
        try:
            evidence = await asyncio.wait_for(adapter.perform(cmd, context), remaining)
        except (TimeoutError, OSError, RuntimeError):
            evidence = None
        try:
            return await self._record(credential, d.operationId, evidence)
        finally:
            # Before this point an absence query could race the first submit.
            # After a crash, do not release lookup until the claim expires.
            async with self.db.session_factory.begin() as session:
                active = await session.get(TaskOrder, d.operationId, with_for_update=True)
                active.lookup_after = None

    async def lookup(self, credential: str, operation: str):
        async with self.db.session_factory.begin() as session:
            row, adapter = await self._access(session, credential, operation)
            if row.lookup_after and row.lookup_after.replace(tzinfo=timezone.utc) > utcnow():
                return row.receipt
            if row.receipt["proof"]["kind"] in ("observed", "not_executed"):
                return row.receipt
        try:
            evidence = await asyncio.wait_for(adapter.lookup(operation, row.context), self.timeout)
        except (TimeoutError, OSError, RuntimeError):
            return row.receipt
        return await self._record(credential, operation, evidence)

    async def _record(self, credential, operation, evidence):
        try:
            async with self.db.session_factory.begin() as session:
                row, _ = await self._access(session, credential, operation)
                return await settle(session, row, evidence)
        except IntegrityError:
            raise HTTPException(409, "NATIVE_ALREADY_BOUND") from None


async def settle(session, row: TaskOrder, result: Observation | None):
    old = row.receipt
    if not result or result.kind == "unknown" or old["proof"]["kind"] in ("observed", "not_executed"):
        return old
    require(result.operation == row.operation and result.context == row.context, "EVIDENCE_MISMATCH")
    details = result.details.copy()
    if result.kind == "not_executed":
        require(not row.native and not result.native and set(details) == {"confirmedAbsent"} and details["confirmedAbsent"] is True)
    else:
        require(ref(result.native))
        native = digest([old["accountId"], result.native])
        require(not row.native or row.native == native, "PUBLICATION_CHANGED")
        row.native = native
        if result.kind == "observed":
            # A native ID is unknown at approval time. All independent views
            # must identify that exact object, never a post with similar text.
            normalized = {key: "$native" if val == result.native and key in (
                "publicationRef", "moderationRef", "publisherPostRef", "viewerPostRef", "publicReplyRef"
            ) else val for key, val in details.items()}
            require(not any(value == "$native" for value in details.values())
                    and digest(normalized) == row.expected, "EVIDENCE_MISMATCH")
        else:
            require(old["action"] == "xiaohongshu.note" and result.kind in ("in_review", "rejected")
                    and details == {"moderation": result.kind})
            if old["proof"]["kind"] == "rejected" or old["proof"]["kind"] == result.kind:
                return old
    if result.kind == "not_executed" or (result.kind == "observed" and old["action"] != "xiaohongshu.comment"):
        row.occupied = None
    basis = {"observed": "sender_ui" if row.legacy else "native", "not_executed": "non_execution"}
    native = {"nativeRef": result.native} if result.native else {}
    proof = {**old["proof"], **native, "kind": result.kind, "basis": basis.get(result.kind, "transport"),
             "observedAt": utcnow().isoformat(), "proofRef": secrets.token_hex(24)}
    # Fixed shape is compared by digest before projecting any observation.
    row.receipt = {**old, "proof": proof, "details": {**old["details"], **details, **native}}
    if row.legacy:
        from app.services.task_wechat_followup import settle_legacy
        await settle_legacy(session, row, result)
    return row.receipt
