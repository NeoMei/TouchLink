"""B32. B29 observations alone confer no authority to contact a recipient."""
from datetime import datetime
from typing import NamedTuple

from fastapi import HTTPException

from app.db.models import utcnow
from app.services.dispatch import digest


class DirectPlan(NamedTuple):
    expected: dict
    occupancy: str
    legacy: None = None


def _window(facts, expires):
    dates = (facts.get("platformFrom"), facts.get("platformUntil"), facts.get("consentUntil"), expires)
    if not all(isinstance(d, datetime) and d.utcoffset() is not None for d in dates):
        return False
    start, end, consent, deadline = dates
    return start <= utcnow() < deadline <= min(end, consent)


class XhsDirectMessage:
    action = "xiaohongshu.dm"

    @classmethod
    def check(cls, cmd, f):
        m, d = cmd.manual, cmd.delivery
        approved = f.get("approved")
        revisions = ("assignmentRev", "ownerRev", "takeoverVersion", "lastInboundSeq", "backfillRev")
        if not (
            f.get("channel") == cls.action and f.get("accountId") == cmd.accountId
            and f.get("subjectRef") == cmd.subjectRef and f.get("recipientRef") == d.targetRef
            and f.get("conversationId") == m.conversationId and f.get("assignmentRev") == m.assignmentRev
            and f.get("verifiedPrivateThread") is True and f.get("allowed") is True
            and f.get("canSend") is True and f.get("canReadOriginal") is True
            and f.get("assigned") is True and f.get("owner") == "ai" and f.get("handoff") is False
            and f.get("blocked") is False and f.get("optedOut") is False and f.get("passivePending") is False
            and f.get("contactAllowed") is True and f.get("consentRef") == m.consentRef
            and f.get("consentAccountId") == cmd.accountId and f.get("consentTargetRef") == d.targetRef
            and f.get("consentConversationId") == m.conversationId and _window(f, d.expiresAt)
            and isinstance(approved, dict)
            and all(type(f.get(k)) is int and f[k] >= 0 and type(approved.get(k)) is int
                    and approved[k] == f[k] for k in revisions)
        ):
            raise HTTPException(409, "XHS_CONTACT_NOT_PERMITTED")
        return dict(channel=cls.action, conversationId=m.conversationId, recipientRef=d.targetRef,
                    senderAccountId=cmd.accountId, senderObserved=True, recipientObserved=True,
                    publicReply=False, messageDigest=digest(m.body))

    async def verify(self, session, hub, credential, cmd, permit, *, reserve):
        expected = self.check(cmd, permit.facts)
        key = digest([cmd.tenantId, cmd.accountId, self.action, cmd.subjectRef])
        return DirectPlan(expected, key)
