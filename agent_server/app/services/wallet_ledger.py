from __future__ import annotations

from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.db.models import LedgerEntry, TaskSubmission, Wallet, utcnow


class InsufficientFundsError(ValueError):
    pass


async def ensure_wallet(session: AsyncSession, user_id: str) -> Wallet:
    res = await session.execute(select(Wallet).where(Wallet.user_id == user_id))
    wallet = res.scalar_one_or_none()
    if wallet is None:
        wallet = Wallet(user_id=user_id, currency="CNY")
        session.add(wallet)
        await session.flush()
    return wallet


async def _find_ledger(session: AsyncSession, idempotency_key: str) -> LedgerEntry | None:
    res = await session.execute(select(LedgerEntry).where(LedgerEntry.idempotency_key == idempotency_key))
    return res.scalar_one_or_none()


async def credit_available(
    session: AsyncSession,
    *,
    user_id: str,
    amount_cents: int,
    idempotency_key: str,
    entry_type: str,
    ref_type: str = "",
    ref_id: str = "",
    memo: str = "",
) -> tuple[Wallet, bool]:
    """Idempotently credits user available balance (e.g., from UniHub topup/order sync or dev topup)."""
    if amount_cents <= 0:
        raise ValueError("amount_cents must be positive")
    wallet = await ensure_wallet(session, user_id)
    if await _find_ledger(session, idempotency_key) is not None:
        return wallet, False

    wallet.available_cents += amount_cents
    wallet.updated_at = utcnow()
    session.add(
        LedgerEntry(
            idempotency_key=idempotency_key,
            wallet_id=wallet.id,
            user_id=user_id,
            entry_type=entry_type,
            amount_cents=amount_cents,
            balance_bucket="available",
            ref_type=ref_type,
            ref_id=ref_id,
            memo=memo,
        )
    )
    await session.flush()
    return wallet, True


async def freeze_bounty_escrow(
    session: AsyncSession,
    *,
    publisher_user_id: str,
    bounty_id: str,
    amount_cents: int,
    memo: str = "",
) -> Wallet:
    """Moves funds from publisher available_cents -> frozen_escrow_cents atomically."""
    if amount_cents <= 0:
        return await ensure_wallet(session, publisher_user_id)
    wallet = await ensure_wallet(session, publisher_user_id)
    key_out = f"escrow_freeze_out:{bounty_id}"
    if await _find_ledger(session, key_out) is not None:
        return wallet
    if wallet.available_cents < amount_cents:
        raise InsufficientFundsError(
            f"可用余额不足：需要 ¥{amount_cents / 100:.2f}，当前可用 ¥{wallet.available_cents / 100:.2f}"
        )

    now = utcnow()
    wallet.available_cents -= amount_cents
    wallet.frozen_escrow_cents += amount_cents
    wallet.total_spent_cents += amount_cents
    wallet.updated_at = now
    session.add_all(
        [
            LedgerEntry(
                idempotency_key=key_out,
                wallet_id=wallet.id,
                user_id=publisher_user_id,
                entry_type="escrow_freeze",
                amount_cents=-amount_cents,
                balance_bucket="available",
                ref_type="bounty",
                ref_id=bounty_id,
                memo=memo or f"发布悬赏冻结托管金 {bounty_id}",
            ),
            LedgerEntry(
                idempotency_key=f"escrow_freeze_in:{bounty_id}",
                wallet_id=wallet.id,
                user_id=publisher_user_id,
                entry_type="escrow_freeze",
                amount_cents=amount_cents,
                balance_bucket="frozen_escrow",
                ref_type="bounty",
                ref_id=bounty_id,
                memo=memo or f"悬赏托管入账 {bounty_id}",
            ),
        ]
    )
    await session.flush()
    return wallet


async def release_bounty_reward(
    session: AsyncSession,
    *,
    publisher_user_id: str | None,
    worker_user_id: str,
    submission_id: str,
    bounty_id: str,
    worker_reward_cents: int,
    royalty_user_id: str | None = None,
    royalty_cents: int = 0,
    fee_cents: int = 0,
) -> int:
    """
    Releases escrowed bounty funds upon approval:
      publisher.frozen_escrow -> worker.pending_claim (+ optional blueprint creator royalty + platform fee)
    Idempotent on submission_id.
    """
    total_release = max(0, worker_reward_cents) + max(0, royalty_cents) + max(0, fee_cents)
    if total_release == 0:
        return 0
    key_grant = f"reward_grant:{submission_id}"
    if await _find_ledger(session, key_grant) is not None:
        return worker_reward_cents

    now = utcnow()
    if publisher_user_id:
        pub_wallet = await ensure_wallet(session, publisher_user_id)
        deduct = min(pub_wallet.frozen_escrow_cents, total_release)
        pub_wallet.frozen_escrow_cents -= deduct
        pub_wallet.updated_at = now
        session.add(
            LedgerEntry(
                idempotency_key=f"escrow_release:{submission_id}",
                wallet_id=pub_wallet.id,
                user_id=publisher_user_id,
                entry_type="reward_grant",
                amount_cents=-deduct,
                balance_bucket="frozen_escrow",
                ref_type="submission",
                ref_id=submission_id,
                memo=f"悬赏单 {bounty_id} 验收放款",
            )
        )

    worker_wallet = await ensure_wallet(session, worker_user_id)
    worker_wallet.pending_claim_cents += worker_reward_cents
    worker_wallet.updated_at = now
    session.add(
        LedgerEntry(
            idempotency_key=key_grant,
            wallet_id=worker_wallet.id,
            user_id=worker_user_id,
            entry_type="reward_grant",
            amount_cents=worker_reward_cents,
            balance_bucket="pending_claim",
            ref_type="submission",
            ref_id=submission_id,
            memo=f"任务验收通过待领奖励金（悬赏 {bounty_id}）",
        )
    )

    if royalty_user_id and royalty_cents > 0:
        creator_wallet = await ensure_wallet(session, royalty_user_id)
        creator_wallet.available_cents += royalty_cents
        creator_wallet.total_earned_cents += royalty_cents
        creator_wallet.updated_at = now
        session.add(
            LedgerEntry(
                idempotency_key=f"royalty_earn:{submission_id}",
                wallet_id=creator_wallet.id,
                user_id=royalty_user_id,
                entry_type="royalty_earn",
                amount_cents=royalty_cents,
                balance_bucket="available",
                ref_type="submission",
                ref_id=submission_id,
                memo=f"蓝图模板分成收益（悬赏 {bounty_id}）",
            )
        )

    await session.flush()
    return worker_reward_cents


async def claim_worker_rewards(
    session: AsyncSession,
    *,
    user_id: str,
    submission_ids: list[str] | None = None,
) -> tuple[int, int, Wallet]:
    """
    Moves approved claimable rewards from worker.pending_claim_cents -> worker.available_cents.
    Returns (claimed_count, claimed_total_cents, wallet).
    """
    q = select(TaskSubmission).where(
        TaskSubmission.worker_user_id == user_id,
        TaskSubmission.review_status == "approved",
        TaskSubmission.reward_status == "claimable",
        TaskSubmission.reward_amount_cents > 0,
    )
    if submission_ids:
        q = q.where(TaskSubmission.id.in_(submission_ids))
    subs = list((await session.execute(q)).scalars().all())
    wallet = await ensure_wallet(session, user_id)
    if not subs:
        return 0, 0, wallet

    now = utcnow()
    claimed_count = 0
    claimed_total = 0
    for sub in subs:
        key_in = f"reward_claim_in:{sub.id}"
        if await _find_ledger(session, key_in) is not None:
            sub.reward_status = "claimed"
            sub.reward_claimed_at = sub.reward_claimed_at or now
            continue
        amt = sub.reward_amount_cents
        deduct_pending = min(wallet.pending_claim_cents, amt)
        wallet.pending_claim_cents -= deduct_pending
        wallet.available_cents += amt
        wallet.total_earned_cents += amt
        wallet.updated_at = now

        sub.reward_status = "claimed"
        sub.reward_claimed_at = now
        session.add_all(
            [
                LedgerEntry(
                    idempotency_key=f"reward_claim_out:{sub.id}",
                    wallet_id=wallet.id,
                    user_id=user_id,
                    entry_type="reward_claim",
                    amount_cents=-deduct_pending,
                    balance_bucket="pending_claim",
                    ref_type="submission",
                    ref_id=sub.id,
                    memo=f"领取任务奖励金 {sub.id}",
                ),
                LedgerEntry(
                    idempotency_key=key_in,
                    wallet_id=wallet.id,
                    user_id=user_id,
                    entry_type="reward_claim",
                    amount_cents=amt,
                    balance_bucket="available",
                    ref_type="submission",
                    ref_id=sub.id,
                    memo=f"任务奖励金入账可用余额 {sub.id}",
                ),
            ]
        )
        claimed_count += 1
        claimed_total += amt

    await session.flush()
    return claimed_count, claimed_total, wallet


async def refund_bounty_escrow(
    session: AsyncSession,
    *,
    publisher_user_id: str | None,
    bounty_id: str,
    amount_cents: int,
    reason: str = "悬赏下架退回剩余托管金",
) -> Wallet | None:
    if not publisher_user_id or amount_cents <= 0:
        return None
    wallet = await ensure_wallet(session, publisher_user_id)
    key_in = f"escrow_refund_in:{bounty_id}"
    if await _find_ledger(session, key_in) is not None:
        return wallet

    refund = min(wallet.frozen_escrow_cents, amount_cents)
    if refund <= 0:
        return wallet

    now = utcnow()
    wallet.frozen_escrow_cents -= refund
    wallet.available_cents += refund
    wallet.total_spent_cents = max(0, wallet.total_spent_cents - refund)
    wallet.updated_at = now
    session.add_all(
        [
            LedgerEntry(
                idempotency_key=f"escrow_refund_out:{bounty_id}",
                wallet_id=wallet.id,
                user_id=publisher_user_id,
                entry_type="escrow_refund",
                amount_cents=-refund,
                balance_bucket="frozen_escrow",
                ref_type="bounty",
                ref_id=bounty_id,
                memo=reason,
            ),
            LedgerEntry(
                idempotency_key=key_in,
                wallet_id=wallet.id,
                user_id=publisher_user_id,
                entry_type="escrow_refund",
                amount_cents=refund,
                balance_bucket="available",
                ref_type="bounty",
                ref_id=bounty_id,
                memo=reason,
            ),
        ]
    )
    await session.flush()
    return wallet
