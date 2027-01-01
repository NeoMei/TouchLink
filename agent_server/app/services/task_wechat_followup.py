"""B26. Only a primary WeChat friend with current contact permission can be used."""
from sqlalchemy import select

from app.core.security import hash_secret
from app.db.models import DispatchReceipt, WeChatCsOutboundMessage, utcnow
from app.services.dispatch import ClaimedPart, Delivery, authorize, digest, eligible
from app.services.task_actions import Permit, Plan, TaskCommand, initial, ref, require
from app.services.wechat_cs_channel import dispatch_held


def permission(cmd: TaskCommand, permit: Permit):
    m, f, d = cmd.manual, permit.facts, cmd.delivery
    require(d.action == "wechat.followup" and f.get("instance") == "primary"
            and f.get("channel") == "wechat.private" and f.get("verifiedFriend") is True
            and f.get("optedOut") is False and f.get("handoff") is False and f.get("owner") == "ai"
            and f.get("assigned") is True and f.get("canSend") is True and f.get("canReadOriginal") is True
            and f.get("conversationId") == m.conversationId and f.get("assignmentRev") == m.assignmentRev
            and f.get("consentRef") == m.consentRef and f.get("consentAccountId") == cmd.accountId
            and f.get("consentTargetRef") == d.targetRef and f.get("contactAllowed") is True
            and f.get("consentUntil") and f["consentUntil"] >= d.expiresAt,
            "CONTACT_NOT_PERMITTED")
    # B09 targets are NOT TL event subject refs. Never compare display names.
    require(ref(f.get("legacyAccountId")) and ref(f.get("subscriptionId"))
            and d.targetRef == "target_" + digest([cmd.tenantId, cmd.accountId, f["legacyAccountId"],
                                                   str(d.epoch), f.get("customerRef")]), "ORIGINAL_REQUIRED")


class WechatFollowup:
    action = "wechat.followup"

    async def verify(self, session, hub, credential, cmd, permit, *, reserve):
        permission(cmd, permit)
        m, f, d = cmd.manual, permit.facts, cmd.delivery
        scope = await authorize(session, credential)
        # Only the B04 *read/lock* predicate is reused. Neither dispatch.execute
        # nor the ordinary reply route may consume this action.
        try:
            check = ClaimedPart(
                delivery=Delivery(**d.model_dump(exclude={"action", "targetRef"}),
                                  action="wechat.direct", targetRef=cmd.subjectRef),
                tenantId=cmd.tenantId, accountId=cmd.accountId, subscriptionId=f["subscriptionId"],
                deviceId=cmd.deviceId, challengeRef=cmd.challengeRef, requestId=cmd.requestId,
                sendId=cmd.sendId, part=0, partCount=1, customerRef=f["customerRef"],
                bindingVersion=f["bindingVersion"], takeoverVersion=f["takeoverVersion"],
                lastInboundSeq=f["lastInboundSeq"], text=m.body,
            )
        except (KeyError, ValueError):
            require(False, "INVALID_ORIGINAL")
        _, customer, _ = await eligible(session, hub, scope, check)
        sub = scope.sub
        key = hash_secret("followup:" + d.operationId)
        held = select(WeChatCsOutboundMessage.id).where(
            WeChatCsOutboundMessage.subscription_id == sub.id,
            WeChatCsOutboundMessage.customer_id == customer.id,
            WeChatCsOutboundMessage.status.in_(("queued", "accepted", "unknown")),
        )
        if not reserve:
            previous = await session.get(DispatchReceipt, key, with_for_update=True)
            require(previous and not previous.conflict and previous.grant_id == scope.grant.id
                    and previous.context_hash == cmd.context() and previous.proof["kind"] == "unknown"
                    and previous.device_hash == hash_secret(scope.dev.id + ":" + scope.dev.token_hash))
            held = held.where(WeChatCsOutboundMessage.id != previous.outbound_id)
            require(await session.scalar(select(WeChatCsOutboundMessage.id).where(
                WeChatCsOutboundMessage.id == previous.outbound_id,
                WeChatCsOutboundMessage.status == "unknown", WeChatCsOutboundMessage.customer_id == customer.id,
            ).with_for_update()))
        require(not await session.scalar(held.limit(1))
                and not await dispatch_held(session, sub.id, customer.id, other_than=d.operationId),
                "UNVERIFIED_SEND_PENDING")
        if reserve:
            outbound = WeChatCsOutboundMessage(
                subscription_id=sub.id, user_id=sub.user_id, client_request_id=cmd.requestId,
                customer_id=customer.id, customer_name="", device_id=scope.dev.id,
                expected_binding_version=check.bindingVersion, expected_takeover_version=check.takeoverVersion,
                expected_last_inbound_seq=check.lastInboundSeq, actor="external_agent", status="unknown",
                delivery_confidence="unknown", verification_json={"dispatch": key},
            )
            session.add(outbound)
            await session.flush()
            session.add(DispatchReceipt(
                id=key, operation_id=d.operationId, part=0, subscription_id=sub.id, grant_id=scope.grant.id,
                outbound_id=outbound.id, send_id=cmd.sendId, challenge_hash=hash_secret(cmd.challengeRef),
                context_hash=cmd.context(), batch_hash=cmd.context(), execution_epoch=d.executionEpoch,
                device_hash=hash_secret(scope.dev.id + ":" + scope.dev.token_hash), proof=initial(cmd)["proof"],
            ))
        expected = dict(channel="wechat.private", instance="primary", conversationId=m.conversationId,
                        senderObserved=True, recipientObserved=True, group=False, messageDigest=digest(m.body))
        return Plan(expected, digest([cmd.tenantId, cmd.accountId, "thread", cmd.subjectRef]), key)


async def settle_legacy(session, row, result):
    part = await session.get(DispatchReceipt, row.legacy, with_for_update=True)
    require(part and part.context_hash == row.context and not part.conflict and part.proof["kind"] == "unknown")
    outbound = await session.get(WeChatCsOutboundMessage, part.outbound_id, with_for_update=True)
    require(outbound and outbound.status == "unknown")
    part.native_ref = result.native
    part.proof = row.receipt["proof"]
    observed = result.kind == "observed"
    outbound.status = "ui_displayed" if observed else "failed"
    outbound.delivery_confidence = "ui_verified" if observed else "failed"
    outbound.completed_at = outbound.updated_at = utcnow()
