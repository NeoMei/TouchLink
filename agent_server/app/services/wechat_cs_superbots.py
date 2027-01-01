from __future__ import annotations

from collections import OrderedDict, deque
from datetime import datetime, timedelta, timezone
import re
import secrets
from typing import Any

from fastapi import HTTPException, Request
from sqlalchemy import delete, select, update
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.security import generate_token, hash_secret
from app.db.models import (
    Device,
    LoginInventory,
    LoginVerification,
    ServiceSubscription,
    User,
    WeChatCsChannelGrant,
    WeChatCsDeviceAuthorization,
    utcnow,
)
from app.services.wechat_cs_engine import list_user_wechat_cs_subscriptions, record_audit_log

USER_CODE_ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ"
USER_CODE_LENGTH = 8
DEVICE_AUTH_EXPIRES_IN = 300
DEVICE_AUTH_INTERVAL = 5
DEVICE_AUTH_RETENTION_HOURS = 24
GRANT_RETENTION_DAYS = 7
SUPERBOTS_TOKEN_PREFIX = "tl_sb"
SUPERBOTS_DEVICE_CODE_PREFIX = "tl_sbd"

SUPERBOTS_REQUESTED_PERMISSIONS: list[str] = [
    "查看所选微信客服实例的通道在线状态与绑定信息",
    "拉取并确认该实例的增量客户消息与通道事件游标",
    "触发该实例绑定的真机未读核对与发送客户回复",
    "操作该实例的客户人工接管静默与释放",
]

SUPERBOTS_EXCLUDED_PERMISSIONS: list[str] = [
    "不包含既有自有助手工具调用与连接密钥读取、重置权限",
    "不包含通用事件注入、工作台配置修改与消息模拟权限",
    "不包含账号登录凭证、团队密钥或平台管理权限",
    "不可访问或覆盖您的其他微信客服实例",
]

_WECHAT_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_-]{3,63}$")
_WECHAT_ID_PLACEHOLDERS = {
    "none",
    "null",
    "na",
    "n/a",
    "unknown",
    "undefined",
    "unset",
    "empty",
    "default",
}


def is_valid_wechat_id(raw: str | None) -> bool:
    val = (raw or "").strip()
    if not val or val.endswith(("_", "-")) or val.lower() in _WECHAT_ID_PLACEHOLDERS:
        return False
    return bool(_WECHAT_ID_RE.fullmatch(val))


async def _validate_superbots_device(
    session: AsyncSession,
    *,
    user: User | None,
    sub: ServiceSubscription,
) -> tuple[Device | None, str, str]:
    dev_id = (sub.bound_device_id or "").strip()
    if not dev_id:
        return None, "MISSING_BOUND_DEVICE", "请先为该客服实例绑定一台名下可用手机设备"

    dev = await session.get(Device, dev_id)
    if dev is None:
        return None, "DEVICE_NOT_FOUND", "绑定的手机设备不存在或已失效，请重新绑定名下可用手机设备"

    if user is None or user.status != "active":
        return None, "USER_INACTIVE", "当前账号状态不可用，无法授权使用绑定手机设备"

    if user.role != "admin":
        eff_tenant_id = (sub.tenant_id or user.tenant_id or "").strip()
        if dev.owner_user_id is not None:
            if dev.owner_user_id != sub.user_id:
                return None, "DEVICE_OWNERSHIP_MISMATCH", "当前账号无权管理所选手机设备，请更换为名下可用手机设备"
            if dev.tenant_id is not None and eff_tenant_id and dev.tenant_id != eff_tenant_id:
                return None, "DEVICE_OWNERSHIP_MISMATCH", "当前账号无权管理所选手机设备，请更换为当前团队可用手机设备"
        elif dev.tenant_id is not None and (not eff_tenant_id or dev.tenant_id != eff_tenant_id):
            return None, "DEVICE_OWNERSHIP_MISMATCH", "当前账号无权管理所选手机设备，请更换为名下或所属团队可用手机设备"

    return dev, "", ""


def _as_utc(dt: datetime | None) -> datetime | None:
    if dt is None:
        return None
    if dt.tzinfo is None:
        return dt.replace(tzinfo=timezone.utc)
    return dt


class SuperBotsRateLimiter:
    def __init__(self, max_keys: int = 4096) -> None:
        self._max_keys = max_keys
        self._buckets: OrderedDict[str, deque[float]] = OrderedDict()

    def check_and_hit(self, key: str, *, limit: int, window_sec: int = 60, now_ts: float | None = None) -> tuple[bool, int]:
        import time

        now = time.monotonic() if now_ts is None else now_ts
        cutoff = now - window_sec
        q = self._buckets.get(key)
        if q is None:
            q = deque()
            self._buckets[key] = q
            while len(self._buckets) > self._max_keys:
                self._buckets.popitem(last=False)
        else:
            self._buckets.move_to_end(key)

        while q and q[0] <= cutoff:
            q.popleft()

        if len(q) >= limit:
            retry_after = max(1, int(q[0] + window_sec - now) + 1)
            return False, retry_after

        q.append(now)
        return True, 0


def get_superbots_rate_limiter(request: Request) -> SuperBotsRateLimiter:
    limiter = getattr(request.app.state, "superbots_rate_limiter", None)
    if not isinstance(limiter, SuperBotsRateLimiter):
        limiter = SuperBotsRateLimiter()
        request.app.state.superbots_rate_limiter = limiter
    return limiter


def extract_client_ip(request: Request) -> str:
    xff = (request.headers.get("x-forwarded-for") or "").split(",")[0].strip()
    if xff:
        return xff[:64]
    xri = (request.headers.get("x-real-ip") or "").strip()
    if xri:
        return xri[:64]
    if request.client and request.client.host:
        return str(request.client.host)[:64]
    return "unknown"


def enforce_rate_limit(request: Request, *, scope: str, subject: str, limit: int, window_sec: int = 60) -> None:
    limiter = get_superbots_rate_limiter(request)
    allowed, retry_after = limiter.check_and_hit(f"{scope}:{subject}", limit=limit, window_sec=window_sec)
    if not allowed:
        raise HTTPException(
            status_code=429,
            detail="请求过于频繁，请稍后再试",
            headers={"Retry-After": str(retry_after)},
        )


def normalize_user_code(raw: str) -> str:
    return "".join(ch for ch in (raw or "").strip().upper() if ch.isalnum())


def is_valid_user_code(code: str) -> bool:
    return len(code) == USER_CODE_LENGTH and all(ch in USER_CODE_ALPHABET for ch in code)


def generate_user_code() -> str:
    return "".join(secrets.choice(USER_CODE_ALPHABET) for _ in range(USER_CODE_LENGTH))


async def cleanup_stale_superbots_records(session: AsyncSession, *, now: datetime | None = None) -> None:
    cur = _as_utc(now) or utcnow()
    await session.execute(
        update(WeChatCsDeviceAuthorization)
        .where(
            WeChatCsDeviceAuthorization.status.in_(("pending", "approved", "consuming")),
            WeChatCsDeviceAuthorization.expires_at <= cur,
        )
        .values(status="expired", updated_at=cur)
        .execution_options(synchronize_session=False)
    )
    auth_cutoff = cur - timedelta(hours=DEVICE_AUTH_RETENTION_HOURS)
    await session.execute(
        delete(WeChatCsDeviceAuthorization)
        .where(
            WeChatCsDeviceAuthorization.status.in_(("expired", "denied", "cancelled")),
            WeChatCsDeviceAuthorization.expires_at < auth_cutoff,
        )
        .execution_options(synchronize_session=False)
    )
    await session.execute(delete(LoginVerification).where(LoginVerification.expires_at < auth_cutoff))
    grant_cutoff = cur - timedelta(days=GRANT_RETENTION_DAYS)
    await session.execute(delete(LoginInventory).where(LoginInventory.grant_id.in_(
        select(WeChatCsChannelGrant.id).where(WeChatCsChannelGrant.revoked_at < grant_cutoff),
    )))
    await session.execute(
        delete(WeChatCsChannelGrant)
        .where(
            WeChatCsChannelGrant.revoked_at.is_not(None),
            WeChatCsChannelGrant.revoked_at < grant_cutoff,
        )
        .execution_options(synchronize_session=False)
    )


def _grant_matches_subscription(
    grant: WeChatCsChannelGrant,
    sub: ServiceSubscription,
    *,
    now: datetime | None = None,
) -> tuple[bool, str]:
    cur = _as_utc(now) or utcnow()
    if sub.service_code != "wechat_cs":
        return False, "service_code_mismatch"
    if (sub.channel_type or "device_wechat") != "device_wechat":
        return False, "channel_unsupported"
    exp = _as_utc(sub.expires_at)
    if sub.status != "active" or (exp is not None and exp <= cur):
        return False, "subscription_inactive"
    if sub.user_id != grant.user_id:
        return False, "ownership_changed"
    if sub.mode not in ("external_mcp", "hybrid") or not bool(getattr(sub, "external_reply_only", False)):
        return False, "not_external_only"
    if (sub.active_agent_session_id or "").strip():
        return False, "occupied_by_other_agent"
    if int(getattr(sub, "binding_version", 1) or 1) != int(grant.binding_version or 1):
        return False, "binding_version_changed"
    if not (sub.bound_device_id or "").strip() or sub.bound_device_id != grant.bound_device_id:
        return False, "device_changed"
    if (sub.wechat_clone_slot or "primary") not in ("primary", "clone"):
        return False, "invalid_clone_slot"
    if (
        (sub.wechat_account_name or "") != (grant.wechat_account_name or "")
        or (sub.wechat_id or "") != (grant.wechat_id or "")
        or (sub.wechat_clone_slot or "primary") != (grant.wechat_clone_slot or "primary")
    ):
        return False, "wechat_changed"
    if not is_valid_wechat_id(sub.wechat_id) or not is_valid_wechat_id(grant.wechat_id):
        return False, "wechat_id_invalid"
    return True, ""


async def reconcile_active_grant_for_sub(
    session: AsyncSession,
    sub: ServiceSubscription,
    *,
    now: datetime | None = None,
) -> WeChatCsChannelGrant | None:
    cur = _as_utc(now) or utcnow()
    grant = (
        await session.execute(
            select(WeChatCsChannelGrant)
            .where(
                WeChatCsChannelGrant.subscription_id == sub.id,
                WeChatCsChannelGrant.revoked_at.is_(None),
            )
            .limit(1)
        )
    ).scalar_one_or_none()
    if grant is None:
        return None
    ok, reason = _grant_matches_subscription(grant, sub, now=cur)
    user = await session.get(User, grant.user_id)
    if ok and (user is None or user.status != "active"):
        ok, reason = False, "user_inactive"
    if ok:
        _, dev_err_code, _ = await _validate_superbots_device(session, user=user, sub=sub)
        if dev_err_code == "DEVICE_NOT_FOUND":
            ok, reason = False, "device_missing"
        elif dev_err_code:
            ok, reason = False, "device_ownership_mismatch"
    if not ok:
        grant.revoked_at = cur
        grant.active_subscription_id = None
        grant.revoke_reason = reason
        grant.updated_at = cur
        await session.flush()
        return None
    return grant


async def invalidate_superbots_grants_for_sub(session: AsyncSession, sub: ServiceSubscription, *, reason: str = "binding_changed") -> int:
    cur = utcnow()
    grants = list(
        (
            await session.execute(
                select(WeChatCsChannelGrant).where(
                    WeChatCsChannelGrant.subscription_id == sub.id,
                    WeChatCsChannelGrant.revoked_at.is_(None),
                )
            )
        ).scalars().all()
    )
    for g in grants:
        g.revoked_at = cur
        g.active_subscription_id = None
        g.revoke_reason = reason
        g.updated_at = cur
    auth_res = await session.execute(
        update(WeChatCsDeviceAuthorization)
        .where(
            WeChatCsDeviceAuthorization.subscription_id == sub.id,
            WeChatCsDeviceAuthorization.status.in_(("approved", "consuming")),
            WeChatCsDeviceAuthorization.claimed_at.is_(None),
        )
        .values(status="expired", updated_at=cur)
        .execution_options(synchronize_session=False)
    )
    from app.services.wechat_cs_device_assignment import invalidate_device_assignments_for_sub

    await invalidate_device_assignments_for_sub(session, sub, reason=reason, now=cur)
    return len(grants) + int(auth_res.rowcount or 0)


async def has_pending_superbots_approval(session: AsyncSession, subscription_id: str, *, now: datetime | None = None) -> bool:
    cur = _as_utc(now) or utcnow()
    row = (
        await session.execute(
            select(WeChatCsDeviceAuthorization.id)
            .where(
                WeChatCsDeviceAuthorization.subscription_id == subscription_id,
                WeChatCsDeviceAuthorization.status.in_(("approved", "consuming")),
                WeChatCsDeviceAuthorization.claimed_at.is_(None),
                WeChatCsDeviceAuthorization.expires_at > cur,
            )
            .limit(1)
        )
    ).scalar_one_or_none()
    return row is not None


async def has_active_superbots_grant(session: AsyncSession, subscription_id: str) -> bool:
    sub = await session.get(ServiceSubscription, subscription_id)
    if sub is None:
        return False
    grant = await reconcile_active_grant_for_sub(session, sub)
    return grant is not None


async def evaluate_subscription_eligibility(
    session: AsyncSession,
    *,
    user: User,
    sub: ServiceSubscription,
    exclude_auth_id: str = "",
    now: datetime | None = None,
) -> dict[str, Any]:
    cur = _as_utc(now) or utcnow()
    blockers: list[dict[str, str]] = []

    if user.status != "active":
        blockers.append({"code": "USER_INACTIVE", "field": "user", "message": "当前账号状态异常，暂不可授权"})

    if sub.user_id != user.id:
        blockers.append({"code": "SUBSCRIPTION_FORBIDDEN", "field": "ownership", "message": "当前账号无权管理该微信客服实例"})

    if sub.service_code != "wechat_cs" or (sub.channel_type or "device_wechat") != "device_wechat":
        blockers.append({"code": "CHANNEL_UNSUPPORTED", "field": "channel_type", "message": "当前客服通道暂不支持授权，请切换为真机微信客服通道"})

    exp = _as_utc(sub.expires_at)
    if sub.status != "active" or (exp is not None and exp <= cur):
        blockers.append({"code": "SUBSCRIPTION_INACTIVE", "field": "status", "message": "客服订阅未启用或已到期，请先续费或恢复订阅后再授权"})

    wechat_id = (sub.wechat_id or "").strip()
    if not wechat_id:
        blockers.append({"code": "MISSING_WECHAT_ID", "field": "wechat_identity", "message": "缺少客服微信号，请先填写完整微信号（不能用微信昵称代替）"})
    elif not is_valid_wechat_id(wechat_id):
        blockers.append({"code": "INVALID_WECHAT_ID", "field": "wechat_identity", "message": "客服微信号不完整或格式无效，请填写完整的真实微信号（不能用昵称或脱敏字符代替）"})

    if (sub.wechat_clone_slot or "primary") not in ("primary", "clone"):
        blockers.append({"code": "INVALID_CLONE_SLOT", "field": "wechat_clone_slot", "message": "请选择有效的微信登录位置（主微信或微信双开分身）"})

    _, dev_err_code, dev_err_msg = await _validate_superbots_device(session, user=user, sub=sub)
    if dev_err_code:
        blockers.append({"code": dev_err_code, "field": "bound_device_id", "message": dev_err_msg})

    if sub.mode == "official_agent":
        blockers.append({"code": "NOT_EXTERNAL_ONLY", "field": "external_reply_only", "message": "当前处于官方全托管模式，请先切换为支持外部接待的模式并开启仅外部接待"})
    elif sub.mode not in ("external_mcp", "hybrid") or not bool(getattr(sub, "external_reply_only", False)):
        blockers.append({"code": "NOT_EXTERNAL_ONLY", "field": "external_reply_only", "message": "未开启仅外部接待模式，请先开启仅外部接待后再授权"})

    if (sub.active_agent_session_id or "").strip():
        agent_label = (sub.active_agent_name or "").strip() or "其他外部智能体"
        blockers.append({"code": "OCCUPIED_BY_MCP_AGENT", "field": "occupancy", "message": f"该客服实例已被「{agent_label}」占用，请先断开原有接入后再授权"})

    active_grant = await reconcile_active_grant_for_sub(session, sub, now=cur)
    if active_grant is not None:
        blockers.append({"code": "OCCUPIED_BY_SUPERBOTS", "field": "occupancy", "message": "该客服实例已授权给 SuperBots 使用中，如需重新授权请先撤销当前授权"})

    pending_stmt = select(WeChatCsDeviceAuthorization.id).where(
        WeChatCsDeviceAuthorization.subscription_id == sub.id,
        WeChatCsDeviceAuthorization.status.in_(("approved", "consuming")),
        WeChatCsDeviceAuthorization.claimed_at.is_(None),
        WeChatCsDeviceAuthorization.expires_at > cur,
    )
    if exclude_auth_id:
        pending_stmt = pending_stmt.where(WeChatCsDeviceAuthorization.id != exclude_auth_id)
    pending_other = (await session.execute(pending_stmt.limit(1))).scalar_one_or_none()
    if pending_other is not None:
        blockers.append({"code": "PENDING_APPROVAL_EXISTS", "field": "occupancy", "message": "该客服实例已有待领取的 SuperBots 授权请求，请先完成或撤销后再试"})

    return {
        "eligible": len(blockers) == 0,
        "blockers": blockers,
        "missing_fields": [b["message"] for b in blockers],
    }


async def create_device_authorization(session: AsyncSession, *, client_ip: str) -> dict[str, Any]:
    now = utcnow()
    await cleanup_stale_superbots_records(session, now=now)
    pending_count_rows = list(
        (
            await session.execute(
                select(WeChatCsDeviceAuthorization.id).where(
                    WeChatCsDeviceAuthorization.client_ip == client_ip,
                    WeChatCsDeviceAuthorization.status == "pending",
                    WeChatCsDeviceAuthorization.expires_at > now,
                )
            )
        ).scalars().all()
    )
    if len(pending_count_rows) >= 30:
        raise HTTPException(status_code=429, detail="待处理的授权请求过多，请稍后再试")

    for _ in range(10):
        device_code = generate_token(SUPERBOTS_DEVICE_CODE_PREFIX)
        user_code = generate_user_code()
        row = WeChatCsDeviceAuthorization(
            device_code_hash=hash_secret(device_code),
            user_code=user_code,
            status="pending",
            client_ip=client_ip,
            expires_at=now + timedelta(seconds=DEVICE_AUTH_EXPIRES_IN),
            created_at=now,
            updated_at=now,
        )
        session.add(row)
        try:
            await session.commit()
            return {
                "device_code": device_code,
                "user_code": user_code,
                "expires_in": DEVICE_AUTH_EXPIRES_IN,
                "interval": DEVICE_AUTH_INTERVAL,
            }
        except IntegrityError:
            await session.rollback()

    raise HTTPException(status_code=503, detail="生成授权请求失败，请重试")


async def poll_device_authorization(db, *, raw_device_code: str) -> dict[str, Any]:
    code = (raw_device_code or "").strip()
    if not code:
        raise HTTPException(status_code=400, detail="device_code is required")

    code_hash = hash_secret(code)
    now = utcnow()

    async with db.session_factory() as session:
        auth = (
            await session.execute(
                select(WeChatCsDeviceAuthorization).where(
                    WeChatCsDeviceAuthorization.device_code_hash == code_hash
                ).limit(1)
            )
        ).scalar_one_or_none()
        if auth is None:
            raise HTTPException(status_code=404, detail="授权请求不存在")

        auth_id = auth.id
        auth_status = auth.status
        auth_exp = _as_utc(auth.expires_at)
        auth_sub_id = auth.subscription_id or ""

    if auth_status in ("pending", "approved", "consuming") and auth_exp is not None and auth_exp <= now:
        async with db.session_factory() as w_session:
            await w_session.execute(
                update(WeChatCsDeviceAuthorization)
                .where(
                    WeChatCsDeviceAuthorization.id == auth_id,
                    WeChatCsDeviceAuthorization.status.in_(("pending", "approved", "consuming")),
                )
                .values(status="expired", updated_at=now)
                .execution_options(synchronize_session=False)
            )
            await w_session.commit()
        return {"status": "expired"}

    if auth_status == "pending":
        return {"status": "pending"}
    if auth_status == "denied":
        return {"status": "denied"}
    if auth_status != "approved":
        return {"status": "expired"}

    async with db.session_factory() as w_session:
        if not auth_sub_id:
            await w_session.execute(
                update(WeChatCsDeviceAuthorization)
                .where(WeChatCsDeviceAuthorization.id == auth_id, WeChatCsDeviceAuthorization.status == "approved")
                .values(status="expired", updated_at=now)
                .execution_options(synchronize_session=False)
            )
            await w_session.commit()
            return {"status": "expired"}

        locked_sub = (
            await w_session.execute(
                select(ServiceSubscription)
                .where(ServiceSubscription.id == auth_sub_id)
                .with_for_update()
            )
        ).scalar_one_or_none()

        claim_res = await w_session.execute(
            update(WeChatCsDeviceAuthorization)
            .where(
                WeChatCsDeviceAuthorization.id == auth_id,
                WeChatCsDeviceAuthorization.status == "approved",
                WeChatCsDeviceAuthorization.claimed_at.is_(None),
                WeChatCsDeviceAuthorization.expires_at > now,
            )
            .values(status="consuming", updated_at=now)
            .execution_options(synchronize_session=False)
        )
        if claim_res.rowcount != 1:
            await w_session.rollback()
            return {"status": "expired"}

        fresh_auth = await w_session.get(WeChatCsDeviceAuthorization, auth_id)
        if fresh_auth is None or not fresh_auth.user_id or locked_sub is None:
            await w_session.execute(
                update(WeChatCsDeviceAuthorization)
                .where(WeChatCsDeviceAuthorization.id == auth_id)
                .values(status="expired", updated_at=now)
                .execution_options(synchronize_session=False)
            )
            await w_session.commit()
            return {"status": "expired"}

        user = await w_session.get(User, fresh_auth.user_id)
        sub = locked_sub
        valid = False
        if user is not None and user.status == "active":
            elig = await evaluate_subscription_eligibility(
                w_session,
                user=user,
                sub=sub,
                exclude_auth_id=auth_id,
                now=now,
            )
            snapshot_ok = (
                int(getattr(sub, "binding_version", 1) or 1) == int(fresh_auth.approved_binding_version or 0)
                and (sub.bound_device_id or "") == (fresh_auth.approved_device_id or "")
                and (sub.wechat_account_name or "") == (fresh_auth.approved_wechat_account_name or "")
                and (sub.wechat_id or "") == (fresh_auth.approved_wechat_id or "")
                and (sub.wechat_clone_slot or "primary") == (fresh_auth.approved_wechat_clone_slot or "primary")
            )
            valid = bool(elig["eligible"] and snapshot_ok)

        if not valid:
            await w_session.execute(
                update(WeChatCsDeviceAuthorization)
                .where(WeChatCsDeviceAuthorization.id == auth_id)
                .values(status="expired", updated_at=now)
                .execution_options(synchronize_session=False)
            )
            await w_session.commit()
            return {"status": "expired"}

        plaintext = generate_token(SUPERBOTS_TOKEN_PREFIX)
        grant = WeChatCsChannelGrant(
            subscription_id=sub.id,
            active_subscription_id=sub.id,
            user_id=user.id,
            authorization_id=auth_id,
            provider="superbots",
            token_hash=hash_secret(plaintext),
            token_prefix=f"{plaintext[:10]}...",
            binding_version=int(getattr(sub, "binding_version", 1) or 1),
            bound_device_id=sub.bound_device_id or "",
            wechat_account_name=sub.wechat_account_name or "",
            wechat_id=sub.wechat_id or "",
            wechat_clone_slot=sub.wechat_clone_slot or "primary",
            created_at=now,
            updated_at=now,
        )
        w_session.add(grant)
        await w_session.execute(
            update(WeChatCsDeviceAuthorization)
            .where(WeChatCsDeviceAuthorization.id == auth_id)
            .values(status="consumed", claimed_at=now, updated_at=now)
            .execution_options(synchronize_session=False)
        )
        record_audit_log(
            w_session,
            sub=sub,
            actor="system",
            action_taken="superbots_consent_claimed",
            action_detail=f"SuperBots 通道授权已单次领取生效（binding_version=v{grant.binding_version}）",
            status="replied",
        )
        try:
            await w_session.commit()
            return {"status": "approved", "channel_token": plaintext}
        except IntegrityError:
            await w_session.rollback()
            async with db.session_factory() as err_session:
                await err_session.execute(
                    update(WeChatCsDeviceAuthorization)
                    .where(WeChatCsDeviceAuthorization.id == auth_id)
                    .values(status="expired", updated_at=now)
                    .execution_options(synchronize_session=False)
                )
                await err_session.commit()
            return {"status": "expired"}


async def cancel_device_authorization(session: AsyncSession, *, raw_device_code: str) -> dict[str, Any]:
    code = (raw_device_code or "").strip()
    if not code:
        raise HTTPException(status_code=400, detail="device_code is required")

    code_hash = hash_secret(code)
    now = utcnow()
    res = await session.execute(
        update(WeChatCsDeviceAuthorization)
        .where(
            WeChatCsDeviceAuthorization.device_code_hash == code_hash,
            WeChatCsDeviceAuthorization.status.in_(("pending", "approved")),
            WeChatCsDeviceAuthorization.claimed_at.is_(None),
        )
        .values(status="cancelled", updated_at=now)
        .execution_options(synchronize_session=False)
    )
    if res.rowcount == 1:
        await session.commit()
        return {"ok": True, "status": "cancelled"}

    await session.rollback()
    auth = (
        await session.execute(
            select(WeChatCsDeviceAuthorization).where(
                WeChatCsDeviceAuthorization.device_code_hash == code_hash
            ).limit(1)
        )
    ).scalar_one_or_none()
    if auth is None:
        raise HTTPException(status_code=404, detail="授权请求不存在")

    if auth.claimed_at is not None or auth.status in ("consumed", "consuming"):
        raise HTTPException(status_code=409, detail="授权已被领取，无法放弃")

    return {"ok": True, "status": auth.status}


async def get_consent_context_for_user(
    session: AsyncSession,
    *,
    user: User,
    raw_user_code: str,
    ws_hub,
) -> dict[str, Any]:
    now = utcnow()
    await cleanup_stale_superbots_records(session, now=now)
    code = normalize_user_code(raw_user_code)
    auth: WeChatCsDeviceAuthorization | None = None
    if is_valid_user_code(code):
        auth = (
            await session.execute(
                select(WeChatCsDeviceAuthorization).where(
                    WeChatCsDeviceAuthorization.user_code == code
                ).limit(1)
            )
        ).scalar_one_or_none()

    if auth is not None and auth.status in ("pending", "approved") and _as_utc(auth.expires_at) <= now:
        auth.status = "expired"
        auth.updated_at = now

    subs = await list_user_wechat_cs_subscriptions(session, user=user)
    instances: list[dict[str, Any]] = []
    for sub in subs:
        elig = await evaluate_subscription_eligibility(
            session,
            user=user,
            sub=sub,
            exclude_auth_id=auth.id if auth is not None else "",
            now=now,
        )
        dev = await session.get(Device, sub.bound_device_id) if sub.bound_device_id else None
        ws_online = bool(sub.bound_device_id and ws_hub is not None and ws_hub.is_connected(sub.bound_device_id))
        instances.append(
            {
                "id": sub.id,
                "account_label": sub.account_label or sub.wechat_account_name or "默认客服账号",
                "wechat_account_name": sub.wechat_account_name or "",
                "wechat_id": sub.wechat_id or "",
                "wechat_clone_slot": sub.wechat_clone_slot or "primary",
                "bound_device_id": sub.bound_device_id or "",
                "bound_device_model": dev.model_name if dev else "",
                "bound_device_online": ws_online,
                "mode": sub.mode,
                "external_reply_only": bool(getattr(sub, "external_reply_only", False)),
                "status": sub.status,
                "binding_version": int(getattr(sub, "binding_version", 1) or 1),
                "eligible": elig["eligible"],
                "blockers": elig["blockers"],
                "missing_fields": elig["missing_fields"],
            }
        )

    await session.commit()

    if auth is None:
        return {
            "found": False,
            "user_code": code if is_valid_user_code(code) else "",
            "status": "not_found",
            "expires_at": None,
            "expires_in": 0,
            "permissions": SUPERBOTS_REQUESTED_PERMISSIONS,
            "excluded_permissions": SUPERBOTS_EXCLUDED_PERMISSIONS,
            "instances": instances,
        }

    if auth.status != "pending" and auth.user_id not in (None, user.id):
        return {
            "found": False,
            "user_code": code,
            "status": "not_found",
            "expires_at": None,
            "expires_in": 0,
            "permissions": SUPERBOTS_REQUESTED_PERMISSIONS,
            "excluded_permissions": SUPERBOTS_EXCLUDED_PERMISSIONS,
            "instances": instances,
        }

    exp = _as_utc(auth.expires_at)
    remaining = max(0, int((exp - now).total_seconds())) if exp else 0
    return {
        "found": True,
        "user_code": auth.user_code,
        "status": auth.status,
        "expires_at": exp.isoformat() if exp else None,
        "expires_in": remaining,
        "permissions": SUPERBOTS_REQUESTED_PERMISSIONS,
        "excluded_permissions": SUPERBOTS_EXCLUDED_PERMISSIONS,
        "instances": instances,
    }


async def approve_device_authorization(
    db,
    *,
    user: User,
    raw_user_code: str,
    subscription_id: str,
) -> dict[str, Any]:
    code = normalize_user_code(raw_user_code)
    if not is_valid_user_code(code):
        raise HTTPException(status_code=400, detail="无效的授权核对码格式")

    sub_id = (subscription_id or "").strip()
    if not sub_id:
        raise HTTPException(status_code=400, detail="请选择一个有效微信客服实例")

    now = utcnow()
    async with db.session_factory() as session:
        await cleanup_stale_superbots_records(session, now=now)
        auth = (
            await session.execute(
                select(WeChatCsDeviceAuthorization).where(
                    WeChatCsDeviceAuthorization.user_code == code
                ).limit(1)
            )
        ).scalar_one_or_none()
        if auth is None:
            raise HTTPException(status_code=404, detail="授权核对码不存在或已失效")

        exp = _as_utc(auth.expires_at)
        if auth.status == "pending" and exp is not None and exp <= now:
            auth.status = "expired"
            auth.updated_at = now
            await session.commit()
            raise HTTPException(status_code=410, detail="授权核对码已过期，请在 SuperBots 重新发起授权")

        if auth.status != "pending":
            raise HTTPException(status_code=409, detail="该授权核对码已处理或已失效")

        sub = (
            await session.execute(
                select(ServiceSubscription)
                .where(ServiceSubscription.id == sub_id)
                .with_for_update()
            )
        ).scalar_one_or_none()
        if sub is None or sub.service_code != "wechat_cs":
            raise HTTPException(status_code=404, detail="所选微信客服实例不存在")
        if sub.user_id != user.id:
            raise HTTPException(status_code=403, detail="无权操作该微信客服实例")

        elig = await evaluate_subscription_eligibility(
            session,
            user=user,
            sub=sub,
            exclude_auth_id=auth.id,
            now=now,
        )
        if not elig["eligible"]:
            missing_text = "；".join(elig["missing_fields"])
            raise HTTPException(
                status_code=409,
                detail=f"无法批准授权：{missing_text}",
            )

        res = await session.execute(
            update(WeChatCsDeviceAuthorization)
            .where(
                WeChatCsDeviceAuthorization.id == auth.id,
                WeChatCsDeviceAuthorization.status == "pending",
                WeChatCsDeviceAuthorization.expires_at > now,
            )
            .values(
                status="approved",
                user_id=user.id,
                subscription_id=sub.id,
                approved_binding_version=int(getattr(sub, "binding_version", 1) or 1),
                approved_device_id=sub.bound_device_id or "",
                approved_wechat_account_name=sub.wechat_account_name or "",
                approved_wechat_id=sub.wechat_id or "",
                approved_wechat_clone_slot=sub.wechat_clone_slot or "primary",
                approved_at=now,
                updated_at=now,
            )
            .execution_options(synchronize_session=False)
        )
        if res.rowcount != 1:
            await session.rollback()
            raise HTTPException(status_code=409, detail="该授权核对码已被并发处理或已过期")

        record_audit_log(
            session,
            sub=sub,
            actor="human_operator",
            action_taken="superbots_consent_approved",
            action_detail=f"用户已确认批准 SuperBots 接入（binding_version=v{int(getattr(sub, 'binding_version', 1) or 1)}）",
            status="replied",
        )
        await session.commit()
        return {
            "ok": True,
            "status": "approved",
            "user_code": auth.user_code,
            "subscription_id": sub.id,
            "account_label": sub.account_label or sub.wechat_account_name or sub.wechat_id or "",
            "wechat_account_name": sub.wechat_account_name or "",
        }


async def deny_device_authorization(
    db,
    *,
    user: User,
    raw_user_code: str,
) -> dict[str, Any]:
    code = normalize_user_code(raw_user_code)
    if not is_valid_user_code(code):
        raise HTTPException(status_code=400, detail="无效的授权核对码格式")

    now = utcnow()
    async with db.session_factory() as session:
        auth = (
            await session.execute(
                select(WeChatCsDeviceAuthorization).where(
                    WeChatCsDeviceAuthorization.user_code == code
                ).limit(1)
            )
        ).scalar_one_or_none()
        if auth is None:
            raise HTTPException(status_code=404, detail="授权核对码不存在或已失效")

        if auth.status == "denied":
            return {"ok": True, "status": "denied", "user_code": auth.user_code}

        if auth.status != "pending":
            raise HTTPException(status_code=409, detail="该授权核对码已处理或已失效")

        exp = _as_utc(auth.expires_at)
        if exp is not None and exp <= now:
            auth.status = "expired"
            auth.updated_at = now
            await session.commit()
            raise HTTPException(status_code=410, detail="授权核对码已过期")

        res = await session.execute(
            update(WeChatCsDeviceAuthorization)
            .where(
                WeChatCsDeviceAuthorization.id == auth.id,
                WeChatCsDeviceAuthorization.status == "pending",
                WeChatCsDeviceAuthorization.expires_at > now,
            )
            .values(
                status="denied",
                user_id=user.id,
                denied_at=now,
                updated_at=now,
            )
            .execution_options(synchronize_session=False)
        )
        if res.rowcount != 1:
            await session.rollback()
            raise HTTPException(status_code=409, detail="该授权核对码已处理或已失效")
        await session.commit()
        return {"ok": True, "status": "denied", "user_code": auth.user_code}


async def get_superbots_grant_status(
    session: AsyncSession,
    *,
    user: User,
    subscription_id: str = "",
) -> dict[str, Any]:
    if subscription_id.strip():
        sub = await session.get(ServiceSubscription, subscription_id.strip())
        if sub is None or sub.service_code != "wechat_cs":
            raise HTTPException(status_code=404, detail="微信客服实例不存在")
        if sub.user_id != user.id:
            raise HTTPException(status_code=403, detail="无权访问该微信客服实例")
    else:
        subs = await list_user_wechat_cs_subscriptions(session, user=user)
        if not subs:
            return {"authorized": False, "subscription_id": "", "eligible": False, "blockers": []}
        sub = subs[0]

    now = utcnow()
    await cleanup_stale_superbots_records(session, now=now)
    grant = await reconcile_active_grant_for_sub(session, sub, now=now)
    elig = await evaluate_subscription_eligibility(session, user=user, sub=sub, now=now)
    pending_auth = (
        await session.execute(
            select(WeChatCsDeviceAuthorization).where(
                WeChatCsDeviceAuthorization.subscription_id == sub.id,
                WeChatCsDeviceAuthorization.status == "approved",
                WeChatCsDeviceAuthorization.claimed_at.is_(None),
                WeChatCsDeviceAuthorization.expires_at > now,
            ).limit(1)
        )
    ).scalar_one_or_none()
    await session.commit()

    return {
        "subscription_id": sub.id,
        "authorized": grant is not None,
        "pending_claim": pending_auth is not None,
        "grant": (
            {
                "id": grant.id,
                "provider": grant.provider,
                "token_prefix": grant.token_prefix,
                "binding_version": int(grant.binding_version or 1),
                "bound_device_id": grant.bound_device_id,
                "wechat_account_name": grant.wechat_account_name,
                "wechat_id": grant.wechat_id,
                "wechat_clone_slot": grant.wechat_clone_slot,
                "last_used_at": _as_utc(grant.last_used_at).isoformat() if grant.last_used_at else None,
                "created_at": _as_utc(grant.created_at).isoformat() if grant.created_at else None,
            }
            if grant is not None
            else None
        ),
        "eligible": elig["eligible"],
        "blockers": elig["blockers"],
        "missing_fields": elig["missing_fields"],
    }


async def revoke_superbots_grant(
    session: AsyncSession,
    *,
    user: User,
    subscription_id: str,
) -> dict[str, Any]:
    sub_id = (subscription_id or "").strip()
    if not sub_id:
        subs = await list_user_wechat_cs_subscriptions(session, user=user)
        if not subs:
            raise HTTPException(status_code=404, detail="微信客服实例不存在")
        sub_id = subs[0].id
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

    revoked_count = await invalidate_superbots_grants_for_sub(session, sub, reason="user_revoked")
    if revoked_count > 0:
        record_audit_log(
            session,
            sub=sub,
            actor="human_operator",
            action_taken="superbots_consent_revoked",
            action_detail="用户已在控制台撤销 SuperBots 微信客服通道授权",
            status="replied",
        )
    await session.commit()
    return {"ok": True, "subscription_id": sub.id, "revoked_count": revoked_count}


async def authenticate_superbots_channel_token(
    db,
    *,
    token: str,
    subscription_id: str = "",
) -> tuple[ServiceSubscription, str]:
    token_hash = hash_secret(token)
    now = utcnow()
    async with db.session_factory() as session:
        grant = (
            await session.execute(
                select(WeChatCsChannelGrant).where(
                    WeChatCsChannelGrant.token_hash == token_hash
                ).limit(1)
            )
        ).scalar_one_or_none()
        if grant is None or grant.revoked_at is not None or grant.active_subscription_id != grant.subscription_id:
            raise HTTPException(status_code=401, detail="Invalid or revoked SuperBots channel token")

        if subscription_id and subscription_id.strip() != grant.subscription_id:
            raise HTTPException(status_code=403, detail="Token does not match requested subscription_id")

        sub = await session.get(ServiceSubscription, grant.subscription_id)
        if sub is None:
            grant.revoked_at = now
            grant.active_subscription_id = None
            grant.revoke_reason = "subscription_missing"
            grant.updated_at = now
            await session.commit()
            raise HTTPException(status_code=401, detail="SuperBots channel authorization is invalid")

        ok, reason = _grant_matches_subscription(grant, sub, now=now)
        user = await session.get(User, grant.user_id)
        if ok and (user is None or user.status != "active"):
            ok, reason = False, "user_inactive"
        if ok:
            _, dev_err_code, _ = await _validate_superbots_device(session, user=user, sub=sub)
            if dev_err_code == "DEVICE_NOT_FOUND":
                ok, reason = False, "device_missing"
            elif dev_err_code:
                ok, reason = False, "device_ownership_mismatch"

        if not ok:
            grant.revoked_at = now
            grant.active_subscription_id = None
            grant.revoke_reason = reason
            grant.updated_at = now
            await session.commit()
            raise HTTPException(status_code=403, detail=f"SuperBots channel token invalidated: {reason}")

        grant.last_used_at = now
        grant.updated_at = now
        await session.commit()
        return sub, "external_agent"
