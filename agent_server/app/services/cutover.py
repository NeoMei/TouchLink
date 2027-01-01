"""Per-subscription write authority, durable even if a process disables cutover APIs."""
from datetime import datetime

from fastapi import HTTPException
from sqlalchemy import BigInteger, DateTime, String, text
from sqlalchemy.orm import Mapped, mapped_column

from app.config import settings
from app.db.models import Base, utcnow


class Authority(Base):
    __tablename__ = "superbots_cutover"
    subscription_id: Mapped[str] = mapped_column(String(36), primary_key=True)
    grant_id: Mapped[str] = mapped_column(String(36))
    stream_id: Mapped[str] = mapped_column(String(64))
    execution_epoch: Mapped[int] = mapped_column(BigInteger)
    stage: Mapped[str] = mapped_column(String(24))


class Transition(Base):
    __tablename__ = "superbots_cutover_history"
    subscription_id: Mapped[str] = mapped_column(String(36), primary_key=True)
    execution_epoch: Mapped[int] = mapped_column(BigInteger, primary_key=True)
    stage: Mapped[str] = mapped_column(String(24))
    prior_stage: Mapped[str] = mapped_column(String(24))
    comparison_ref: Mapped[str] = mapped_column(String(64))
    evidence_ref: Mapped[str] = mapped_column(String(64))
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)


async def install_fence(conn):
    """PostgreSQL 14+. An old server cannot reserve without the current transaction-local epoch."""
    await conn.exec_driver_sql("""
        CREATE OR REPLACE FUNCTION superbots_check_reservation() RETURNS trigger
        LANGUAGE plpgsql AS $$
        DECLARE gate superbots_cutover%ROWTYPE;
        BEGIN
            PERFORM 1 FROM service_subscriptions WHERE id = NEW.subscription_id FOR UPDATE;
            SELECT * INTO gate FROM superbots_cutover WHERE subscription_id = NEW.subscription_id FOR UPDATE;
            IF FOUND AND (
                gate.stage <> 'next_auto'
                OR current_setting('touchlink.execution_epoch', true) IS DISTINCT FROM gate.execution_epoch::text
                OR (NEW.verification_json ->> 'dispatch') IS NULL
            ) THEN
                RAISE EXCEPTION 'CUTOVER_BLOCKED' USING ERRCODE = '23514';
            END IF;
            RETURN NEW;
        END;
        $$""")
    await conn.exec_driver_sql("""
        CREATE OR REPLACE TRIGGER superbots_reservation_fence
        BEFORE INSERT ON wechat_cs_outbound_messages
        FOR EACH ROW WHEN (NEW.status IN ('accepted','queued','unknown'))
        EXECUTE FUNCTION superbots_check_reservation()
    """)


def auto_allowed(subscription_id):
    return (settings.superbots_cutover_enabled and settings.superbots_dispatch_enabled
            and subscription_id in settings.superbots_cutover_auto_subscriptions)


async def check_dispatch(session, hub, scope, stream, epoch):
    row = await session.get(Authority, scope.sub.id, with_for_update=True)
    if row is None and not settings.superbots_cutover_enabled:
        return
    if (not row or row.stage != "next_auto" or not auto_allowed(scope.sub.id)
            or row.grant_id != scope.grant.id or row.stream_id != stream.id
            or row.execution_epoch != epoch or stream.ack_seq != scope.sub.event_seq):
        raise HTTPException(409, "CUTOVER_BLOCKED")
    from app.api.v1.services import _reception_snapshot
    snapshot = await _reception_snapshot(session, hub, scope.sub)
    if not snapshot["ready"] or not snapshot.get("login_capable"):
        raise HTTPException(409, "CUTOVER_NOT_READY")
    await session.execute(text("SELECT set_config('touchlink.execution_epoch', :epoch, true)"),
                          {"epoch": str(epoch)})


async def legacy_blocked(session, sid):
    # Rollback is draft-only. A feature toggle or a stale worker must never revive old send rights.
    return await session.get(Authority, sid) is not None
