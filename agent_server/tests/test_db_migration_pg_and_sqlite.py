from __future__ import annotations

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
from sqlalchemy import inspect, text
from sqlalchemy.ext.asyncio import create_async_engine

from app.db.models import ServiceSubscription, WeChatCsCustomer
from app.db.session import DatabaseManager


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


def _old_schema_statements(is_pg: bool) -> list[str]:
    json_type = "JSON"
    ts_type = "TIMESTAMP WITH TIME ZONE" if is_pg else "TIMESTAMP"
    bool_type = "BOOLEAN"
    bool_false = "FALSE" if is_pg else "0"
    return [
        "CREATE TABLE users (id VARCHAR(36) PRIMARY KEY, username VARCHAR(64) NOT NULL UNIQUE, password_hash VARCHAR(256) NOT NULL, role VARCHAR(32) NOT NULL DEFAULT 'user', is_active " + bool_type + " NOT NULL DEFAULT " + bool_false + ", created_at " + ts_type + ")",
        "CREATE TABLE tenants (id VARCHAR(36) PRIMARY KEY, name VARCHAR(120) NOT NULL, api_key_hash VARCHAR(128) NOT NULL, webhook_secret VARCHAR(128) DEFAULT '', default_callback_url VARCHAR(512) DEFAULT '', is_active " + bool_type + " DEFAULT " + bool_false + ", created_at " + ts_type + ")",
        "CREATE TABLE devices (id VARCHAR(64) PRIMARY KEY, tenant_id VARCHAR(36) REFERENCES tenants(id), pool_name VARCHAR(64) DEFAULT 'standard', token_hash VARCHAR(128) NOT NULL, model_name VARCHAR(128) DEFAULT '', android_api INTEGER DEFAULT 0, screen_w INTEGER DEFAULT 1080, screen_h INTEGER DEFAULT 2400, capabilities " + json_type + ", installed_packages " + json_type + ", supported_app_groups " + json_type + ", status VARCHAR(24) DEFAULT 'offline', foreground_pkg VARCHAR(128) DEFAULT '', phone_battery INTEGER DEFAULT -1, esp32_battery INTEGER DEFAULT -1, esp32_ready " + bool_type + " DEFAULT " + bool_false + ", esp32_touch_ready " + bool_type + " DEFAULT " + bool_false + ", last_heartbeat_at " + ts_type + ", created_at " + ts_type + ")",
        "CREATE TABLE service_subscriptions (id VARCHAR(36) PRIMARY KEY, user_id VARCHAR(36) NOT NULL REFERENCES users(id), service_code VARCHAR(48) DEFAULT 'wechat_cs', plan_id VARCHAR(64) DEFAULT 'trial', mode VARCHAR(24) DEFAULT 'hybrid', status VARCHAR(24) DEFAULT 'active', expires_at " + ts_type + ", bound_device_id VARCHAR(64) DEFAULT '', wechat_account_name VARCHAR(128) DEFAULT '', wechat_id VARCHAR(128) DEFAULT '', wechat_clone_slot VARCHAR(24) DEFAULT 'primary', mcp_token_hash VARCHAR(128) DEFAULT '', mcp_token_prefix VARCHAR(32) DEFAULT '', agent_persona TEXT DEFAULT '', greeting_text TEXT DEFAULT '', escalation_keywords " + json_type + ", working_hours_json " + json_type + ", poll_interval_sec INTEGER DEFAULT 30, auto_reply_enabled " + bool_type + " DEFAULT " + bool_false + ", stats_json " + json_type + ", created_at " + ts_type + ", updated_at " + ts_type + ", CONSTRAINT uq_service_sub_user_code UNIQUE (user_id, service_code))",
        "CREATE TABLE wechat_cs_customers (id VARCHAR(36) PRIMARY KEY, subscription_id VARCHAR(36) NOT NULL REFERENCES service_subscriptions(id), user_id VARCHAR(36) NOT NULL REFERENCES users(id), customer_name VARCHAR(128) NOT NULL, is_group " + bool_type + " DEFAULT " + bool_false + ", tags_json " + json_type + ", human_takeover " + bool_type + " DEFAULT " + bool_false + ", takeover_reason TEXT DEFAULT '', takeover_at " + ts_type + ", last_incoming_hash VARCHAR(64) DEFAULT '', last_incoming_text TEXT DEFAULT '', last_reply_text TEXT DEFAULT '', last_message_at " + ts_type + ", message_count INTEGER DEFAULT 0, created_at " + ts_type + ", updated_at " + ts_type + ", CONSTRAINT uq_wechat_cs_sub_customer UNIQUE (subscription_id, customer_name))",
        "CREATE TABLE wechat_cs_event_logs (id VARCHAR(36) PRIMARY KEY, subscription_id VARCHAR(36) NOT NULL REFERENCES service_subscriptions(id), user_id VARCHAR(36) NOT NULL REFERENCES users(id), device_id VARCHAR(64) DEFAULT '', actor VARCHAR(24) DEFAULT 'official_agent', customer_name VARCHAR(128) DEFAULT '', incoming_text TEXT DEFAULT '', reply_text TEXT DEFAULT '', matched_rule_name VARCHAR(160) DEFAULT '', action_taken VARCHAR(64) DEFAULT 'reply_text', status VARCHAR(32) DEFAULT 'replied', created_at " + ts_type + ")",
        "CREATE TABLE wechat_cs_relay_sessions (id VARCHAR(36) PRIMARY KEY, subscription_id VARCHAR(36) NOT NULL REFERENCES service_subscriptions(id), user_id VARCHAR(36) NOT NULL REFERENCES users(id), round_seq INTEGER NOT NULL, handle_code VARCHAR(16) NOT NULL, customer_id VARCHAR(36) NOT NULL, customer_name VARCHAR(128) NOT NULL, operator_id VARCHAR(64) DEFAULT '', binding_version INTEGER DEFAULT 1, relay_binding_version INTEGER DEFAULT 1, takeover_version INTEGER DEFAULT 0, status VARCHAR(24) DEFAULT 'pending_takeover', identity_confidence VARCHAR(32) DEFAULT 'unverified', expires_at " + ts_type + ", created_at " + ts_type + ", updated_at " + ts_type + ", closed_at " + ts_type + ", CONSTRAINT uq_wechat_cs_relay_sub_round UNIQUE (subscription_id, round_seq), CONSTRAINT uq_wechat_cs_relay_sub_handle UNIQUE (subscription_id, handle_code))",
    ]


async def _seed_and_upgrade_and_verify(db_url: str, *, is_pg: bool) -> None:
    seed_engine = create_async_engine(db_url, echo=False, future=True)
    try:
        async with seed_engine.begin() as conn:
            for stmt in _old_schema_statements(is_pg):
                await conn.execute(text(stmt))
            await conn.execute(
                text(
                    "INSERT INTO users (id, username, password_hash, role) "
                    "VALUES ('u_legacy', 'legacy_user', 'hash', 'admin')"
                )
            )
            await conn.execute(
                text(
                    "INSERT INTO devices (id, pool_name, token_hash) "
                    "VALUES ('dev_legacy', 'standard', 'tok')"
                )
            )
            await conn.execute(
                text(
                    "INSERT INTO service_subscriptions (id, user_id, service_code, bound_device_id, wechat_account_name, wechat_id) "
                    "VALUES ('sub_legacy', 'u_legacy', 'wechat_cs', 'dev_legacy', '老客服号', 'wxid_legacy_cs')"
                )
            )
            await conn.execute(
                text(
                    "INSERT INTO wechat_cs_customers (id, subscription_id, user_id, customer_name) "
                    "VALUES ('cust_legacy_1', 'sub_legacy', 'u_legacy', '张伟')"
                )
            )
            await conn.execute(
                text(
                    "INSERT INTO wechat_cs_event_logs (id, subscription_id, user_id, customer_name, incoming_text) "
                    "VALUES ('log_legacy_1', 'sub_legacy', 'u_legacy', '张伟', '旧消息')"
                )
            )
    finally:
        await seed_engine.dispose()

    mgr = DatabaseManager(db_url)
    try:
        await mgr.init_db()
        await mgr.init_db()
        async with mgr.session_factory() as session:
            dev_row = (
                await session.execute(text("SELECT auto_accept_bounties FROM devices WHERE id = 'dev_legacy'"))
            ).one()
            assert bool(dev_row[0]) is False

            sub_row = (
                await session.execute(
                    text(
                        "SELECT needs_unread_reconcile, external_reply_only, binding_version "
                        "FROM service_subscriptions WHERE id = 'sub_legacy'"
                    )
                )
            ).one()
            assert bool(sub_row[0]) is False
            assert bool(sub_row[1]) is False
            assert int(sub_row[2]) == 1

            cust_row = (
                await session.execute(
                    text(
                        "SELECT stable_contact_verified, stable_contact_binding_version, customer_key "
                        "FROM wechat_cs_customers WHERE id = 'cust_legacy_1'"
                    )
                )
            ).one()
            assert bool(cust_row[0]) is False
            assert int(cust_row[1]) == 0
            assert cust_row[2] == ""

            log_row = (
                await session.execute(
                    text("SELECT is_group, redacted FROM wechat_cs_event_logs WHERE id = 'log_legacy_1'")
                )
            ).one()
            assert bool(log_row[0]) is False
            assert bool(log_row[1]) is True

            session.add(
                ServiceSubscription(
                    id="sub_second",
                    user_id="u_legacy",
                    service_code="wechat_cs",
                    bound_device_id="dev_legacy",
                    wechat_account_name="二号客服",
                )
            )
            session.add(
                WeChatCsCustomer(
                    id="cust_legacy_2",
                    subscription_id="sub_legacy",
                    user_id="u_legacy",
                    customer_name="张伟",
                    stable_contact_id="wxid_zw_2",
                    stable_contact_verified=True,
                )
            )
            await session.commit()

        async with mgr.engine.connect() as conn:
            def _check_cols(sync_conn):
                insp = inspect(sync_conn)
                cust_cols = {c["name"] for c in insp.get_columns("wechat_cs_customers")}
                relay_cols = {c["name"] for c in insp.get_columns("wechat_cs_relay_sessions")}
                assert "stable_contact_verified" in cust_cols
                assert "client_request_id" in relay_cols

            await conn.run_sync(_check_cols)
    finally:
        await mgr.close()


@pytest.mark.asyncio
async def test_legacy_sqlite_upgrade_migration_preserves_rows_and_boolean_defaults(tmp_path):
    db_path = tmp_path / "legacy_upgrade.db"
    await _seed_and_upgrade_and_verify(f"sqlite+aiosqlite:///{db_path}", is_pg=False)


@pytest.mark.asyncio
async def test_legacy_postgresql_upgrade_migration_preserves_rows_and_boolean_defaults():
    pytest.importorskip("asyncpg")
    initdb_bin, pg_ctl_bin = _resolve_pg_bin_pair()
    if not initdb_bin or not pg_ctl_bin:
        pytest.skip("PostgreSQL binaries not configured (set TOUCHLINK_TEST_PG_BIN_DIR or add initdb/pg_ctl to PATH)")

    tmpdir = Path(tempfile.mkdtemp(prefix="tl-pg-mig-"))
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
    try:
        db_url = f"postgresql+asyncpg://touchlink:tl_test_pw@127.0.0.1:{pg_port}/postgres"
        await _seed_and_upgrade_and_verify(db_url, is_pg=True)
    finally:
        subprocess.run([pg_ctl_bin, "-D", str(pgdata), "stop", "-m", "immediate"], capture_output=True)
        shutil.rmtree(tmpdir, ignore_errors=True)
