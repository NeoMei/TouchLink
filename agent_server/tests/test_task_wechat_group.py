from types import SimpleNamespace

from fastapi import HTTPException
import pytest

from app.services.dispatch import digest
from app.services.task_wechat_group import WechatGroupNotice

rule = WechatGroupNotice()


def manual():
    return dict(groupRef="target", assignmentRev=2, body="九点集合")


def facts():
    v = dict(membershipRev=1, ownerRev=2, takeoverVersion=0, lastInboundSeq=8, backfillRev=1)
    return dict(channel="wechat.group", mode="ordinary", groupRef="target", groupSubjectRef="nativeSubject",
                verifiedGroup=True, membershipVerified=True, canSpeak=True, visibleTo="whole_group", assigned=True,
                assignmentRev=2, owner="ai", handoff=False, passivePending=False, canReadOriginal=True,
                attachmentCount=0, approved=v, **v)


def result():
    return dict(groupRef="target", mode="ordinary", channel="wechat.group", visibleTo="whole_group",
                senderObserved=True, groupObserved=True, groupCount=1, announcementChanged=False,
                privateSent=False, attachmentCount=0, messageDigest=digest("九点集合"))


@pytest.mark.parametrize("change", [
    {"groupSubjectRef": "other"}, {"channel": "wechat.private"}, {"membershipVerified": False},
    {"membershipRev": 2}, {"canSpeak": False}, {"mode": "announcement"}, {"lastInboundSeq": 9},
    {"owner": "human"}, {"takeoverVersion": 1}, {"handoff": True}, {"attachmentCount": 1},
    {"visibleTo": "some"}, {"assignmentRev": 3}, {"passivePending": True}, {"backfillRev": 2},
])
def test_group_authority_and_evidence(change):
    msg = SimpleNamespace(**manual())
    assert rule.check(msg, "nativeSubject", facts()) == result()
    with pytest.raises(HTTPException):
        rule.check(msg, "nativeSubject", {**facts(), **change})


@pytest.mark.parametrize("n", [199, 200, 239, 240])
def test_shared_task_utf16(n):
    schema = pytest.importorskip("app.services.task_actions")
    m = {**manual(), "body": "字" * (n-2) + "😀"}
    fields = dict(action=rule.action, accountId="app", epoch=1, authRev=1, agentRev=1, grantRev=1, **m)
    if n == 240:
        with pytest.raises(ValueError):
            schema.Manual(**fields)
    else:
        assert schema.Manual(**fields).body == m["body"]


async def test_verify_original_before_reservation_and_commit():
    cmd = SimpleNamespace(tenantId="team", accountId="app", subjectRef="nativeSubject",
                          manual=SimpleNamespace(accountId="app", **manual()))
    permit = SimpleNamespace(facts=facts())
    plan = await rule.verify(None, None, None, cmd, permit, reserve=True)
    assert plan.expected == result()
    assert plan.occupancy == digest(["team", "app", "group", "nativeSubject"])
    assert plan.legacy is None
    assert plan == await rule.verify(None, None, None, cmd, permit, reserve=False)
    permit.facts.update(handoff=True)
    with pytest.raises(HTTPException):
        await rule.verify(None, None, None, cmd, permit, reserve=False)
