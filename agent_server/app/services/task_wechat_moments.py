"""B31 uses publication and audience capabilities independent of chat."""
import re
from typing import NamedTuple

from fastapi import HTTPException

from app.services.dispatch import digest


class MomentsPlan(NamedTuple):
    expected: dict
    occupancy: str
    legacy: None = None


class WechatMoments:
    action = "wechat.moments"

    @staticmethod
    def check(manual, subject, facts):
        f = facts
        scope = f.get("audienceDigest")
        if not (
            f.get("channel") == "wechat.moments" and f.get("publisher") == manual.accountId
            and f.get("audienceRef") == manual.audienceRef and f.get("audienceRev") == manual.audienceRev
            and f.get("audienceSubjectRef") == subject and f.get("exactScope") is True
            and isinstance(scope, str) and re.fullmatch("[a-f0-9]{64}", scope)
            and scope == f.get("approvedAudienceDigest") and f.get("allowed") is True
            and f.get("canPublish") is True and f.get("canReadPublication") is True
            and f.get("canVerifyAudience") is True and f.get("attachmentCount") == 0
        ):
            raise HTTPException(409, "MOMENTS_SCOPE_CHANGED")
        return dict(channel="wechat.moments", authorAccountId=manual.accountId, bodyDigest=digest(manual.body),
                    attachmentCount=0, chatSent=False, published=True, publisherObserved=True, visible=True,
                    publisherPostRef="$native", viewerPostRef="$native", authorizedViewerObserved=True,
                    audienceRef=manual.audienceRef, audienceRev=manual.audienceRev, exactScope=True,
                    publishedAudienceDigest=scope, visibleAudienceDigest=scope)

    async def verify(self, session, hub, credential, cmd, permit, *, reserve):
        expected = self.check(cmd.manual, cmd.subjectRef, permit.facts)
        return MomentsPlan(expected, digest([cmd.tenantId, cmd.accountId, self.action, cmd.subjectRef]))
