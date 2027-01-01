from datetime import timedelta
from types import SimpleNamespace

from fastapi import HTTPException
import pytest

from app.db.models import utcnow
from app.services.dispatch import digest
from app.services.task_xhs_dm import XhsDirectMessage

rule = XhsDirectMessage()


def manual():
    return dict(conversationId="thread", assignmentRev=2, consentRef="consent", body="练习方法")


def command():
    return SimpleNamespace(tenantId="team", accountId="app", subjectRef="nativeSubject",
                           delivery=SimpleNamespace(targetRef="target", expiresAt=utcnow()+timedelta(seconds=60)),
                           manual=SimpleNamespace(accountId="app", **manual()))


def facts():
    now = utcnow()
    versions = dict(assignmentRev=2, ownerRev=1, takeoverVersion=0, lastInboundSeq=5, backfillRev=0)
    return dict(channel=rule.action, accountId="app", recipientRef="target", subjectRef="nativeSubject",
                conversationId="thread", verifiedPrivateThread=True, assigned=True, allowed=True, owner="ai",
                canSend=True, canReadOriginal=True, passivePending=False, optedOut=False, blocked=False,
                handoff=False, contactAllowed=True, consentRef="consent", consentAccountId="app",
                consentConversationId="thread", consentTargetRef="target", consentUntil=now+timedelta(minutes=2),
                platformFrom=now-timedelta(minutes=1), platformUntil=now+timedelta(minutes=3),
                approved=versions, **versions)


def result():
    return dict(channel="xiaohongshu.dm", conversationId="thread", recipientRef="target",
                senderAccountId="app", senderObserved=True, recipientObserved=True, publicReply=False,
                messageDigest=digest("练习方法"))


@pytest.mark.parametrize("patch", [
    {"channel": "xiaohongshu.comment"}, {"accountId": "other"}, {"recipientRef": "elsewhere"},
    {"subjectRef": "alias"}, {"conversationId": "other"}, {"verifiedPrivateThread": False},
    {"assigned": False}, {"allowed": False}, {"canSend": False}, {"canReadOriginal": False},
    {"passivePending": True}, {"blocked": True}, {"optedOut": True}, {"handoff": True},
    {"contactAllowed": False}, {"consentAccountId": "other"}, {"consentTargetRef": "other"},
    {"consentConversationId": "different"}, {"consentRef": "reissued"}, {"owner": "human"},
    {"lastInboundSeq": 6}, {"assignmentRev": 3}, {"takeoverVersion": 2}, {"ownerRev": 3},
    {"backfillRev": 1}, {"approved": None}, {"consentUntil": None}, {"platformFrom": "yesterday"},
])
async def test_recheck_original_on_commit(patch):
    cmd, permit = command(), SimpleNamespace(facts=facts())
    plan = await rule.verify(None, None, None, cmd, permit, reserve=True)
    assert plan.expected == result() and plan.legacy is None
    assert plan.occupancy == digest(["team", "app", rule.action, "nativeSubject"])
    permit.facts.update(patch)
    with pytest.raises(HTTPException):
        await rule.verify(None, None, None, cmd, permit, reserve=False)


@pytest.mark.parametrize("field", ["platformFrom", "platformUntil", "consentUntil"])
def test_both_windows_must_cover_the_claim(field):
    cmd, f = command(), facts()
    f[field] = utcnow()+timedelta(seconds=30)
    with pytest.raises(HTTPException):
        rule.check(cmd, f)
    f[field] = utcnow().replace(tzinfo=None)
    with pytest.raises(HTTPException):
        rule.check(cmd, f)
