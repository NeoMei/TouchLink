from __future__ import annotations

import difflib
import hashlib
import json
import re
from datetime import datetime, timezone
from typing import Any

from fastapi import HTTPException
from sqlalchemy import select, update
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.security import constant_time_equals
from app.db.models import (
    Device,
    ServiceSubscription,
    User,
    WeChatCsChannelGrant,
    WeChatCsCustomer,
    WeChatCsManagedDeviceAssignment,
    WeChatCsInboundEvent,
    WeChatCsOperatorCommand,
    WeChatCsOutboundMessage,
    WeChatCsRelaySession,
    resolve_device_type,
    utcnow,
)
from app.services.wechat_cs_engine import list_user_wechat_cs_subscriptions, record_audit_log
from app.services.wechat_cs_superbots import is_valid_wechat_id, reconcile_active_grant_for_sub

MANAGED_PROFILE_CAPABILITY = "wechat_managed_profile_v1"
SHARED_POOL_NAMES = {"shared", "public", "shared_pool"}
SYNC_NOTICE_TEXT = "只把当前客服微信的资料同步给绑定手机，不共享个人账号或登录凭据。"


def _as_utc(dt: datetime | None) -> datetime | None:
    if dt is None:
        return None
    if dt.tzinfo is None:
        return dt.replace(tzinfo=timezone.utc)
    return dt


def _validate_assignment_device(
    *,
    user: User | None,
    sub: ServiceSubscription,
    dev: Device | None,
) -> tuple[str, str]:
    if user is None or user.status != "active":
        return "USER_INACTIVE", "当前账号状态不可用，无法同步受管手机配置"
    if sub.user_id != user.id:
        return "SUBSCRIPTION_FORBIDDEN", "当前账号无权操作该微信客服实例"
    if dev is None:
        return "DEVICE_NOT_FOUND", "绑定的手机设备不存在或已失效，请重新绑定本人名下受管手机"

    pool_l = (dev.pool_name or "").strip().lower()
    if resolve_device_type(dev) != "phone" or pool_l == "clean_hw":
        return "ESP32_NOT_SUPPORTED", "仅支持受管 Android 手机，不支持 ESP32 硬件节点"

    dev_owner = (dev.owner_user_id or "").strip()
    if not dev_owner or pool_l in SHARED_POOL_NAMES:
        return "SHARED_DEVICE_NOT_SUPPORTED", "不支持共享设备或未确认归属的公共池设备，请更换为本人名下专属手机"

    if dev_owner != sub.user_id or dev_owner != user.id:
        return "DEVICE_OWNERSHIP_MISMATCH", "所选手机设备的归属人与当前服务所有者不一致，无法同步配置"

    eff_tenant = (sub.tenant_id or user.tenant_id or "").strip()
    dev_tenant = (dev.tenant_id or "").strip()
    if dev_tenant and dev_tenant != eff_tenant:
        return "DEVICE_TENANT_MISMATCH", "手机设备所属团队与当前账号不一致，无法确认归属"

    caps = (
        {str(c).strip() for c in dev.capabilities if str(c).strip()}
        if isinstance(dev.capabilities, (list, tuple, set))
        else set()
    )
    if MANAGED_PROFILE_CAPABILITY not in caps:
        return (
            "DEVICE_CAPABILITY_UNSUPPORTED",
            "当前手机端未声明主微信同步能力，请先更新手机端 App 并重新接入后再启用",
        )

    return "", ""


async def evaluate_device_assignment_eligibility(
    session: AsyncSession,
    *,
    user: User,
    sub: ServiceSubscription,
    now: datetime | None = None,
) -> dict[str, Any]:
    cur = _as_utc(now) or utcnow()
    blockers: list[dict[str, str]] = []

    if user.status != "active":
        blockers.append({"code": "USER_INACTIVE", "field": "user", "message": "当前账号状态异常，暂不可操作"})

    if sub.user_id != user.id:
        blockers.append({"code": "SUBSCRIPTION_FORBIDDEN", "field": "ownership", "message": "当前账号无权管理该微信客服实例"})

    if sub.service_code != "wechat_cs" or (sub.channel_type or "device_wechat") != "device_wechat":
        blockers.append({"code": "CHANNEL_UNSUPPORTED", "field": "channel", "message": "当前客服通道暂不支持同步到受管手机"})

    exp = _as_utc(sub.expires_at)
    if sub.status != "active" or (exp is not None and exp <= cur):
        blockers.append({"code": "SUBSCRIPTION_INACTIVE", "field": "status", "message": "客服订阅未启用或已到期，请先恢复订阅后再同步"})

    if sub.mode not in ("external_mcp", "hybrid") or not bool(getattr(sub, "external_reply_only", False)):
        blockers.append({"code": "NOT_EXTERNAL_ONLY", "field": "mode", "message": "请先切换为外部接待并开启仅外部决策模式"})

    if (sub.active_agent_session_id or "").strip():
        blockers.append({"code": "OCCUPIED_BY_MCP_AGENT", "field": "occupancy", "message": "当前客服实例已被其他外部智能体占用，请先断开后再操作"})

    if (sub.wechat_clone_slot or "primary") != "primary":
        blockers.append({"code": "PRIMARY_SLOT_REQUIRED", "field": "slot", "message": "仅支持下发本机主微信客服配置，不支持微信双开分身槽位"})

    if not is_valid_wechat_id(sub.wechat_id):
        blockers.append({"code": "INVALID_WECHAT_ID", "field": "wechat", "message": "缺少完整有效的客服微信号，请先补全真实微信号"})

    dev_id = (sub.bound_device_id or "").strip()
    dev: Device | None = None
    if not dev_id:
        blockers.append({"code": "MISSING_BOUND_DEVICE", "field": "device", "message": "请先为该客服实例绑定一台本人名下的受管手机"})
    else:
        dev = await session.get(Device, dev_id, populate_existing=True)
        dev_err_code, dev_err_msg = _validate_assignment_device(user=user, sub=sub, dev=dev)
        if dev_err_code:
            blockers.append({"code": dev_err_code, "field": "device", "message": dev_err_msg})

    if dev_id:
        other_primary_rows = list(
            (
                await session.execute(
                    select(ServiceSubscription).where(
                        ServiceSubscription.service_code == "wechat_cs",
                        ServiceSubscription.status == "active",
                        ServiceSubscription.bound_device_id == dev_id,
                        ServiceSubscription.wechat_clone_slot == "primary",
                        ServiceSubscription.id != sub.id,
                    )
                )
            ).scalars().all()
        )
        active_other_primary = [
            s
            for s in other_primary_rows
            if _as_utc(s.expires_at) is None or _as_utc(s.expires_at) > cur
        ]
        if active_other_primary:
            blockers.append(
                {
                    "code": "PRIMARY_ACCOUNT_NOT_UNIQUE",
                    "field": "slot",
                    "message": "该手机的主微信槽位存在多个有效客服实例，仅支持唯一有效主号时同步",
                }
            )

        other_assignment = (
            await session.execute(
                select(WeChatCsManagedDeviceAssignment.id)
                .where(
                    WeChatCsManagedDeviceAssignment.active_device_id == dev_id,
                    WeChatCsManagedDeviceAssignment.subscription_id != sub.id,
                )
                .limit(1)
            )
        ).scalar_one_or_none()
        if other_assignment is not None:
            blockers.append(
                {
                    "code": "DEVICE_ASSIGNMENT_CONFLICT",
                    "field": "device",
                    "message": "该手机当前已启用其他客服实例的主号同步，请先停止原有同步",
                }
            )

    grant = await reconcile_active_grant_for_sub(session, sub, now=cur)
    if grant is None:
        blockers.append(
            {
                "code": "SUPERBOTS_GRANT_REQUIRED",
                "field": "grant",
                "message": "当前实例尚未完成有效的 SuperBots 授权接入，请先完成授权后再同步到手机",
            }
        )
    else:
        grant_ok = (
            grant.provider == "superbots"
            and grant.user_id == sub.user_id
            and grant.bound_device_id == dev_id
            and int(grant.binding_version or 1) == int(getattr(sub, "binding_version", 1) or 1)
            and (grant.wechat_clone_slot or "primary") == "primary"
            and (grant.wechat_id or "") == (sub.wechat_id or "")
            and (grant.wechat_account_name or "") == (sub.wechat_account_name or "")
        )
        if not grant_ok:
            blockers.append(
                {
                    "code": "GRANT_BINDING_MISMATCH",
                    "field": "grant",
                    "message": "SuperBots 授权信息与当前手机号槽位或绑定版本不一致，请重新授权",
                }
            )

    return {
        "eligible": len(blockers) == 0,
        "blockers": blockers,
        "missing_fields": [b["message"] for b in blockers],
        "active_grant": grant,
        "device": dev,
    }


async def invalidate_device_assignments_for_sub(
    session: AsyncSession,
    sub: ServiceSubscription,
    *,
    reason: str = "binding_changed",
    now: datetime | None = None,
) -> int:
    cur = _as_utc(now) or utcnow()
    res = await session.execute(
        update(WeChatCsManagedDeviceAssignment)
        .where(
            WeChatCsManagedDeviceAssignment.subscription_id == sub.id,
            WeChatCsManagedDeviceAssignment.enabled.is_(True),
        )
        .values(
            enabled=False,
            active_device_id=None,
            disabled_reason=reason[:64],
            disabled_at=cur,
            updated_at=cur,
        )
        .execution_options(synchronize_session=False)
    )
    return int(res.rowcount or 0)


async def reconcile_assignment_for_sub(
    session: AsyncSession,
    *,
    sub: ServiceSubscription,
    user: User | None = None,
    now: datetime | None = None,
) -> WeChatCsManagedDeviceAssignment | None:
    cur = _as_utc(now) or utcnow()
    row = (
        await session.execute(
            select(WeChatCsManagedDeviceAssignment)
            .where(WeChatCsManagedDeviceAssignment.subscription_id == sub.id)
            .limit(1)
        )
    ).scalar_one_or_none()
    if row is None or not row.enabled:
        return row

    eff_user = user or await session.get(User, row.user_id)
    reason = ""
    if eff_user is None or eff_user.status != "active":
        reason = "user_inactive"
    elif row.user_id != sub.user_id:
        reason = "ownership_changed"
    elif not row.device_id or row.device_id != (sub.bound_device_id or "").strip():
        reason = "device_changed"
    elif int(row.binding_version or 0) != int(getattr(sub, "binding_version", 1) or 1):
        reason = "binding_version_changed"
    elif row.wechat_clone_slot != "primary" or (sub.wechat_clone_slot or "primary") != "primary":
        reason = "slot_mismatch"
    elif (row.wechat_id or "") != (sub.wechat_id or "") or (row.wechat_account_name or "") != (sub.wechat_account_name or ""):
        reason = "wechat_changed"
    else:
        elig = await evaluate_device_assignment_eligibility(session, user=eff_user, sub=sub, now=cur)
        active_grant: WeChatCsChannelGrant | None = elig["active_grant"]
        if not elig["eligible"]:
            reason = elig["blockers"][0]["code"].lower()
        elif active_grant is None or active_grant.id != row.grant_id:
            reason = "grant_changed"

    if reason:
        row.enabled = False
        row.active_device_id = None
        row.disabled_reason = reason[:64]
        row.disabled_at = cur
        row.updated_at = cur
        await session.flush()

    return row


def _serialize_assignment_status(
    *,
    sub: ServiceSubscription,
    row: WeChatCsManagedDeviceAssignment | None,
    elig: dict[str, Any],
) -> dict[str, Any]:
    is_enabled = bool(row is not None and row.enabled)
    return {
        "subscription_id": sub.id,
        "enabled": is_enabled,
        "eligible": bool(elig["eligible"]),
        "blockers": elig["blockers"],
        "missing_fields": elig["missing_fields"],
        "sync_notice": SYNC_NOTICE_TEXT,
        "assignment": (
            {
                "id": row.id,
                "enabled": bool(row.enabled),
                "device_id": row.device_id,
                "grant_id": row.grant_id,
                "binding_version": int(row.binding_version or 1),
                "wechat_clone_slot": row.wechat_clone_slot,
                "wechat_id": row.wechat_id,
                "wechat_account_name": row.wechat_account_name,
                "confirmed_primary_only": bool(row.confirmed_primary_only),
                "disabled_reason": row.disabled_reason or "",
                "enabled_at": _as_utc(row.enabled_at).isoformat() if row.enabled_at else None,
                "disabled_at": _as_utc(row.disabled_at).isoformat() if row.disabled_at else None,
                "updated_at": _as_utc(row.updated_at).isoformat() if row.updated_at else None,
            }
            if row is not None
            else None
        ),
    }


async def get_managed_device_assignment_status(
    session: AsyncSession,
    *,
    user: User,
    subscription_id: str = "",
) -> dict[str, Any]:
    sub_id = (subscription_id or "").strip()
    if sub_id:
        sub = await session.get(ServiceSubscription, sub_id)
        if sub is None or sub.service_code != "wechat_cs":
            raise HTTPException(status_code=404, detail="微信客服实例不存在")
        if sub.user_id != user.id:
            raise HTTPException(status_code=403, detail="无权访问该微信客服实例")
    else:
        subs = await list_user_wechat_cs_subscriptions(session, user=user)
        if not subs:
            return {
                "subscription_id": "",
                "enabled": False,
                "eligible": False,
                "blockers": [],
                "missing_fields": [],
                "sync_notice": SYNC_NOTICE_TEXT,
                "assignment": None,
            }
        sub = subs[0]

    now = utcnow()
    row = await reconcile_assignment_for_sub(session, sub=sub, user=user, now=now)
    elig = await evaluate_device_assignment_eligibility(session, user=user, sub=sub, now=now)
    await session.commit()
    return _serialize_assignment_status(sub=sub, row=row, elig=elig)


async def enable_managed_device_assignment(
    db,
    *,
    user: User,
    subscription_id: str,
    confirm_primary_only: bool,
) -> dict[str, Any]:
    if not confirm_primary_only:
        raise HTTPException(status_code=400, detail="请先确认仅下发本机主微信客服配置且不包含登录态或密钥")

    sub_id = (subscription_id or "").strip()
    if not sub_id:
        raise HTTPException(status_code=400, detail="请指定有效的微信客服实例")

    now = utcnow()
    async with db.session_factory() as session:
        sub = (
            await session.execute(
                select(ServiceSubscription)
                .where(ServiceSubscription.id == sub_id)
                .with_for_update()
            )
        ).scalar_one_or_none()
        if sub is None or sub.service_code != "wechat_cs":
            raise HTTPException(status_code=404, detail="微信客服实例不存在")
        if sub.user_id != user.id:
            raise HTTPException(status_code=403, detail="仅服务所有者本人可授权同步到受管手机")

        await reconcile_assignment_for_sub(session, sub=sub, user=user, now=now)
        elig = await evaluate_device_assignment_eligibility(session, user=user, sub=sub, now=now)
        if not elig["eligible"]:
            missing_text = "；".join(elig["missing_fields"])
            raise HTTPException(status_code=409, detail=f"当前不满足同步条件：{missing_text}")

        grant: WeChatCsChannelGrant = elig["active_grant"]
        ver = int(getattr(sub, "binding_version", 1) or 1)
        dev_id = (sub.bound_device_id or "").strip()

        row = (
            await session.execute(
                select(WeChatCsManagedDeviceAssignment)
                .where(WeChatCsManagedDeviceAssignment.subscription_id == sub.id)
                .with_for_update()
            )
        ).scalar_one_or_none()
        if row is None:
            row = WeChatCsManagedDeviceAssignment(
                subscription_id=sub.id,
                user_id=user.id,
                grant_id=grant.id,
                device_id=dev_id,
                active_device_id=dev_id,
                binding_version=ver,
                wechat_clone_slot="primary",
                wechat_id=sub.wechat_id or "",
                wechat_account_name=sub.wechat_account_name or "",
                enabled=True,
                confirmed_primary_only=True,
                disabled_reason="",
                enabled_at=now,
                disabled_at=None,
                created_at=now,
                updated_at=now,
            )
            session.add(row)
        else:
            row.user_id = user.id
            row.grant_id = grant.id
            row.device_id = dev_id
            row.active_device_id = dev_id
            row.binding_version = ver
            row.wechat_clone_slot = "primary"
            row.wechat_id = sub.wechat_id or ""
            row.wechat_account_name = sub.wechat_account_name or ""
            row.enabled = True
            row.confirmed_primary_only = True
            row.disabled_reason = ""
            row.enabled_at = now
            row.disabled_at = None
            row.updated_at = now

        record_audit_log(
            session,
            sub=sub,
            actor="human_operator",
            action_taken="managed_device_sync_enabled",
            action_detail=f"已允许向受管手机 {dev_id} 同步主微信资料",
            status="replied",
        )
        try:
            await session.commit()
        except IntegrityError as exc:
            await session.rollback()
            raise HTTPException(status_code=409, detail="该受管手机已被其他有效主微信客服实例同步占用") from exc

        return _serialize_assignment_status(sub=sub, row=row, elig=elig)


async def disable_managed_device_assignment(
    db,
    *,
    user: User,
    subscription_id: str,
) -> dict[str, Any]:
    sub_id = (subscription_id or "").strip()
    if not sub_id:
        raise HTTPException(status_code=400, detail="请指定有效的微信客服实例")

    now = utcnow()
    async with db.session_factory() as session:
        sub = (
            await session.execute(
                select(ServiceSubscription)
                .where(ServiceSubscription.id == sub_id)
                .with_for_update()
            )
        ).scalar_one_or_none()
        if sub is None or sub.service_code != "wechat_cs":
            raise HTTPException(status_code=404, detail="微信客服实例不存在")
        if sub.user_id != user.id:
            raise HTTPException(status_code=403, detail="无权操作该微信客服实例")

        row = (
            await session.execute(
                select(WeChatCsManagedDeviceAssignment)
                .where(WeChatCsManagedDeviceAssignment.subscription_id == sub.id)
                .with_for_update()
            )
        ).scalar_one_or_none()
        was_enabled = bool(row is not None and row.enabled)
        if row is not None and row.enabled:
            row.enabled = False
            row.active_device_id = None
            row.disabled_reason = "admin_disabled"
            row.disabled_at = now
            row.updated_at = now

        if was_enabled:
            record_audit_log(
                session,
                sub=sub,
                actor="human_operator",
                action_taken="managed_device_sync_disabled",
                action_detail=f"已停止向受管手机 {sub.bound_device_id or '未绑定'} 同步主微信资料",
                status="replied",
            )
        elig = await evaluate_device_assignment_eligibility(session, user=user, sub=sub, now=now)
        await session.commit()
        return _serialize_assignment_status(sub=sub, row=row, elig=elig)


_OCR_PUNCTUATION = str.maketrans("，？！", ",?!")
_SYNTHETIC_RICH_MEDIA_SUMMARY_RE = re.compile(
    r"^客户发来消息：\[(视频号|视频|图片|动画表情|语音|音乐|链接|小程序|文件|位置|聊天记录|名片|直播)\]"
)
_CHANNELS_CREATOR_RE = re.compile(r"^客户发来消息：\[视频号\]\s*(.{2,40}?)的视频$")
_MAX_MEDIA_SEQ_PROOFS = 4
_MAX_MEDIA_BURST_ITEMS = 6
_MEDIA_BURST_GAP_SEC = 5.0


def _is_synthetic_rich_media_summary(text: str) -> bool:
    return bool(_SYNTHETIC_RICH_MEDIA_SUMMARY_RE.match((text or "").strip()))


def _channels_matched_creator(summary: str, tail_line: str) -> str | None:
    m = _CHANNELS_CREATOR_RE.match((summary or "").strip())
    if not m:
        return None
    creator = m.group(1).strip()
    c_canon = _canonical_media_text(creator)
    t_canon = _canonical_media_text(tail_line)
    if len(c_canon) < 3 or len(t_canon) > 32:
        return None
    if c_canon == t_canon:
        return creator
    if abs(len(t_canon) - len(c_canon)) > 4:
        return None
    if difflib.SequenceMatcher(None, t_canon, c_canon).ratio() >= 0.65:
        return creator
    return None


def _channels_footer_creator(summary: str, tail_line: str) -> str | None:
    creator = _channels_matched_creator(summary, tail_line)
    if not creator:
        return None
    if _canonical_media_text(creator) == _canonical_media_text(tail_line):
        return None
    return creator


_MEDIA_CANONICAL_PUNCT = str.maketrans("，。！？：；（）【】、～〜", ",.!?:;()[],~~")


def _canonical_media_text(text: str) -> str:
    cleaned = (text or "").replace("\n", "").replace("\r", "").replace("\t", "").replace(" ", "")
    return cleaned.translate(_MEDIA_CANONICAL_PUNCT)


def _sequence_digest(texts: list[str]) -> str:
    joined = "".join(hashlib.sha256(_canonical_media_text(t).encode()).hexdigest() for t in texts)
    return hashlib.sha256(joined.encode()).hexdigest()


def _channels_edges_digest(head_text: str, count: int, creator_text: str) -> str:
    head_dig = hashlib.sha256(_canonical_media_text(head_text).encode()).hexdigest()
    foot_dig = hashlib.sha256(_canonical_media_text(creator_text).encode()).hexdigest()
    return hashlib.sha256(f"{head_dig}:{count}:{foot_dig}".encode()).hexdigest()


def _ocr_line_variant_match(a: str, b: str) -> bool:
    if a == b or len(a) < 8 or len(b) < 8 or abs(len(a) - len(b)) > 3:
        return False
    return difflib.SequenceMatcher(None, a, b).ratio() >= 0.85


def _matches_notification(summary: str, text: str) -> bool:
    # Do not fold digits, whitespace, case, or other compatibility characters.
    return bool(summary) and (
        summary == text or (
            any(c.isalnum() for c in text)
            and summary.translate(_OCR_PUNCTUATION) == text.translate(_OCR_PUNCTUATION)
        )
    )


async def _within_notification_window(
    session: AsyncSession, hint: WeChatCsInboundEvent, live: WeChatCsInboundEvent,
) -> bool:
    start, end = _as_utc(hint.created_at), _as_utc(live.created_at)
    if not start or not end or not 0 <= (end - start).total_seconds() <= 300:
        return False
    if (end - start).total_seconds() <= 90:
        return True

    # Allow one complete same-device reconnect, with a fresh post-resync read.
    # Query all transitions for this subscription so mixed bindings fail closed.
    ev = WeChatCsInboundEvent
    required = ("device_offline", "device_online", "resync_required")
    rows = (await session.scalars(
        select(ev).where(
            ev.subscription_id == live.subscription_id, ev.seq > hint.seq, ev.seq < live.seq,
            ev.event_type.in_(required),
        ).order_by(ev.seq).limit(4)
    )).all()
    if tuple(row.event_type for row in rows) != required:
        return False
    previous = start
    for row in rows:
        stamp = _as_utc(row.created_at)
        if (row.user_id != live.user_id or row.device_id != live.device_id
                or row.binding_version != live.binding_version or row.wechat_clone_slot != live.wechat_clone_slot
                or row.channel_type != live.channel_type or not stamp or not previous <= stamp <= end):
            return False
        previous = stamp
    return (end - previous).total_seconds() <= 90


async def _confirmed_inbound_sequences(session: AsyncSession, sub: ServiceSubscription,
                                       customer_ids: list[str]) -> dict[str, str]:
    """Bind a verified terminal sequence or matched notification and LIVE pair to the current round."""
    from sqlalchemy import func
    cust, ev = WeChatCsCustomer, WeChatCsInboundEvent
    ranked = select(
        ev.id, func.row_number().over(partition_by=ev.customer_id, order_by=ev.seq.desc()).label("pos")
    ).where(
        ev.subscription_id == sub.id,
        ev.event_type.in_(("notification_hint", "unread_detected", "inbound_message")),
    ).subquery()
    records = await session.execute(
        select(cust, ev, ranked.c.pos).join_from(cust, ev, ev.customer_id == cust.id).join(ranked, ranked.c.id == ev.id)
        .where(
            ranked.c.pos <= 3, cust.subscription_id == sub.id, cust.user_id == sub.user_id,
            cust.stable_contact_verified.is_(True), cust.stable_contact_binding_version == sub.binding_version,
            cust.is_group.is_(False), cust.human_takeover.is_(False), cust.stable_contact_id.in_(customer_ids),
            cust.last_inbound_at.is_not(None), cust.last_message_at == cust.last_inbound_at,
        ).order_by(ev.seq.asc())
    )
    groups: dict[str, list[WeChatCsInboundEvent]] = {}
    result = {}
    for customer, event, pos in records:
        sid = customer.stable_contact_id
        group = groups.setdefault(sid, [])
        group.append(event)
        if (event.seq != customer.last_inbound_seq or event.content_text != customer.last_incoming_text
                or pos != 1):
            continue

        def verified_text(row: WeChatCsInboundEvent) -> bool:
            meta = row.meta_json or {}
            return bool(
                row.event_type == "inbound_message" and row.direction == "inbound" and row.msg_type == "text"
                and row.user_id == sub.user_id and row.customer_id == customer.id and not row.is_group
                and row.device_id == sub.bound_device_id and row.wechat_clone_slot == sub.wechat_clone_slot == "primary"
                and row.channel_type == "device_wechat" and row.binding_version == sub.binding_version
                and not row.needs_read_confirm and row.content_text.strip() and isinstance(meta, dict)
                and meta.get("role") == "customer" and meta.get("stable_contact_id") == sid
                and meta.get("stable_contact_id_verified") is True
                and meta.get("takeover_version") == customer.takeover_version
                and meta.get("source_proof") == "media_projection_verified_live_chat"
                and not meta.get("history_backfill") and not meta.get("is_history")
            )

        # The hint is only corroboration. The verified device LIVE event, not the
        # notification or text inside an older media card, establishes identity.
        if len(group) >= 2 and verified_text(event):
            hint = group[-2]
            info = hint.meta_json or {}
            if (
                hint.event_type == "notification_hint" and hint.needs_read_confirm and not hint.is_group
                and hint.channel_type == "device_wechat" and hint.direction == "inbound"
                and hint.device_id == event.device_id and hint.wechat_clone_slot == event.wechat_clone_slot
                and hint.binding_version == event.binding_version and hint.user_id == event.user_id
                and hint.customer_id == event.customer_id and _matches_notification(hint.raw_summary, event.content_text)
                and isinstance(info, dict) and info.get("source_proof") == "notification_listener_user_handle"
                and all(m.get("real_device") is True and type(m.get("android_user_id")) is int
                        and m["android_user_id"] == 0 for m in (info, event.meta_json))
                and 4 <= len(event.content_text.strip()) <= 160 and not hint.raw_summary.startswith("[")
                and await _within_notification_window(session, hint, event)
            ):
                result["live:" + sid] = hashlib.sha256(event.content_text.strip().encode()).hexdigest()
        texts = [row.content_text.strip() for row in group if verified_text(row)]
        if len(texts) == 3 and len(set(texts)) == 3:
            joined = "".join(hashlib.sha256(t.encode()).hexdigest() for t in texts)
            result["inbound:" + sid] = hashlib.sha256(joined.encode()).hexdigest()
        ev_meta = event.meta_json or {}
        if (
            verified_text(event)
            and _is_synthetic_rich_media_summary(event.content_text)
            and ev_meta.get("real_device") is True
            and type(ev_meta.get("android_user_id")) is int
            and ev_meta["android_user_id"] == 0
        ):
            sent = WeChatCsOutboundMessage
            last_reply = await session.scalar(
                select(sent)
                .where(
                    sent.subscription_id == sub.id,
                    sent.user_id == sub.user_id,
                    sent.customer_id == customer.id,
                    sent.device_id == sub.bound_device_id,
                    sent.wechat_clone_slot == "primary",
                    sent.channel_type == "device_wechat",
                    sent.expected_binding_version == sub.binding_version,
                    sent.expected_takeover_version == customer.takeover_version,
                    sent.status == "ui_displayed",
                    sent.delivery_confidence == "ui_verified",
                    sent.completed_at.is_not(None),
                    sent.completed_at < customer.last_inbound_at,
                )
                .order_by(sent.completed_at.desc())
                .limit(1)
            )
            unresolved_pre_reply_hint = None
            if last_reply is not None and last_reply.completed_at is not None:
                unresolved_pre_reply_hint = await session.scalar(
                    select(ev.id)
                    .where(
                        ev.subscription_id == sub.id,
                        ev.customer_id == customer.id,
                        ev.event_type.in_(("notification_hint", "unread_detected")),
                        ev.seq > int(last_reply.expected_last_inbound_seq or 0),
                        ev.created_at <= last_reply.completed_at,
                    )
                    .limit(1)
                )
            recent_q = (
                select(ev)
                .where(
                    ev.subscription_id == sub.id,
                    ev.customer_id == customer.id,
                    ev.event_type.in_(("notification_hint", "unread_detected", "inbound_message")),
                    ev.seq <= event.seq,
                )
                .order_by(ev.seq.desc())
                .limit(24)
            )
            if last_reply is not None and last_reply.completed_at is not None:
                recent_q = recent_q.where(ev.created_at > last_reply.completed_at)
            recent_rows = [] if unresolved_pre_reply_hint is not None else (await session.scalars(recent_q)).all()
            stripped_media = event.content_text.strip().removeprefix("客户发来消息：")
            card_rows_desc: list[WeChatCsInboundEvent] = []
            accounted_texts: list[str] = [stripped_media]
            blocked_by_unconfirmed = False
            for row in recent_rows:
                if row.seq == event.seq:
                    continue
                if row.event_type == "unread_detected":
                    blocked_by_unconfirmed = True
                    break
                if row.event_type == "notification_hint":
                    info = row.meta_json or {}
                    hint_summary = (row.raw_summary or "").strip()
                    hint_verified_source = (
                        row.needs_read_confirm
                        and not row.is_group
                        and row.device_id == event.device_id
                        and row.wechat_clone_slot == "primary"
                        and row.binding_version == sub.binding_version
                        and isinstance(info, dict)
                        and info.get("source_proof") == "notification_listener_user_handle"
                        and info.get("real_device") is True
                        and type(info.get("android_user_id")) is int
                        and info["android_user_id"] == 0
                    )
                    hint_accounted = hint_verified_source and bool(hint_summary) and (
                        hint_summary == stripped_media
                        or any(_matches_notification(hint_summary, seen) for seen in accounted_texts)
                    )
                    if not hint_accounted:
                        blocked_by_unconfirmed = True
                        break
                    continue
                if row.event_type == "inbound_message":
                    rmeta = row.meta_json or {}
                    if not (
                        verified_text(row)
                        and rmeta.get("real_device") is True
                        and type(rmeta.get("android_user_id")) is int
                        and rmeta["android_user_id"] == 0
                    ):
                        blocked_by_unconfirmed = True
                        break
                    txt = row.content_text.strip()
                    if _is_synthetic_rich_media_summary(txt):
                        accounted_texts.append(txt.removeprefix("客户发来消息："))
                        continue
                    accounted_texts.append(txt)
                    card_rows_desc.append(row)
            if not blocked_by_unconfirmed and card_rows_desc:
                card_rows_asc = list(reversed(card_rows_desc))
                bursts: list[list[str]] = []
                prev_ts: datetime | None = None
                for row in card_rows_asc:
                    txt = row.content_text.strip()
                    cur_ts = _as_utc(row.created_at)
                    if (
                        bursts
                        and prev_ts is not None
                        and cur_ts is not None
                        and 0.0 <= (cur_ts - prev_ts).total_seconds() <= _MEDIA_BURST_GAP_SEC
                        and len(bursts[-1]) < _MAX_MEDIA_BURST_ITEMS
                    ):
                        bursts[-1].append(txt)
                    else:
                        bursts.append([txt])
                    prev_ts = cur_ts
                current_seq = list(bursts[0])
                candidate_seqs: list[list[str]] = [list(current_seq)]
                appended_bursts = 1
                for burst in bursts[1:]:
                    if len(burst) == 1 and len(current_seq) >= 2:
                        match_indices = [
                            i for i, existing in enumerate(current_seq)
                            if _ocr_line_variant_match(existing, burst[0])
                        ]
                        if len(match_indices) == 1:
                            replaced = list(current_seq)
                            replaced[match_indices[0]] = burst[0]
                            candidate_seqs = [replaced, list(current_seq)]
                            current_seq = replaced
                            continue
                    if len(current_seq) + len(burst) > _MAX_MEDIA_BURST_ITEMS:
                        candidate_seqs = []
                        break
                    appended_bursts += 1
                    current_seq.extend(burst)
                    candidate_seqs = [seq + list(burst) for seq in candidate_seqs]
                expanded_seqs: list[list[str]] = []
                channels_edge_digests: list[str] = []
                for seq_texts in candidate_seqs:
                    if not seq_texts or len(seq_texts) > _MAX_MEDIA_BURST_ITEMS:
                        continue
                    expanded_seqs.append(seq_texts)
                    if len(seq_texts) >= 2:
                        creator = _channels_footer_creator(event.content_text, seq_texts[-1])
                        if creator:
                            expanded_seqs.append(seq_texts[:-1] + [creator])
                        edge_creator = creator or _channels_matched_creator(event.content_text, seq_texts[-1])
                        if edge_creator and appended_bursts == 1 and len(seq_texts) >= 3 and _canonical_media_text(seq_texts[0]):
                            edge_dig = _channels_edges_digest(seq_texts[0], len(seq_texts), edge_creator)
                            if edge_dig not in channels_edge_digests and len(channels_edge_digests) < 2:
                                channels_edge_digests.append(edge_dig)
                seq_digests: list[str] = []
                for seq_texts in expanded_seqs:
                    dig = _sequence_digest(seq_texts)
                    if dig not in seq_digests:
                        seq_digests.append(dig)
                    if len(seq_digests) >= _MAX_MEDIA_SEQ_PROOFS:
                        break
                if seq_digests and last_reply is not None and _canonical_media_text(last_reply.reply_text):
                    result["media_summary:" + sid] = hashlib.sha256(event.content_text.strip().encode()).hexdigest()
                    for idx, dig in enumerate(seq_digests):
                        result[f"media_seq:{sid}:{idx}"] = dig
                    for idx, dig in enumerate(channels_edge_digests):
                        result[f"media_channels_edges:{sid}:{idx}"] = dig
                    result["media_self:" + sid] = hashlib.sha256(
                        _canonical_media_text(last_reply.reply_text).encode()
                    ).hexdigest()
    return result


async def reconcile_tail_proofs(session: AsyncSession, sub: ServiceSubscription) -> dict[str, str]:
    """Bind terminal observations to the current device. Never return command text."""
    if not sub.needs_unread_reconcile:
        return {}
    contacts = extract_authoritative_permanent_contacts(
        sub, device_id=sub.bound_device_id, binding_version=sub.binding_version, verified_wechat_id=sub.wechat_id,
    )
    if not contacts:
        return {}
    proofs: dict[str, str] = {}
    customer_ids = [c["stable_contact_id"] for c in contacts if c["live_role"] == "customer"]
    if customer_ids:
        proofs.update(await _confirmed_inbound_sequences(session, sub, customer_ids))
        customer, sent = WeChatCsCustomer, WeChatCsOutboundMessage
        ev = WeChatCsInboundEvent
        # A notification may arrive before the live message advances last_inbound_seq.
        # Invalidate the proof (and therefore the round) even for equal timestamps.
        newer_inbox = select(ev.id).where(
            ev.subscription_id == customer.subscription_id, ev.customer_id == customer.id,
            ev.event_type.in_(("notification_hint", "unread_detected", "inbound_message")),
            ev.created_at >= sent.completed_at,
        ).correlate(customer, sent).exists()
        rows = await session.execute(
            select(customer.stable_contact_id, sent.reply_text)
            .join_from(customer, sent, sent.customer_id == customer.id)
            .where(
                customer.subscription_id == sub.id, customer.user_id == sub.user_id,
                customer.stable_contact_verified.is_(True), customer.is_group.is_(False),
                customer.stable_contact_binding_version == sub.binding_version,
                customer.stable_contact_id.in_(customer_ids),
                sent.subscription_id == sub.id, sent.user_id == sub.user_id,
                sent.device_id == sub.bound_device_id, sent.wechat_clone_slot == "primary",
                sent.channel_type == "device_wechat", sent.expected_binding_version == sub.binding_version,
                sent.expected_takeover_version == customer.takeover_version,
                sent.expected_last_inbound_seq == customer.last_inbound_seq,
                sent.status == "ui_displayed", sent.delivery_confidence == "ui_verified",
                sent.completed_at == customer.last_message_at, sent.reply_text == customer.last_reply_text,
                customer.human_takeover.is_(False), ~newer_inbox,
            )
        )
        for sid, text in rows:
            if text and text.strip():
                proofs[sid] = hashlib.sha256(text.strip().encode()).hexdigest()

    operator = next((c["stable_contact_id"] for c in contacts if c["live_role"] == "operator"), None)
    if not operator:
        return proofs
    relay_version = sub.channel_config_json["operator_relay"].get("relay_binding_version")
    if type(relay_version) is not int or relay_version <= 0:
        return proofs
    cmd, relay = WeChatCsOperatorCommand, WeChatCsRelaySession
    # Never fall back to an older release after a newer command, takeover or pending session.
    recent = (await session.scalars(
        select(cmd).where(cmd.subscription_id == sub.id).order_by(cmd.created_at.desc()).limit(2)
    )).all()
    if not recent or (len(recent) > 1 and recent[0].created_at == recent[1].created_at):
        return proofs
    last = recent[0]
    if not (last.command_kind == "release" and last.status == "executed" and last.sender_wechat_id == operator
            and last.binding_version == sub.binding_version and last.relay_binding_version == relay_version
            and last.device_id == sub.bound_device_id and last.clone_slot == "primary"
            and last.user_id == sub.user_id and last.identity_confidence == "verified_device"):
        return proofs
    digest = last.source_msg_id.removeprefix("op_")
    if not (last.source_msg_id == f"op_{digest}" and len(digest) == 64
            and all(ch in "0123456789abcdef" for ch in digest)
            and last.dedupe_key == f"liveop:{sub.id}:op:{digest}"):
        return proofs
    latest = await session.scalar(
        select(relay).where(relay.subscription_id == sub.id).order_by(relay.round_seq.desc()).limit(1)
    )
    if (latest and latest.user_id == sub.user_id and latest.customer_id == last.customer_id
            and latest.handle_code == last.handle_code and latest.binding_version == sub.binding_version
            and latest.relay_binding_version == relay_version and latest.identity_confidence == "verified_device"
            and latest.status == "released" and latest.closed_at is not None
            and not await session.scalar(select(relay.id).where(
                relay.subscription_id == sub.id, relay.status.in_(("pending_takeover", "active_takeover")),
            ).limit(1))):
        proofs[operator] = digest
    return proofs


def compute_reconcile_epoch(sub: ServiceSubscription, proofs: dict[str, str] | None = None) -> str:
    bv = int(getattr(sub, "binding_version", 1) or 1)
    recon = _as_utc(getattr(sub, "last_device_reconnect_at", None))
    discon = _as_utc(getattr(sub, "last_device_disconnect_at", None))
    if recon is not None and (discon is None or recon >= discon):
        stamp = f"r:{recon.isoformat()}"
    elif discon is not None:
        stamp = f"d:{discon.isoformat()}"
    else:
        stamp = "init"
    cfg = getattr(sub, "channel_config_json", None)
    cfg = cfg if isinstance(cfg, dict) else {}
    # A receipt rotation or a change to the manager also invalidates partial visits.
    scope = [getattr(sub, "reconcile_generation", ""), cfg.get("permanent_verifications"), cfg.get("operator_relay")]
    if proofs:
        scope.append(proofs)
    digest = hashlib.sha256(json.dumps(scope, sort_keys=True, default=str).encode()).hexdigest()[:32]
    return f"v{bv}:{stamp}:{digest}"


def extract_authoritative_permanent_contacts(
    sub: ServiceSubscription,
    *,
    device_id: str,
    binding_version: int,
    verified_wechat_id: str,
) -> list[dict[str, str]]:
    raw_cfg = sub.channel_config_json if isinstance(sub.channel_config_json, dict) else {}
    perm_ver = raw_cfg.get("permanent_verifications")
    if not (
        isinstance(perm_ver, dict)
        and type(perm_ver.get("binding_version")) is int
        and perm_ver["binding_version"] == binding_version
        and perm_ver.get("wechat_clone_slot", "primary") == "primary"
        and str(perm_ver.get("device_id") or "").strip() == (device_id or "").strip()
        and str(perm_ver.get("verified_wechat_id") or "").strip() == (verified_wechat_id or "").strip()
    ):
        return []
    raw_contacts = perm_ver.get("contacts")
    if not isinstance(raw_contacts, dict) or not raw_contacts:
        return []
    verified_list: list[dict[str, str]] = []
    relay = raw_cfg.get("operator_relay") or {}
    if not isinstance(relay, dict):
        return []
    seen = set()
    for key, item in raw_contacts.items():
        if not isinstance(item, dict) or not all(isinstance(item.get(k), str) for k in (
            "contact_verification_id", "stable_contact_id", "contact_display_name", "live_role"
        )):
            return []
        ctv_id = str(item.get("contact_verification_id") or "").strip()
        sid = str(item.get("stable_contact_id") or "").strip()
        dname = str(item.get("contact_display_name") or "").strip()
        lrole = str(item.get("live_role") or "").strip()
        if not ctv_id or not sid or not dname or sid in seen or key != f"{lrole}:{sid}":
            return []
        if lrole == "operator" and not (
            relay.get("enabled") is True and relay.get("binding_state") == "bound"
            and relay.get("stable_contact_id_verified") is True and relay.get("operator_wechat_id") == sid
        ):
            return []
        if lrole not in ("customer", "operator"):
            return []
        seen.add(sid)
        verified_list.append(
            {
                "contact_verification_id": ctv_id,
                "stable_contact_id": sid,
                "contact_display_name": dname,
                "live_role": lrole,
                "source_proof": str(item.get("source_proof") or "media_projection_contact_profile").strip(),
                "dedupe_key": str(item.get("dedupe_key") or "").strip(),
            }
        )
    if relay.get("enabled") and relay.get("binding_state") == "bound" and not any(
        c["live_role"] == "operator" and c["stable_contact_id"] == relay.get("operator_wechat_id")
        for c in verified_list
    ):
        return []
    return verified_list


async def resolve_device_managed_profile(
    session: AsyncSession,
    *,
    device_id: str,
    expected_token_hash: str | None = None,
    now: datetime | None = None,
) -> dict[str, Any]:
    cur = _as_utc(now) or utcnow()
    dev_id = (device_id or "").strip()
    if not dev_id:
        return {"enabled": False}

    row = (
        await session.execute(
            select(WeChatCsManagedDeviceAssignment)
            .where(
                WeChatCsManagedDeviceAssignment.active_device_id == dev_id,
                WeChatCsManagedDeviceAssignment.enabled.is_(True),
            )
            .limit(1)
        )
    ).scalar_one_or_none()
    if row is None:
        return {"enabled": False}

    dev = await session.get(Device, dev_id)
    sub = await session.get(ServiceSubscription, row.subscription_id)
    if dev is None or sub is None:
        row.enabled = False
        row.active_device_id = None
        row.disabled_reason = "device_or_subscription_missing"
        row.disabled_at = cur
        row.updated_at = cur
        await session.flush()
        return {"enabled": False}

    if expected_token_hash is not None and not constant_time_equals(dev.token_hash, expected_token_hash):
        return {"enabled": False}

    row = await reconcile_assignment_for_sub(session, sub=sub, now=cur)
    if row is None or not row.enabled:
        return {"enabled": False}

    cust_rows = (
        await session.execute(
            select(WeChatCsCustomer).where(
                WeChatCsCustomer.subscription_id == sub.id,
                WeChatCsCustomer.is_group.is_(False),
                WeChatCsCustomer.stable_contact_verified.is_(True),
                WeChatCsCustomer.stable_contact_binding_version == sub.binding_version,
            )
        )
    ).scalars().all()
    known_tails: dict[str, str] = {}
    tail_digests: dict[str, str] = {}
    for c in cust_rows:
        sid = (c.stable_contact_id or "").strip()
        if not sid:
            continue
        in_txt = (c.last_incoming_text or "").strip()
        out_txt = (c.last_reply_text or "").strip()
        in_at = _as_utc(getattr(c, "last_inbound_at", None))
        msg_at = _as_utc(getattr(c, "last_message_at", None))
        if out_txt and msg_at is not None and (in_at is None or msg_at > in_at):
            tail = out_txt
        else:
            tail = in_txt or out_txt
        if tail:
            known_tails[sid] = tail[:160]
            # Keep the bounded preview for navigation, verify the complete tail on device.
            tail_digests[sid] = hashlib.sha256(tail.encode("utf-8")).hexdigest()

    bv = int(getattr(sub, "binding_version", 1) or 1)
    proofs = await reconcile_tail_proofs(session, sub)
    result: dict[str, Any] = {
        "enabled": True,
        "device_id": dev.id,
        "subscription_id": sub.id,
        "binding_version": bv,
        "wechat_clone_slot": "primary",
        "wechat_id": sub.wechat_id,
        "wechat_account_name": sub.wechat_account_name or "",
        "needs_unread_reconcile": bool(getattr(sub, "needs_unread_reconcile", False)),
        "reconcile_epoch": compute_reconcile_epoch(sub, proofs),
    }
    if proofs:
        result["reconcile_tail_proofs"] = proofs
    if known_tails:
        result["known_contact_tails"] = known_tails
        result["known_contact_tail_digests"] = tail_digests
    verified_list = extract_authoritative_permanent_contacts(
        sub,
        device_id=dev.id,
        binding_version=bv,
        verified_wechat_id=sub.wechat_id or "",
    )
    if verified_list:
        result["permanent_verified_contacts"] = verified_list
    return result
