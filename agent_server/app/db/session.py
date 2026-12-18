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
        self.engine: AsyncEngine = create_async_engine(
            self.database_url,
            echo=False,
            future=True,
        )
        self.session_factory = async_sessionmaker(
            bind=self.engine,
            class_=AsyncSession,
            expire_on_commit=False,
        )

    async def init_db(self) -> None:
        from sqlalchemy import inspect, text

        async with self.engine.begin() as conn:
            await conn.run_sync(Base.metadata.create_all)
            # Lightweight idempotent column upgrades for existing local SQLite / Postgres DBs
            additive_columns: dict[str, list[tuple[str, str]]] = {
                "devices": [
                    ("device_type", "VARCHAR(24) DEFAULT ''"),
                    ("owner_user_id", "VARCHAR(36)"),
                    ("trust_tier", "VARCHAR(32) DEFAULT 'standard'"),
                    ("auto_accept_bounties", "BOOLEAN DEFAULT 0"),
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
                    ("group_cs_json", "JSON"),
                    ("escalation_notify_webhook", "VARCHAR(512) DEFAULT ''"),
                    ("escalation_notify_email", "VARCHAR(256) DEFAULT ''"),
                    ("last_patrol_at", "TIMESTAMP"),
                    ("recent_agent_events_json", "JSON"),
                ],
                "wechat_cs_event_logs": [
                    ("action_detail", "TEXT DEFAULT ''"),
                    ("msg_type", "VARCHAR(24) DEFAULT 'text'"),
                    ("is_group", "BOOLEAN DEFAULT 0"),
                ],
            }

            def _migrate_columns(sync_conn) -> None:
                insp = inspect(sync_conn)
                existing_tables = set(insp.get_table_names())
                for tbl, cols in additive_columns.items():
                    if tbl not in existing_tables:
                        continue
                    existing_cols = {c["name"] for c in insp.get_columns(tbl)}
                    for col_name, col_ddl in cols:
                        if col_name not in existing_cols:
                            sync_conn.execute(text(f"ALTER TABLE {tbl} ADD COLUMN {col_name} {col_ddl}"))

            await conn.run_sync(_migrate_columns)

    async def close(self) -> None:
        await self.engine.dispose()

    async def get_session(self) -> AsyncGenerator[AsyncSession, None]:
        async with self.session_factory() as session:
            yield session


db_manager = DatabaseManager()
