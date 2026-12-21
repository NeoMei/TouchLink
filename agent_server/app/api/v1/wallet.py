from __future__ import annotations

import secrets
from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Request
from pydantic import BaseModel, Field
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import settings
from app.core.auth import get_current_user, get_db_session
from app.db.models import LedgerEntry, TaskSubmission, User
from app.services.unihub_client import UniHubClient, UniHubError, sanitize_upstream_message
from app.services.wallet_ledger import claim_worker_rewards, credit_available, ensure_wallet

router = APIRouter(prefix="/api/v1/wallet", tags=["wallet-unihub"])


def _get_unihub_client(request: Request) -> UniHubClient:
    client = getattr(request.app.state, "unihub", None)
    return client if isinstance(client, UniHubClient) else UniHubClient()


@router.get("")
async def get_wallet_summary(
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    wallet = await ensure_wallet(session, user.id)
    entries_res = await session.execute(
        select(LedgerEntry)
        .where(LedgerEntry.user_id == user.id)
        .order_by(LedgerEntry.created_at.desc())
        .limit(50)
    )
    claimable_res = await session.execute(
        select(TaskSubmission)
        .where(
            TaskSubmission.worker_user_id == user.id,
            TaskSubmission.review_status == "approved",
            TaskSubmission.reward_status == "claimable",
            TaskSubmission.reward_amount_cents > 0,
        )
        .order_by(TaskSubmission.reviewed_at.desc())
    )
    await session.commit()
    return {
        "wallet": {
            "id": wallet.id,
            "currency": wallet.currency,
            "available_cents": wallet.available_cents,
            "frozen_escrow_cents": wallet.frozen_escrow_cents,
            "pending_claim_cents": wallet.pending_claim_cents,
            "total_earned_cents": wallet.total_earned_cents,
            "total_spent_cents": wallet.total_spent_cents,
            "token_credits": getattr(wallet, "token_credits", 0),
        },
        "claimable_submissions": [
            {
                "submission_id": s.id,
                "task_id": s.task_id,
                "bounty_id": s.bounty_id,
                "reward_amount_cents": s.reward_amount_cents,
                "reviewed_at": s.reviewed_at.isoformat() if s.reviewed_at else None,
            }
            for s in claimable_res.scalars().all()
        ],
        "ledger": [
            {
                "id": e.id,
                "entry_type": e.entry_type,
                "amount_cents": e.amount_cents,
                "balance_bucket": e.balance_bucket,
                "ref_type": e.ref_type,
                "ref_id": e.ref_id,
                "memo": e.memo,
                "created_at": e.created_at.isoformat() if e.created_at else None,
            }
            for e in entries_res.scalars().all()
        ],
    }


class HandoffUrlRequest(BaseModel):
    action: str = "recharge"  # recharge | checkout | issue_key
    sku_id: str = ""
    tier_id: str = ""
    redirect_uri: str = ""


@router.post("/unihub/handoff-url")
async def create_unihub_recharge_handoff(
    req: HandoffUrlRequest,
    request: Request,
    user: User = Depends(get_current_user),
):
    """Generates a Web Handoff URL redirecting the user to UniHub /console/wallet or /console/store."""
    client = _get_unihub_client(request)
    if not client.is_configured:
        raise HTTPException(
            status_code=503,
            detail="灵指充值通道暂未就绪，请联系管理员",
        )
    state = f"tl_{user.id[-8:]}_{secrets.token_urlsafe(12)}"
    try:
        url = client.build_handoff_url(
            action=req.action,
            state=state,
            redirect_uri=req.redirect_uri or settings.unihub_billing_return_url,
            sku_id=req.sku_id,
            tier_id=req.tier_id,
        )
    except UniHubError as exc:
        raise HTTPException(status_code=exc.status_code, detail=sanitize_upstream_message(exc.detail)) from exc
    return {"handoff_url": url, "state": state}


class UniHubDeviceTopupRequest(BaseModel):
    unihub_access_token: str = Field(..., min_length=8)
    provider: str = "wechat"  # wechat | alipay
    amount_cents: int = Field(..., ge=100, le=5000000)
    idempotency_key: str = ""


@router.post("/unihub/device-topup")
async def proxy_unihub_device_topup(
    req: UniHubDeviceTopupRequest,
    request: Request,
    user: User = Depends(get_current_user),
):
    """Creates a WeChat/Alipay QR top-up order via UniHub POST /api/device/topups."""
    client = _get_unihub_client(request)
    idem = req.idempotency_key.strip() or secrets.token_hex(16)
    try:
        await client.require_device_owner(req.unihub_access_token, user.unihub_user_id)
        data = await client.create_device_topup(
            device_bearer=req.unihub_access_token,
            provider=req.provider,
            amount_minor=req.amount_cents,
            idempotency_key=idem,
        )
    except UniHubError as exc:
        raise HTTPException(status_code=exc.status_code, detail=sanitize_upstream_message(exc.detail)) from exc
    return data


class UniHubSyncRequest(BaseModel):
    unihub_access_token: str = Field(..., min_length=8)
    sync_mode: str = "both"  # orders | topups | both


@router.post("/unihub/sync")
async def sync_unihub_recharge_to_wallet(
    req: UniHubSyncRequest,
    request: Request,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    """
    Verifies the user's UniHub session + store records via GET /api/device/store and
    idempotently credits paid TouchLink topups/bounty-pack orders into the TouchLink escrow wallet.
    """
    client = _get_unihub_client(request)
    try:
        uh_sess = await client.get_device_session(req.unihub_access_token)
        if not user.unihub_user_id or uh_sess.user_id != user.unihub_user_id:
            raise HTTPException(status_code=403, detail="当前登录凭证与 TouchLink 账号不匹配，请重新登录")
        store = await client.get_device_store(req.unihub_access_token)
    except UniHubError as exc:
        raise HTTPException(status_code=exc.status_code, detail=sanitize_upstream_message(exc.detail)) from exc

    synced_items: list[dict[str, Any]] = []
    synced_total_cents = 0

    if req.sync_mode in ("topups", "both"):
        for tp in store.get("topups") or []:
            if not isinstance(tp, dict):
                continue
            if str(tp.get("status") or "").lower() != "paid":
                continue
            tid = str(tp.get("id") or "").strip()
            amt = int(str(tp.get("amountMinor") or tp.get("paidMinor") or "0") or 0)
            if not tid or amt <= 0:
                continue
            raw_provider = str(tp.get("provider") or "").strip()
            provider_label = "TouchLink" if not raw_provider or "unihub" in raw_provider.lower() else raw_provider
            _, created = await credit_available(
                session,
                user_id=user.id,
                amount_cents=amt,
                idempotency_key=f"unihub_topup:{tid}",
                entry_type="unihub_sync",
                ref_type="unihub_topup",
                ref_id=tid,
                memo=f"灵指站内充值同步入账 ({provider_label})",
            )
            if created:
                synced_total_cents += amt
                synced_items.append({"kind": "topup", "ref_id": tid, "amount_cents": amt})

    if req.sync_mode in ("orders", "both"):
        prefix = settings.unihub_bounty_sku_prefix.strip().lower()
        for od in store.get("orders") or []:
            if not isinstance(od, dict):
                continue
            if str(od.get("status") or "").lower() != "fulfilled":
                continue
            oid = str(od.get("id") or "").strip()
            tier_id = str(od.get("tierId") or od.get("skuId") or "").lower()
            if prefix and tier_id and not tier_id.startswith(prefix):
                continue
            amt = int(str(od.get("paidMinor") or "0") or 0)
            if not oid or amt <= 0:
                continue
            _, created = await credit_available(
                session,
                user_id=user.id,
                amount_cents=amt,
                idempotency_key=f"unihub_order:{oid}",
                entry_type="unihub_sync",
                ref_type="unihub_order",
                ref_id=oid,
                memo=f"悬赏预算包订单同步 ({od.get('orderNo', oid)})",
            )
            if created:
                synced_total_cents += amt
                synced_items.append({"kind": "order", "ref_id": oid, "amount_cents": amt})

    wallet = await ensure_wallet(session, user.id)
    await session.commit()
    return {
        "synced_count": len(synced_items),
        "synced_total_cents": synced_total_cents,
        "synced_items": synced_items,
        "unihub_wallet": store.get("wallet"),
        "wallet": {
            "available_cents": wallet.available_cents,
            "frozen_escrow_cents": wallet.frozen_escrow_cents,
            "pending_claim_cents": wallet.pending_claim_cents,
        },
    }


class ClaimRewardsRequest(BaseModel):
    submission_ids: list[str] = Field(default_factory=list)


@router.post("/claim-rewards")
async def claim_rewards(
    req: ClaimRewardsRequest,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    claimed_count, claimed_total, wallet = await claim_worker_rewards(
        session,
        user_id=user.id,
        submission_ids=req.submission_ids or None,
    )
    await session.commit()
    return {
        "claimed_count": claimed_count,
        "claimed_total_cents": claimed_total,
        "wallet": {
            "available_cents": wallet.available_cents,
            "frozen_escrow_cents": wallet.frozen_escrow_cents,
            "pending_claim_cents": wallet.pending_claim_cents,
            "total_earned_cents": wallet.total_earned_cents,
        },
    }


class DevTopupRequest(BaseModel):
    amount_cents: int = Field(..., ge=100, le=1000000)
    memo: str = "开发环境模拟充值"


@router.post("/dev-topup")
async def dev_simulate_topup(
    req: DevTopupRequest,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    if settings.is_prod:
        raise HTTPException(status_code=403, detail="生产环境禁止模拟充值，请在灵指商城完成支付")
    wallet, _ = await credit_available(
        session,
        user_id=user.id,
        amount_cents=req.amount_cents,
        idempotency_key=f"dev_topup:{user.id}:{secrets.token_hex(8)}",
        entry_type="dev_topup",
        ref_type="dev",
        ref_id="local",
        memo=req.memo,
    )
    await session.commit()
    return {
        "ok": True,
        "wallet": {
            "available_cents": wallet.available_cents,
            "frozen_escrow_cents": wallet.frozen_escrow_cents,
            "pending_claim_cents": wallet.pending_claim_cents,
        },
    }
