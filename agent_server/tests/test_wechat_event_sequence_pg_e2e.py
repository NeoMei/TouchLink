from __future__ import annotations

import asyncio
from datetime import datetime, timezone
import os
import shutil
import socket
import subprocess
import sys
import tempfile
from pathlib import Path

for _raw_path in os.environ.get("TOUCHLINK_TEST_EXTRA_PYTHONPATH", "").split(os.pathsep):
    _candidate = Path(_raw_path.strip()) if _raw_path.strip() else None
    if _candidate is not None and _candidate.exists() and str(_candidate) not in sys.path:
        sys.path.insert(0, str(_candidate))

import pytest
from sqlalchemy import select

from app.db.models import (
    ServiceSubscription,
    User,
    WeChatCsCustomer,
    WeChatCsInboundEvent,
    WeChatCsOutboundMessage,
)
from app.db.session import DatabaseManager
from app.services.wechat_cs_channel import (
    append_channel_event,
    apply_customer_takeover_or_release,
)


def _resolve_pg_bin_pair() -> tuple[str, str]:
    raw_dir = os.environ.get("TOUCHLINK_TEST_PG_BIN_DIR", "").strip()
    if raw_dir:
        base = Path(raw_dir)
        initdb_bin = base / "initdb"
        pg_ctl_bin = base / "pg_ctl"
        if initdb_bin.exists() and pg_ctl_bin.exists():
            return str(initdb_bin), str(pg_ctl_bin)
    return shutil.which("initdb") or "", shutil.which("pg_ctl") or ""


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


@pytest.fixture
async def pg_seq_env():
    pytest.importorskip("asyncpg")
    initdb_bin, pg_ctl_bin = _resolve_pg_bin_pair()
    if not initdb_bin or not pg_ctl_bin:
        pytest.skip("PostgreSQL binaries not configured (set TOUCHLINK_TEST_PG_BIN_DIR or add initdb/pg_ctl to PATH)")

    tmpdir = Path(tempfile.mkdtemp(prefix="tl-pg-seq-"))
    pgdata = tmpdir / "pgdata"
    pwfile = tmpdir / "pw.txt"
    pwfile.write_text("tl_test_pw\n", encoding="utf-8")
    pg_port = _free_port()

    subprocess.run(
        [
            initdb_bin,
            "-D",
            str(pgdata),
            "-U",
            "touchlink",
            f"--pwfile={pwfile}",
            "-A",
            "scram-sha-256",
            "-E",
            "UTF8",
        ],
        check=True,
        capture_output=True,
    )
    subprocess.run(
        [
            pg_ctl_bin,
            "-D",
            str(pgdata),
            "-o",
            f"-p {pg_port} -k {tmpdir}",
            "-l",
            str(tmpdir / "pg.log"),
            "start",
        ],
        check=True,
        capture_output=True,
    )

    db = DatabaseManager(f"postgresql+asyncpg://touchlink:tl_test_pw@127.0.0.1:{pg_port}/postgres")
    try:
        await db.init_db()
        async with db.session_factory() as session:
            u1 = User(id="user-seq-1", username="seq_user_1")
            u2 = User(id="user-seq-2", username="seq_user_2")
            session.add_all([u1, u2])
            await session.flush()
            sub1 = ServiceSubscription(
                id="sub-seq-1",
                user_id="user-seq-1",
                service_code="wechat_cs",
                status="active",
                bound_device_id="dev-seq-1",
                wechat_account_name="主账号",
                wechat_id="wxid_seq_1",
                event_seq=0,
            )
            sub2 = ServiceSubscription(
                id="sub-seq-2",
                user_id="user-seq-2",
                service_code="wechat_cs",
                status="active",
                bound_device_id="dev-seq-2",
                wechat_account_name="副账号",
                wechat_id="wxid_seq_2",
                event_seq=0,
            )
            session.add_all([sub1, sub2])
            await session.commit()

        yield {
            "db": db,
            "sub_id": "sub-seq-1",
            "other_sub_id": "sub-seq-2",
            "user_id": "user-seq-1",
        }
    finally:
        await db.close()
        subprocess.run([pg_ctl_bin, "-D", str(pgdata), "stop", "-m", "immediate"], capture_output=True)
        shutil.rmtree(tmpdir, ignore_errors=True)


@pytest.mark.asyncio
@pytest.mark.parametrize("replay", [False, True])
async def test_pg_two_sessions_concurrent_sequence_and_dedupe_replay(pg_seq_env, replay):
    db = pg_seq_env["db"]
    sub_id = pg_seq_env["sub_id"]
    barrier = asyncio.Barrier(2)

    async def deliver(idx: int) -> tuple[int, int, bool]:
        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            assert sub is not None
            start = int(sub.event_seq or 0)
            key = "same" if replay else f"distinct-{idx}"
            await barrier.wait()
            ev, created = await append_channel_event(
                session,
                sub=sub,
                event_type="outbound_status" if idx == 0 and not replay else "inbound_message",
                direction="outbound" if idx == 0 and not replay else "inbound",
                source_msg_id=key,
                dedupe_key=key,
                content_text="message",
            )
            await session.commit()
            return start, int(ev.seq), bool(created)

    writes = await asyncio.gather(deliver(0), deliver(1), return_exceptions=True)
    errors = [
        f"{type(w).__name__}:{getattr(getattr(getattr(w, 'orig', None), '__cause__', None), 'constraint_name', None)}"
        for w in writes
        if isinstance(w, Exception)
    ]
    assert not errors, errors

    start = writes[0][0]
    assert sorted(w[1] for w in writes) == [start + 1, start + (1 if replay else 2)]
    assert sum(1 for w in writes if w[2]) == (1 if replay else 2)

    async with db.session_factory() as session:
        fresh_sub = await session.get(ServiceSubscription, sub_id)
        assert fresh_sub is not None
        assert int(fresh_sub.event_seq or 0) == start + (1 if replay else 2)
        rows = list(
            (
                await session.execute(
                    select(WeChatCsInboundEvent)
                    .where(WeChatCsInboundEvent.subscription_id == sub_id)
                    .order_by(WeChatCsInboundEvent.seq.asc())
                )
            ).scalars().all()
        )
        assert [int(r.seq) for r in rows] == ([1] if replay else [1, 2])


@pytest.mark.asyncio
@pytest.mark.parametrize("replay", [False, True])
async def test_pg_stale_orm_preserves_pending_fields_and_refreshes_seq(pg_seq_env, replay):
    db = pg_seq_env["db"]
    sub_id = pg_seq_env["sub_id"]
    pending_ts = datetime(2026, 12, 21, 3, 20, 0, tzinfo=timezone.utc)
    shared_key = "shared-dedupe-key"

    async with db.session_factory() as session_a:
        sub_a = await session_a.get(ServiceSubscription, sub_id)
        assert sub_a is not None
        assert int(sub_a.event_seq or 0) == 0
        sub_a.needs_unread_reconcile = True
        sub_a.last_notification_at = pending_ts

        async with db.session_factory() as session_b:
            sub_b = await session_b.get(ServiceSubscription, sub_id)
            assert sub_b is not None
            ev_b, created_b = await append_channel_event(
                session_b,
                sub=sub_b,
                event_type="inbound_message",
                direction="inbound",
                source_msg_id=shared_key if replay else "b-msg",
                dedupe_key=shared_key if replay else "b-key",
                content_text="from session b",
            )
            await session_b.commit()
            assert created_b is True
            assert int(ev_b.seq) == 1

        ev_a, created_a = await append_channel_event(
            session_a,
            sub=sub_a,
            event_type="outbound_status" if not replay else "inbound_message",
            direction="outbound" if not replay else "inbound",
            source_msg_id=shared_key if replay else "a-msg",
            dedupe_key=shared_key if replay else "a-key",
            content_text="from session a",
        )
        assert created_a is (not replay)
        assert int(ev_a.seq) == (1 if replay else 2)
        assert int(sub_a.event_seq or 0) == (1 if replay else 2)
        await session_a.commit()

    async with db.session_factory() as verify_session:
        fresh = await verify_session.get(ServiceSubscription, sub_id)
        assert fresh is not None
        assert fresh.needs_unread_reconcile is True
        assert fresh.last_notification_at == pending_ts
        assert int(fresh.event_seq or 0) == (1 if replay else 2)


@pytest.mark.asyncio
async def test_pg_per_subscription_isolation_and_takeover_no_deadlock(pg_seq_env):
    db = pg_seq_env["db"]
    sub_id = pg_seq_env["sub_id"]
    other_sub_id = pg_seq_env["other_sub_id"]
    user_id = pg_seq_env["user_id"]

    async with db.session_factory() as lock_sub1_session:
        sub1 = await lock_sub1_session.get(ServiceSubscription, sub_id)
        assert sub1 is not None
        ev1, created1 = await append_channel_event(
            lock_sub1_session,
            sub=sub1,
            event_type="inbound_message",
            direction="inbound",
            dedupe_key="sub1-hold-1",
            content_text="hold sub1",
        )
        assert created1 is True
        assert int(ev1.seq) == 1

        async def write_other_sub() -> int:
            async with db.session_factory() as session2:
                sub2 = await session2.get(ServiceSubscription, other_sub_id)
                assert sub2 is not None
                ev2, created2 = await append_channel_event(
                    session2,
                    sub=sub2,
                    event_type="inbound_message",
                    direction="inbound",
                    dedupe_key="sub2-fast-1",
                    content_text="fast sub2",
                )
                await session2.commit()
                assert created2 is True
                return int(ev2.seq)

        other_seq = await asyncio.wait_for(write_other_sub(), timeout=3.0)
        assert other_seq == 1
        await lock_sub1_session.commit()

    async with db.session_factory() as seed_session:
        cust = WeChatCsCustomer(
            id="cust-seq-1",
            subscription_id=sub_id,
            user_id=user_id,
            customer_name="林女士",
            human_takeover=False,
            takeover_version=0,
        )
        queued = WeChatCsOutboundMessage(
            id="out-seq-1",
            subscription_id=sub_id,
            user_id=user_id,
            client_request_id="req-seq-1",
            customer_id="cust-seq-1",
            customer_name="林女士",
            reply_text="queued reply",
            status="queued",
        )
        seed_session.add_all([cust, queued])
        await seed_session.commit()

    barrier = asyncio.Barrier(2)

    async def run_takeover() -> int:
        async with db.session_factory() as s1:
            sub = await s1.get(ServiceSubscription, sub_id)
            assert sub is not None
            await barrier.wait()
            _, cancelled_cnt, ev = await apply_customer_takeover_or_release(
                s1,
                sub=sub,
                customer_id="cust-seq-1",
                customer_name="林女士",
                enabled=True,
                reason="manual takeover",
                operator="mgr",
            )
            await s1.commit()
            assert cancelled_cnt == 1
            return int(ev.seq)

    async def run_inbound() -> int:
        async with db.session_factory() as s2:
            sub = await s2.get(ServiceSubscription, sub_id)
            assert sub is not None
            await barrier.wait()
            ev, created = await append_channel_event(
                s2,
                sub=sub,
                event_type="inbound_message",
                customer_id="cust-seq-1",
                customer_name="林女士",
                direction="inbound",
                dedupe_key="race-inbound-1",
                content_text="hello during takeover",
            )
            await s2.commit()
            assert created is True
            return int(ev.seq)

    results = await asyncio.gather(run_takeover(), run_inbound(), return_exceptions=True)
    errors = [repr(r) for r in results if isinstance(r, Exception)]
    assert not errors, errors
    assert sorted(results) == [2, 3]


@pytest.mark.asyncio
async def test_pg_concurrent_new_customers_flush_then_append_no_deadlock(pg_seq_env):
    db = pg_seq_env["db"]
    sub_id = pg_seq_env["sub_id"]
    user_id = pg_seq_env["user_id"]
    barrier = asyncio.Barrier(2)

    async def create_and_append(idx: int) -> tuple[int, bool, str]:
        cust_id = f"cust-concurrent-{idx}"
        cust_name = f"客户{idx}"
        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            assert sub is not None
            cust = WeChatCsCustomer(
                id=cust_id,
                subscription_id=sub_id,
                user_id=user_id,
                customer_name=cust_name,
                customer_key=f"ck-{idx}",
                human_takeover=False,
                takeover_version=0,
            )
            session.add(cust)
            await session.flush()
            await barrier.wait()
            ev, created = await append_channel_event(
                session,
                sub=sub,
                event_type="inbound_message",
                customer_id=cust_id,
                customer_name=cust_name,
                direction="inbound",
                source_msg_id=f"msg-cust-{idx}",
                dedupe_key=f"key-cust-{idx}",
                content_text=f"hello from {cust_name}",
            )
            await session.commit()
            return int(ev.seq), bool(created), cust_id

    results = await asyncio.wait_for(
        asyncio.gather(create_and_append(0), create_and_append(1), return_exceptions=True),
        timeout=10.0,
    )
    errors = [repr(r) for r in results if isinstance(r, Exception)]
    assert not errors, errors
    assert sorted(r[0] for r in results) == [1, 2]
    assert all(r[1] is True for r in results)

    async with db.session_factory() as verify_session:
        fresh_sub = await verify_session.get(ServiceSubscription, sub_id)
        assert fresh_sub is not None
        assert int(fresh_sub.event_seq or 0) == 2
        customers = list(
            (
                await verify_session.execute(
                    select(WeChatCsCustomer)
                    .where(WeChatCsCustomer.subscription_id == sub_id)
                    .order_by(WeChatCsCustomer.id.asc())
                )
            ).scalars().all()
        )
        assert [c.id for c in customers] == ["cust-concurrent-0", "cust-concurrent-1"]
        events = list(
            (
                await verify_session.execute(
                    select(WeChatCsInboundEvent)
                    .where(WeChatCsInboundEvent.subscription_id == sub_id)
                    .order_by(WeChatCsInboundEvent.seq.asc())
                )
            ).scalars().all()
        )
        assert [int(e.seq) for e in events] == [1, 2]
        assert sorted(e.customer_id for e in events) == ["cust-concurrent-0", "cust-concurrent-1"]
