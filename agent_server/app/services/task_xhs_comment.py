"""B33. Reply once, publicly, beneath the selected comment on the account's own note."""
import re
from typing import NamedTuple

from fastapi import HTTPException

from app.services.dispatch import digest


class CommentPlan(NamedTuple):
    expected: dict
    occupancy: str
    legacy: None = None


class XhsCommentReply:
    action = "xiaohongshu.comment"

    @classmethod
    def check(cls, cmd, f):
        m = cmd.manual
        parent = f.get("noteSubjectRef")
        note_rev = f.get("noteRev")
        if not (
            f.get("channel") == cls.action and f.get("accountId") == cmd.accountId
            and f.get("noteOwnerId") == cmd.accountId and f.get("ownershipVerified") is True
            and f.get("noteRef") == m.noteRef and f.get("noteAllowed") is True
            and isinstance(parent, str) and re.fullmatch(r"[a-zA-Z0-9_-]{1,128}", parent)
            and parent == f.get("approvedNoteSubjectRef") and parent == f.get("parentSubjectRef")
            and type(note_rev) is int and note_rev > 0 and type(f.get("approvedNoteRev")) is int
            and note_rev == f["approvedNoteRev"] and f.get("commentsOpen") is True
            and f.get("noteDeleted") is False and f.get("noteVisible") is True
            and f.get("subjectRef") == cmd.subjectRef and f.get("parentVerified") is True
            and f.get("commentRef") == m.commentRef == cmd.delivery.targetRef
            and f.get("allowed") is True and f.get("deleted") is False and f.get("publiclyVisible") is True
            and f.get("alreadyReplied") is False and f.get("canReply") is True
            and f.get("canVerifyPublicReply") is True
        ):
            raise HTTPException(409, "XHS_COMMENT_NOT_AVAILABLE")
        return dict(channel=cls.action, authorAccountId=cmd.accountId, noteRef=m.noteRef,
                    noteSubjectRef=parent, commentRef=m.commentRef, replyToSubjectRef=cmd.subjectRef,
                    publicReplyRef="$native", repliedUnderOriginal=True, replyDigest=digest(m.body),
                    publiclyVisible=True, externalViewerObserved=True, privateSent=False)

    async def verify(self, session, hub, credential, cmd, permit, *, reserve):
        expected = self.check(cmd, permit.facts)
        # New approvals, display aliases or target revisions cannot bypass this reservation.
        key = digest([cmd.tenantId, cmd.accountId, self.action, expected["noteSubjectRef"], cmd.subjectRef])
        return CommentPlan(expected, key)
