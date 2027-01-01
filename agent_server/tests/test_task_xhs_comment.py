from types import SimpleNamespace

from fastapi import HTTPException
import pytest

from app.services.dispatch import digest
from app.services.task_xhs_comment import XhsCommentReply

rule = XhsCommentReply()


def manual():
    return dict(noteRef="note", commentRef="target", body="谢谢提问")


def command():
    return SimpleNamespace(tenantId="team", accountId="app", subjectRef="nativeSubject",
                           delivery=SimpleNamespace(targetRef="target"),
                           manual=SimpleNamespace(accountId="app", **manual()))


def facts():
    return dict(channel=rule.action, accountId="app", noteOwnerId="app", ownershipVerified=True,
                noteRef="note", noteSubjectRef="parent", approvedNoteSubjectRef="parent", parentSubjectRef="parent",
                noteRev=2, approvedNoteRev=2, noteAllowed=True, commentsOpen=True, noteDeleted=False,
                noteVisible=True, subjectRef="nativeSubject", parentVerified=True, commentRef="target",
                allowed=True, deleted=False, publiclyVisible=True, alreadyReplied=False, canReply=True,
                canVerifyPublicReply=True)


def result():
    return dict(channel="xiaohongshu.comment", authorAccountId="app", noteRef="note", noteSubjectRef="parent",
                commentRef="target", replyToSubjectRef="nativeSubject", publicReplyRef="native",
                repliedUnderOriginal=True, replyDigest=digest("谢谢提问"), publiclyVisible=True,
                externalViewerObserved=True, privateSent=False)


@pytest.mark.parametrize("patch", [
    {"channel": "xiaohongshu.dm"}, {"accountId": "other"}, {"noteOwnerId": "other"},
    {"ownershipVerified": False}, {"noteRef": "different"}, {"noteSubjectRef": "different"},
    {"parentSubjectRef": "different"}, {"approvedNoteSubjectRef": "changed"}, {"noteRev": 3},
    {"noteAllowed": False}, {"commentsOpen": False}, {"noteDeleted": True}, {"noteVisible": False},
    {"subjectRef": "alias"}, {"parentVerified": False}, {"commentRef": "different"},
    {"allowed": False}, {"deleted": True}, {"publiclyVisible": False}, {"alreadyReplied": True},
    {"canReply": False}, {"canVerifyPublicReply": False},
])
async def test_recheck_both_originals_on_commit(patch):
    cmd, permit = command(), SimpleNamespace(facts=facts())
    plan = await rule.verify(None, None, None, cmd, permit, reserve=True)
    assert plan.expected == {**result(), "publicReplyRef": "$native"} and plan.legacy is None
    assert plan.occupancy == digest(["team", "app", rule.action, "parent", "nativeSubject"])
    permit.facts.update(patch)
    with pytest.raises(HTTPException):
        await rule.verify(None, None, None, cmd, permit, reserve=False)


async def test_aliases_and_approvals_share_one_slot():
    cmd, permit = command(), SimpleNamespace(facts=facts())
    first = await rule.verify(None, None, None, cmd, permit, reserve=True)
    cmd.approvalId = "second"
    cmd.delivery.targetRef = cmd.manual.commentRef = permit.facts["commentRef"] = "newAlias"
    cmd.manual.noteRef = permit.facts["noteRef"] = "newNoteAlias"
    cmd.manual.body = "新的答复"
    second = await rule.verify(None, None, None, cmd, permit, reserve=True)
    assert first.expected != second.expected and first.occupancy == second.occupancy


@pytest.mark.parametrize("outcome", ["observed", "not_executed"])
async def test_two_approvals_compete_and_only_confirmed_absence_releases(outcome, tmp_path):
    import asyncio
    from datetime import timedelta
    from uuid import uuid4

    from app.db.models import utcnow
    from app.db.session import DatabaseManager

    tasks = pytest.importorskip("app.services.task_actions")
    now = utcnow()
    permit = tasks.Permit("team", "app", "device", "instance", rule.action, 1, 1, 1, 1, 1, "target", 1,
                          "nativeSubject", now-timedelta(minutes=1), now+timedelta(minutes=5), True, facts())
    calls = []

    def order():
        m = dict(action=rule.action, accountId="app", epoch=1, authRev=1, agentRev=1, grantRev=1, **manual())
        return tasks.TaskCommand(
            tenantId="team", accountId="app", deviceId="device", approvalId=uuid4().hex,
            approvalDigest=digest(m), requestId=uuid4().hex, challengeRef=uuid4().hex, part=0, manual=m,
            targetRev=1, subjectRef="nativeSubject", delivery=dict(
                operationId=str(uuid4()), action=rule.action, epoch=1, authRev=1, executionEpoch=1,
                instanceRef="instance", targetRef="target", snapshotRef=uuid4().hex, snapshotDigest=digest(m),
                expiresAt=now+timedelta(minutes=1)))

    async def lock(*args):
        return permit

    async def read(session, credential, account):
        return credential == "local" and account == "app"

    async def perform(cmd, context):
        calls.append(cmd.delivery.operationId)

    async def lookup(operation, context):
        if outcome == "observed":
            return tasks.Observation(operation, context, outcome, result(), "native")
        return tasks.Observation(operation, context, outcome, {"confirmedAbsent": True})

    db = DatabaseManager(f"sqlite+aiosqlite:///{tmp_path}/orders.sqlite")
    try:
        async with db.engine.begin() as conn:
            await conn.run_sync(tasks.TaskOrder.__table__.create)
        adapter = tasks.Adapter(rule, lock, read, perform, lookup, enabled=True)
        service = tasks.TaskService(db, None, (adapter,), enabled=True)
        pair = await asyncio.gather(service.submit("local", order()), service.submit("local", order()),
                                    return_exceptions=True)
        assert len(calls) == 1
        assert sum(isinstance(x, HTTPException) and x.detail == "TASK_OCCUPIED" for x in pair) == 1
        assert sum(isinstance(x, dict) and x["proof"]["kind"] == "unknown" for x in pair) == 1
        service = tasks.TaskService(db, None, (adapter,), enabled=True)
        assert (await service.lookup("local", calls[0]))["proof"]["kind"] == outcome
        if outcome == "observed":
            with pytest.raises(HTTPException, match="TASK_OCCUPIED"):
                await service.submit("local", order())
            assert len(calls) == 1
        else:
            await service.submit("local", order())
            assert len(calls) == 2
    finally:
        await db.close()
