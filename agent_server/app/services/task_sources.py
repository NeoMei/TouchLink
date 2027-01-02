"""Server-only signed task authority. No permission can come from the SB POST."""
from __future__ import annotations

import asyncio
import hashlib
import hmac
import os
import stat
from dataclasses import dataclass
from datetime import datetime
from typing import Literal

from fastapi import HTTPException
from pydantic import AwareDatetime, Field, model_validator
from sqlalchemy import BigInteger, String, text
from sqlalchemy.orm import Mapped, mapped_column

from app.core.security import hash_secret
from app.db.models import Base, utcnow
from app.services.dispatch import HEX, REF, VERSION, digest
from app.services.task_actions import Action, Permit, Wire, require

_DOMAIN = b"TL_TASK_SOURCES_V1\n"
_LIMIT = 2 * 1024 * 1024


class SourceVersion(Base):
    """Only revision and digests persist. Never move a bearer to a new account."""
    __tablename__ = "sb_task_source_versions"
    key: Mapped[str] = mapped_column(String(64), primary_key=True)
    revision: Mapped[int] = mapped_column(BigInteger)
    fingerprint: Mapped[str] = mapped_column(String(64))


class Grant(Wire):
    action: Action
    targetRef: REF
    targetRev: VERSION
    subjectRef: REF
    agentRev: VERSION
    grantRev: VERSION
    executionEpoch: VERSION
    approvalId: REF
    approvalDigest: HEX
    snapshotDigest: HEX
    starts: AwareDatetime
    ends: AwareDatetime
    proofRef: REF
    facts: dict = Field(repr=False)

    @model_validator(mode="after")
    def check(self):
        if self.starts >= self.ends or not self.facts:
            raise ValueError("invalid authority window")
        if self.action in ("wechat.followup", "xiaohongshu.dm"):
            dates = ["consentUntil"]
            if self.action == "xiaohongshu.dm":
                dates += ["platformFrom", "platformUntil"]
            for key in dates:
                value = self.facts.get(key)
                if not isinstance(value, str) or datetime.fromisoformat(value).utcoffset() is None:
                    raise ValueError("absolute deadline required")
        return self


class Source(Wire):
    credentialHash: HEX
    tenantId: REF
    accountId: REF
    instanceRef: REF
    deviceId: REF  # SB-visible device reference; never used as a physical route
    epoch: VERSION
    authRev: VERSION
    userId: REF
    phoneId: REF
    phoneDigest: HEX
    platform: Literal["wechat", "xiaohongshu"]
    basis: Literal["verified_platform"]
    loginProofRef: REF
    readActions: list[Action] = Field(min_length=1, max_length=6)
    grants: list[Grant] = Field(max_length=2048)

    @model_validator(mode="after")
    def check(self):
        if (len(set(self.readActions)) != len(self.readActions)
                or any(not a.startswith(self.platform + ".") for a in self.readActions)
                or any(g.action not in self.readActions for g in self.grants)
                or len({(g.action, g.targetRef) for g in self.grants}) != len(self.grants)):
            raise ValueError("ambiguous task scope")
        return self

    def identity(self):
        return digest(self.model_dump(exclude={"grants", "readActions", "loginProofRef"}))

    def permit(self, action, target):
        g = next((g for g in self.grants if g.action == action and g.targetRef == target), None)
        if not g:
            return None
        facts = g.facts.copy()
        for key in ("platformFrom", "platformUntil", "consentUntil"):
            if key in facts:
                facts[key] = datetime.fromisoformat(facts[key])
        return ApprovedPermit(self.tenantId, self.accountId, self.deviceId, self.instanceRef,
                              action, self.epoch, self.authRev, g.grantRev, g.agentRev,
                              g.executionEpoch, target, g.targetRev, g.subjectRef, g.starts,
                              g.ends, True, facts, g)


@dataclass(frozen=True)
class ApprovedPermit(Permit):
    grant: Grant

    def validate(self, cmd):
        super().validate(cmd)
        g = self.grant
        require((cmd.approvalId, cmd.approvalDigest, cmd.delivery.snapshotDigest)
                == (g.approvalId, g.approvalDigest, g.snapshotDigest), "APPROVAL_CHANGED")


class Snapshot(Wire):
    revision: VERSION
    expiresAt: AwareDatetime
    sources: list[Source] = Field(max_length=256)

    @model_validator(mode="after")
    def check(self):
        if len({s.credentialHash for s in self.sources}) != len(self.sources):
            raise ValueError("ambiguous bearer")
        return self


class TaskSources:
    def __init__(self, path: str, issuer: bytes):
        self.path = path
        self._issuer = issuer

    def _read(self):
        try:
            fd = os.open(self.path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
            with os.fdopen(fd, "rb") as f:
                info = os.fstat(fd)
                if (not stat.S_ISREG(info.st_mode) or info.st_mode & 0o077
                        or info.st_uid not in (0, os.geteuid()) or info.st_size > _LIMIT):
                    raise ValueError
                signature, _, raw = f.read(_LIMIT + 1).partition(b"\n")
            expected = hmac.new(self._issuer, _DOMAIN + raw, hashlib.sha256).hexdigest().encode()
            if not hmac.compare_digest(expected, signature):
                raise ValueError
            feed = Snapshot.model_validate_json(raw)
            if feed.expiresAt <= utcnow():
                raise ValueError
            return feed, hashlib.sha256(raw).hexdigest()
        except (OSError, TypeError, ValueError, OverflowError):
            raise HTTPException(503, "TASK_SOURCE_UNAVAILABLE") from None

    async def refresh(self, db):
        # Commit the high-water mark independently: even a denied request
        # must not allow an old signed file to reinstate a withdrawn grant.
        feed, fingerprint = await asyncio.to_thread(self._read)
        async with db.session_factory.begin() as session:
            await session.execute(text("SELECT pg_advisory_xact_lock(71400035)"))
            current = await session.get(SourceVersion, "active", with_for_update=True)
            if current and current.revision >= feed.revision:
                require((current.revision, current.fingerprint) == (feed.revision, fingerprint),
                        "TASK_SOURCE_ROLLBACK")
                return
            for s in feed.sources:
                old = await session.get(SourceVersion, s.credentialHash)
                if old:
                    require(old.fingerprint == s.identity(), "TASK_CHANNEL_CHANGED")
                else:
                    session.add(SourceVersion(key=s.credentialHash, revision=feed.revision,
                                              fingerprint=s.identity()))
            if current:
                current.revision, current.fingerprint = feed.revision, fingerprint
            else:
                session.add(SourceVersion(key="active", revision=feed.revision, fingerprint=fingerprint))

    async def locked(self, session, credential, action, account):
        current = await session.get(SourceVersion, "active", with_for_update={"read": True})
        feed, fingerprint = await asyncio.to_thread(self._read)
        require(current and (current.revision, current.fingerprint) == (feed.revision, fingerprint),
                "TASK_SOURCE_CHANGED")
        source = next((s for s in feed.sources if s.credentialHash == credential), None)
        if not source or account != source.accountId or action not in source.readActions:
            raise HTTPException(404, "TASK_NOT_FOUND")
        return source

