from types import SimpleNamespace

from fastapi import HTTPException
import pytest

from app.services.dispatch import digest
from app.services.task_xhs_note import XhsNote

rule = XhsNote()
scope = digest(["friends"])
asset = digest("photo")


def manual():
    return dict(audienceRef="target", audienceRev=1, title="雨天摄影", body="使用自然光", coverRef="cover")


def command(account="app"):
    return SimpleNamespace(tenantId="team", accountId=account, subjectRef="nativeSubject",
                           manual=SimpleNamespace(accountId=account, **manual()))


def facts():
    return dict(channel=rule.action, accountId="app", intentRef="intent", approvedIntentRef="intent", allowed=True,
                canPublish=True, canReadPublication=True, canCheckModeration=True, canVerifyAudience=True,
                audienceSubjectRef="nativeSubject", audienceRef="target", audienceRev=1, audienceDigest=scope,
                approvedAudienceDigest=scope, exactScope=True, coverRef="cover", assetAccountId="app",
                assetDigest=asset, verifiedDigest=asset, approvedAssetDigest=asset, canReadAsset=True,
                approvedForPublication=True, validImage=True, revoked=False, approvedTitleDigest=digest("雨天摄影"),
                approvedBodyDigest=digest("使用自然光"))


def result():
    return dict(channel="xiaohongshu.note", authorAccountId="app", titleDigest=digest("雨天摄影"),
                bodyDigest=digest("使用自然光"), chatSent=False, coverRef="cover", coverDigest=asset,
                publicationRef="native", publicationObserved=True, moderationRef="native", moderation="approved",
                audienceRef="target", audienceRev=1, publishedAudienceDigest=scope, visibleAudienceDigest=scope,
                exactScope=True, viewerPostRef="native", authorizedViewerObserved=True, visible=True)


@pytest.mark.parametrize("patch", [
    {"channel": "xiaohongshu.dm"}, {"accountId": "another"}, {"intentRef": "another"}, {"intentRef": None},
    {"allowed": False}, {"canPublish": False}, {"canReadPublication": False}, {"canCheckModeration": False},
    {"canVerifyAudience": False}, {"audienceSubjectRef": "alias"}, {"audienceRef": "broad"}, {"audienceRev": 2},
    {"audienceDigest": digest("all")}, {"audienceDigest": "", "approvedAudienceDigest": ""}, {"exactScope": False},
    {"coverRef": "other"}, {"assetAccountId": "other"}, {"assetDigest": digest("another")},
    {"verifiedDigest": digest("changed")}, {"approvedAssetDigest": None}, {"canReadAsset": False},
    {"approvedForPublication": False}, {"validImage": False}, {"revoked": True},
    {"approvedTitleDigest": digest("changed")}, {"approvedBodyDigest": digest("new text")},
])
async def test_precommit_rechecks_title_body_asset_and_scope(patch):
    cmd, permit = command(), SimpleNamespace(facts=facts())
    plan = await rule.verify(None, None, None, cmd, permit, reserve=True)
    assert plan.expected == {**result(), "publicationRef": "$native", "moderationRef": "$native",
                             "viewerPostRef": "$native"}
    permit.facts.update(patch)
    with pytest.raises(HTTPException):
        await rule.verify(None, None, None, cmd, permit, reserve=False)


async def test_changing_accounts_does_not_create_another_publication_slot():
    permit = SimpleNamespace(facts=facts())
    plan = await rule.verify(None, None, None, command(), permit, reserve=True)
    permit.facts.update(accountId="other", assetAccountId="other")
    other = await rule.verify(None, None, None, command("other"), permit, reserve=True)
    assert other.occupancy == plan.occupancy == digest(["team", rule.action, "intent"])
    assert other.expected != plan.expected


@pytest.mark.parametrize("patch", [{"title": ""}, {"coverRef": None}, {"title": "字"*19+"😀"},
                                   {"body": "字"*999+"😀"}, {"intentRef": "client-controlled"}])
def test_strict_note_shape(patch):
    tasks = pytest.importorskip("app.services.task_actions")
    fields = dict(action=rule.action, accountId="app", epoch=1, authRev=1, grantRev=1, agentRev=1, **manual())
    with pytest.raises(ValueError):
        tasks.Manual(**{**fields, **patch})


async def test_pending_publication_keeps_native_id_and_blocks_account_switch():
    from datetime import timedelta
    from uuid import uuid4

    from app.db.models import utcnow
    from app.db.session import DatabaseManager

    tasks = pytest.importorskip("app.services.task_actions")
    now = utcnow()
    calls = []

    def order(account):
        m = dict(action=rule.action, accountId=account, epoch=1, authRev=1, agentRev=1, grantRev=1, **manual())
        return tasks.TaskCommand(
            tenantId="team", accountId=account, deviceId="device", approvalId=uuid4().hex,
            approvalDigest=digest(m), requestId=uuid4().hex, challengeRef=uuid4().hex, part=0, manual=m,
            targetRev=1, subjectRef="nativeSubject", delivery=dict(
                operationId=str(uuid4()), action=rule.action, epoch=1, authRev=1, executionEpoch=1,
                instanceRef="instance", targetRef="target", snapshotRef=uuid4().hex, snapshotDigest=digest(m),
                expiresAt=now+timedelta(minutes=1)))

    async def lock(session, credential, tenant, account, *args):
        f = {**facts(), "accountId": account, "assetAccountId": account}
        return tasks.Permit("team", account, "device", "instance", rule.action, 1, 1, 1, 1, 1, "target", 1,
                            "nativeSubject", now-timedelta(minutes=1), now+timedelta(minutes=5), True, f)

    async def read(session, credential, account):
        return credential == "local"

    async def perform(cmd, context):
        calls.append(cmd.delivery.operationId)
        return await lookup(cmd.delivery.operationId, context)

    async def lookup(operation, context):
        return tasks.Observation(operation, context, kind, details, native)

    db = DatabaseManager("sqlite+aiosqlite:///:memory:")
    try:
        async with db.engine.begin() as conn:
            await conn.run_sync(tasks.TaskOrder.__table__.create)
        adapter = tasks.Adapter(rule, lock, read, perform, lookup, enabled=True)
        service = tasks.TaskService(db, None, (adapter,), enabled=True)
        kind, details, native = "in_review", {"moderation": "in_review"}, "native"
        pending = await service.submit("local", order("app"))
        assert pending["proof"]["kind"] == "in_review"
        operation = pending["operationId"]
        service = tasks.TaskService(db, None, (adapter,), enabled=True)
        with pytest.raises(HTTPException, match="TASK_OCCUPIED"):
            await service.submit("local", order("other"))
        kind, details = "rejected", {"moderation": "rejected"}
        assert (await service.lookup("local", operation))["proof"]["kind"] == "rejected"
        with pytest.raises(HTTPException, match="TASK_OCCUPIED"):
            await service.submit("local", order("other"))
        service.enabled = False
        kind, details, native = "observed", result(), "other"
        with pytest.raises(HTTPException, match="PUBLICATION_CHANGED"):
            await service.lookup("local", operation)
        native = "native"
        for patch in ({"visible": False}, {"viewerPostRef": "another"}, {"moderation": "in_review"},
                      {"visibleAudienceDigest": digest("all")}, {"coverDigest": digest("other")}):
            details = {**result(), **patch}
            with pytest.raises(HTTPException, match="EVIDENCE_MISMATCH"):
                await service.lookup("local", operation)
        details = result()
        assert (await service.lookup("local", operation))["proof"]["kind"] == "observed"
        assert calls == [operation]
    finally:
        await db.close()
