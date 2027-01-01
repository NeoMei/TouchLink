"""B30: one ordinary message to the original group. No announcement or private route."""
from typing import NamedTuple

from fastapi import HTTPException

from app.services.dispatch import digest


class GroupPlan(NamedTuple):
    expected: dict
    occupancy: str
    legacy: None = None


class WechatGroupNotice:
    action = "wechat.group_notice"

    @staticmethod
    def check(manual, subject, facts):
        f = facts
        if not (
            f.get("channel") == "wechat.group" and f.get("mode") == "ordinary"
            and f.get("groupRef") == manual.groupRef and f.get("groupSubjectRef") == subject
            and f.get("verifiedGroup") is True and f.get("membershipVerified") is True
            and f.get("canSpeak") is True and f.get("visibleTo") == "whole_group"
            and f.get("assignmentRev") == manual.assignmentRev and f.get("assigned") is True
            and f.get("handoff") is False and f.get("owner") == "ai" and f.get("passivePending") is False
            and f.get("canReadOriginal") is True and f.get("attachmentCount") == 0
            and all(type(f.get(k)) is int and f[k] >= 0 and f[k] == f.get("approved", {}).get(k)
                    for k in ("membershipRev", "ownerRev", "takeoverVersion", "lastInboundSeq", "backfillRev"))
        ):
            raise HTTPException(409, "GROUP_NOT_AVAILABLE")
        return dict(channel="wechat.group", mode="ordinary", groupRef=manual.groupRef, groupCount=1,
                    visibleTo="whole_group", senderObserved=True, groupObserved=True, announcementChanged=False,
                    privateSent=False, attachmentCount=0, messageDigest=digest(manual.body))

    async def verify(self, session, hub, credential, cmd, permit, *, reserve):
        expected = self.check(cmd.manual, cmd.subjectRef, permit.facts)
        return GroupPlan(expected, digest([cmd.tenantId, cmd.accountId, "group", cmd.subjectRef]))
