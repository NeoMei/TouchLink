"""B34. A moderation result alone cannot establish publication or visibility."""
import re
from typing import NamedTuple

from fastapi import HTTPException

from app.services.dispatch import digest


class NotePlan(NamedTuple):
    expected: dict
    occupancy: str
    legacy: None = None


def _digest(value):
    return isinstance(value, str) and re.fullmatch("[a-f0-9]{64}", value) is not None


class XhsNote:
    action = "xiaohongshu.note"

    @classmethod
    def check(cls, cmd, f):
        m = cmd.manual
        audience, cover = f.get("audienceDigest"), f.get("assetDigest")
        intent = f.get("intentRef")
        if not (
            f.get("channel") == cls.action and f.get("accountId") == cmd.accountId
            and isinstance(intent, str) and re.fullmatch("[a-zA-Z0-9_-]{1,128}", intent)
            and f.get("approvedIntentRef") == intent and f.get("allowed") is True
            and f.get("canPublish") is True and f.get("canReadPublication") is True
            and f.get("canCheckModeration") is True and f.get("canVerifyAudience") is True
            and f.get("audienceSubjectRef") == cmd.subjectRef and f.get("audienceRef") == m.audienceRef
            and type(f.get("audienceRev")) is int and f["audienceRev"] == m.audienceRev
            and _digest(audience) and audience == f.get("approvedAudienceDigest") and f.get("exactScope") is True
            and f.get("coverRef") == m.coverRef and f.get("assetAccountId") == cmd.accountId
            and _digest(cover) and cover == f.get("verifiedDigest") == f.get("approvedAssetDigest")
            and f.get("canReadAsset") is True and f.get("approvedForPublication") is True
            and f.get("validImage") is True and f.get("revoked") is False
            and f.get("approvedTitleDigest") == digest(m.title) and f.get("approvedBodyDigest") == digest(m.body)
        ):
            raise HTTPException(409, "XHS_NOTE_NOT_APPROVED")
        return dict(channel=cls.action, authorAccountId=cmd.accountId, titleDigest=digest(m.title),
                    bodyDigest=digest(m.body), chatSent=False, coverRef=m.coverRef, coverDigest=cover,
                    publicationRef="$native", publicationObserved=True, moderationRef="$native",
                    moderation="approved", audienceRef=m.audienceRef, audienceRev=m.audienceRev,
                    publishedAudienceDigest=audience, visibleAudienceDigest=audience, exactScope=True,
                    viewerPostRef="$native", authorizedViewerObserved=True, visible=True)

    async def verify(self, session, hub, credential, cmd, permit, *, reserve):
        expected = self.check(cmd, permit.facts)
        # The issuer keeps this original publication intent stable across
        # account changes and new approvals. It never comes from the manual.
        key = digest([cmd.tenantId, self.action, permit.facts["intentRef"]])
        return NotePlan(expected, key)
