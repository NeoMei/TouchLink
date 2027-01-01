from __future__ import annotations

from collections.abc import AsyncGenerator

from sqlalchemy.ext.asyncio import (
    AsyncEngine,
    AsyncSession,
    async_sessionmaker,
    create_async_engine,
)

from app.config import settings
from app.db.models import Base


class DatabaseManager:
    def __init__(self, database_url: str | None = None) -> None:
        self.database_url = database_url or settings.database_url
        is_sqlite = self.database_url.startswith("sqlite")
        engine_kwargs: dict[str, object] = {"echo": False, "future": True}
        if not is_sqlite:
            engine_kwargs["pool_pre_ping"] = True
        self.engine: AsyncEngine = create_async_engine(
            self.database_url,
            **engine_kwargs,
        )
        self.session_factory = async_sessionmaker(
            bind=self.engine,
            class_=AsyncSession,
            expire_on_commit=False,
        )

    async def init_db(self) -> None:
        from sqlalchemy import inspect, text

        async with self.engine.begin() as conn:
            if self.database_url.startswith("sqlite") and ":memory:" not in self.database_url:
                await conn.execute(text("PRAGMA busy_timeout=5000"))
            from app.services.cutover import install_fence
            await conn.run_sync(Base.metadata.create_all)
            if settings.superbots_cutover_enabled and conn.dialect.name == "postgresql":
                await install_fence(conn)
            # Lightweight idempotent column upgrades for existing local SQLite / Postgres DBs
            additive_columns: dict[str, list[tuple[str, str]]] = {
                "devices": [
                    ("device_type", "VARCHAR(24) DEFAULT ''"),
                    ("owner_user_id", "VARCHAR(36)"),
                    ("trust_tier", "VARCHAR(32) DEFAULT 'standard'"),
                    ("auto_accept_bounties", "BOOLEAN DEFAULT FALSE"),
                ],
                "tasks": [
                    ("bounty_id", "VARCHAR(36)"),
                    ("blueprint_id", "VARCHAR(36)"),
                    ("worker_user_id", "VARCHAR(36)"),
                    ("claim_expires_at", "TIMESTAMP"),
                    ("attestation_hash", "VARCHAR(128) DEFAULT ''"),
                ],
                "wallets": [
                    ("token_credits", "INTEGER DEFAULT 0"),
                ],
                "service_subscriptions": [
                    ("tenant_id", "VARCHAR(36) DEFAULT ''"),
                    ("account_label", "VARCHAR(128) DEFAULT ''"),
                    ("channel_type", "VARCHAR(32) DEFAULT 'device_wechat'"),
                    ("channel_config_json", "JSON DEFAULT '{}'"),
                    ("binding_version", "INTEGER DEFAULT 1"),
                    ("active_agent_session_id", "VARCHAR(64) DEFAULT ''"),
                    ("active_agent_name", "VARCHAR(128) DEFAULT ''"),
                    ("active_agent_version", "VARCHAR(64) DEFAULT ''"),
                    ("active_agent_fingerprint", "VARCHAR(256) DEFAULT ''"),
                    ("active_agent_ip", "VARCHAR(64) DEFAULT ''"),
                    ("active_agent_connected_at", "TIMESTAMP"),
                    ("active_agent_last_seen_at", "TIMESTAMP"),
                    ("active_agent_last_method", "VARCHAR(64) DEFAULT ''"),
                    ("active_agent_last_tool", "VARCHAR(64) DEFAULT ''"),
                    ("active_agent_last_status", "VARCHAR(24) DEFAULT 'idle'"),
                    ("active_agent_last_error", "TEXT DEFAULT ''"),
                    ("active_agent_call_count", "INTEGER DEFAULT 0"),
                    ("event_seq", "INTEGER DEFAULT 0"),
                    ("consumer_cursor_seq", "INTEGER DEFAULT 0"),
                    ("reconcile_generation", "VARCHAR(32) NOT NULL DEFAULT ''"),
                    ("needs_unread_reconcile", "BOOLEAN DEFAULT FALSE"),
                    ("last_notification_at", "TIMESTAMP"),
                    ("last_device_disconnect_at", "TIMESTAMP"),
                    ("last_device_reconnect_at", "TIMESTAMP"),
                    ("external_reply_only", "BOOLEAN DEFAULT FALSE"),
                    ("group_cs_json", "JSON DEFAULT '{}'"),
                    ("escalation_notify_webhook", "VARCHAR(512) DEFAULT ''"),
                    ("escalation_notify_email", "VARCHAR(256) DEFAULT ''"),
                    ("last_patrol_at", "TIMESTAMP"),
                    ("recent_agent_events_json", "JSON DEFAULT '[]'"),
                ],
                "wechat_cs_customers": [
                    ("customer_key", "VARCHAR(128) DEFAULT ''"),
                    ("stable_contact_id", "VARCHAR(128) DEFAULT ''"),
                    ("stable_contact_verified", "BOOLEAN DEFAULT FALSE"),
                    ("stable_contact_binding_version", "INTEGER DEFAULT 0"),
                    ("takeover_version", "INTEGER DEFAULT 0"),
                    ("assigned_owner", "VARCHAR(128) DEFAULT ''"),
                    ("last_inbound_seq", "INTEGER DEFAULT 0"),
                    ("last_inbound_at", "TIMESTAMP"),
                ],
                "wechat_cs_event_logs": [
                    ("action_detail", "TEXT DEFAULT ''"),
                    ("msg_type", "VARCHAR(24) DEFAULT 'text'"),
                    ("is_group", "BOOLEAN DEFAULT FALSE"),
                    ("client_request_id", "VARCHAR(128) DEFAULT ''"),
                    ("outbound_id", "VARCHAR(36) DEFAULT ''"),
                    ("binding_version", "INTEGER DEFAULT 1"),
                    ("redacted", "BOOLEAN DEFAULT TRUE"),
                ],
                "wechat_cs_relay_sessions": [
                    ("client_request_id", "VARCHAR(128) DEFAULT ''"),
                ],
                "wechat_cs_operator_pairings": [
                    ("relay_binding_version", "INTEGER DEFAULT 1"),
                ],
            }

            def _rebuild_sqlite_table(
                sync_conn,
                model_cls,
                *,
                json_array_cols: tuple[str, ...] = (),
                int_defaults: dict[str, str] | None = None,
            ) -> None:
                from sqlalchemy import MetaData, Table

                tbl_name = model_cls.__tablename__
                tmp_name = f"{tbl_name}__migrating"
                tmp_meta = MetaData()
                cols_copy = [c._copy() for c in model_cls.__table__.columns]
                tmp_tbl = Table(tmp_name, tmp_meta, *cols_copy)
                tmp_tbl.create(sync_conn, checkfirst=True)
                col_names = [c.name for c in model_cls.__table__.columns]
                cols_csv = ", ".join(col_names)
                defaults = int_defaults or {}
                select_exprs: list[str] = []
                for c in model_cls.__table__.columns:
                    if c.nullable:
                        select_exprs.append(c.name)
                    elif str(c.type).upper().startswith("JSON"):
                        fallback = "'[]'" if c.name in json_array_cols else "'{}'"
                        select_exprs.append(f"COALESCE({c.name}, {fallback})")
                    elif str(c.type).upper().startswith("BOOL") or str(c.type).upper().startswith("INT"):
                        fallback = defaults.get(c.name, "0")
                        select_exprs.append(f"COALESCE({c.name}, {fallback})")
                    else:
                        select_exprs.append(f"COALESCE({c.name}, '')")
                select_csv = ", ".join(select_exprs)
                sync_conn.execute(
                    text(
                        f"INSERT INTO {tmp_name} ({cols_csv}) "
                        f"SELECT {select_csv} FROM {tbl_name}"
                    )
                )
                sync_conn.execute(text(f"DROP TABLE {tbl_name}"))
                sync_conn.execute(text(f"ALTER TABLE {tmp_name} RENAME TO {tbl_name}"))
                for idx in model_cls.__table__.indexes:
                    idx.create(sync_conn, checkfirst=True)

            def _migrate_columns(sync_conn) -> None:
                from app.db.models import ServiceSubscription, WeChatCsCustomer

                insp = inspect(sync_conn)
                dialect = sync_conn.dialect.name
                existing_tables = set(insp.get_table_names())
                for tbl, cols in additive_columns.items():
                    if tbl not in existing_tables:
                        continue
                    existing_cols = {c["name"] for c in insp.get_columns(tbl)}
                    for col_name, col_ddl in cols:
                        if col_name not in existing_cols:
                            eff_ddl = (
                                "TIMESTAMP WITH TIME ZONE"
                                if dialect == "postgresql" and col_ddl.strip().upper() == "TIMESTAMP"
                                else col_ddl
                            )
                            sync_conn.execute(text(f"ALTER TABLE {tbl} ADD COLUMN {col_name} {eff_ddl}"))

                # Migrate legacy single-subscription constraint uq_service_sub_user_code
                # so one user/enterprise can hold multiple independent WeChat CS instances
                # without losing existing rows, deadlines, tokens, rules, customers, or logs.
                if "service_subscriptions" in existing_tables:
                    if dialect == "sqlite":
                        ddl_row = sync_conn.execute(
                            text("SELECT sql FROM sqlite_master WHERE type='table' AND name='service_subscriptions'")
                        ).scalar_one_or_none()
                        ddl_str = (ddl_row or "").lower()
                        if "uq_service_sub_user_code" in ddl_str or "unique (user_id, service_code)" in ddl_str:
                            _rebuild_sqlite_table(
                                sync_conn,
                                ServiceSubscription,
                                json_array_cols=("escalation_keywords", "recent_agent_events_json"),
                                int_defaults={"binding_version": "1", "poll_interval_sec": "30"},
                            )
                    elif dialect == "postgresql":
                        sync_conn.execute(
                            text("ALTER TABLE service_subscriptions DROP CONSTRAINT IF EXISTS uq_service_sub_user_code")
                        )

                if "wechat_cs_customers" in existing_tables:
                    if dialect == "sqlite":
                        ddl_row = sync_conn.execute(
                            text("SELECT sql FROM sqlite_master WHERE type='table' AND name='wechat_cs_customers'")
                        ).scalar_one_or_none()
                        ddl_str = (ddl_row or "").lower()
                        if "uq_wechat_cs_sub_customer" in ddl_str or "unique (subscription_id, customer_name)" in ddl_str:
                            _rebuild_sqlite_table(
                                sync_conn,
                                WeChatCsCustomer,
                                json_array_cols=("tags_json",),
                            )
                    elif dialect == "postgresql":
                        sync_conn.execute(
                            text("ALTER TABLE wechat_cs_customers DROP CONSTRAINT IF EXISTS uq_wechat_cs_sub_customer")
                        )

            await conn.run_sync(_migrate_columns)

    async def close(self) -> None:
        await self.engine.dispose()

    async def get_session(self) -> AsyncGenerator[AsyncSession, None]:
        async with self.session_factory() as session:
            yield session


db_manager = DatabaseManager()
