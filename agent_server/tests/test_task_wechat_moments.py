from types import SimpleNamespace

from fastapi import HTTPException
import pytest

from app.services.dispatch import digest
from app.services.task_wechat_moments import WechatMoments

rule = WechatMoments()
scope = digest(["allowed", "class"])


def manual():
    return dict(audienceRef="target", audienceRev=1, body="课程动态")


def facts():
    return dict(channel="wechat.moments", publisher="app", audienceSubjectRef="nativeSubject",
                audienceRef="target", audienceRev=1, audienceDigest=scope, approvedAudienceDigest=scope,
                exactScope=True, allowed=True, canPublish=True, canReadPublication=True,
                canVerifyAudience=True, attachmentCount=0)


def result():
    return dict(channel="wechat.moments", authorAccountId="app", attachmentCount=0, bodyDigest=digest("课程动态"),
                publisherObserved=True, published=True, chatSent=False, authorizedViewerObserved=True,
                publisherPostRef="native", viewerPostRef="native", visible=True, audienceRef="target", audienceRev=1,
                exactScope=True, visibleAudienceDigest=scope, publishedAudienceDigest=scope)


@pytest.mark.parametrize("patch", [
    {"channel": "wechat.private"}, {"audienceRev": 2}, {"audienceRef": "another"},
    {"audienceSubjectRef": "other"}, {"audienceDigest": digest(["class"])}, {"publisher": "other"},
    {"allowed": False}, {"exactScope": False}, {"canReadPublication": False}, {"attachmentCount": 1},
    {"canPublish": False}, {"canVerifyAudience": False}, {"audienceDigest": "", "approvedAudienceDigest": ""},
])
def test_moments_scope(patch):
    m = SimpleNamespace(accountId="app", **manual())
    expected = rule.check(m, "nativeSubject", facts())
    assert expected == {**result(), "publisherPostRef": "$native", "viewerPostRef": "$native"}
    with pytest.raises(HTTPException):
        rule.check(m, "nativeSubject", {**facts(), **patch})
