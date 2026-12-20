from __future__ import annotations

import asyncio
import os
from pathlib import Path
import shutil
import socket
import subprocess

import pytest
from httpx import ASGITransport, AsyncClient
from sqlalchemy import select, text

from app.core.security import hash_secret
from app.db.models import (
    Base,
    Device,
    WeChatCsChannelGrant,
    WeChatCsDeviceAuthorization,
)
from app.main import create_app
from app.services import wechat_cs_superbots as superbots_svc


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


class _LocalPgCluster:
    def __init__(self, root: Path) -> None:
        self.root = root
        self.data_dir = root / "pgdata"
        self.log_file = root / "pg.log"
        self.port = _free_port()
        self.pg_ctl = shutil.which("pg_ctl")
        self.initdb = shutil.which("initdb")
        self.postgres = shutil.which("postgres")
        self.started = False

    def start(self) -> str:
        if os.getenv("TEST_POSTGRES_URL"):
            return os.environ["TEST_POSTGRES_URL"]
        if not (self.pg_ctl and self.initdb and self.postgres):
            raise RuntimeError("PostgreSQL binaries not found on PATH and TEST_POSTGRES_URL not set")
        self.data_dir.mkdir(parents=True, exist_ok=True)
        subprocess.run(
            [
                self.initdb,
                "-D",
                str(self.data_dir),
                "-U",
                "postgres",
                "-A",
                "trust",
                "-E",
                "UTF8",
            ],
            check=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
        opts = f"-p {self.port} -h 127.0.0.1 -c unix_socket_directories="
        subprocess.run(
            [
                self.pg_ctl,
                "-D",
                str(self.data_dir),
                "-l",
                str(self.log_file),
                "-o",
                opts,
                "-w",
                "start",
            ],
            check=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
        self.started = True
        return f"postgresql+asyncpg://postgres@127.0.0.1:{self.port}/postgres"

    def stop(self) -> None:
        if self.started and self.pg_ctl:
            subprocess.run(
                [self.pg_ctl, "-D", str(self.data_dir), "-m", "immediate", "-w", "stop"],
                check=False,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
            )


@pytest.fixture(scope="module")
def isolated_pg_url(tmp_path_factory):
    pg_dir = tmp_path_factory.mktemp("cancel_race_pg")
    cluster = _LocalPgCluster(pg_dir)
    url = cluster.start()
    try:
        yield url
    finally:
        cluster.stop()


async def _reset_pg_tables(app) -> None:
    if not app.state.db.database_url.startswith("postgresql"):
        return
    table_names = ", ".join(t.name for t in reversed(Base.metadata.sorted_tables))
    async with app.state.db.engine.begin() as conn:
        await conn.execute(text(f"TRUNCATE TABLE {table_names} RESTART IDENTITY CASCADE"))
    from app.bootstrap import bootstrap_demo_if_empty

    await bootstrap_demo_if_empty(app.state.db)


async def _setup_sub(app, client: AsyncClient, *, username: str, device_id: str, wechat_id: str):
    login = await client.post("/api/v1/auth/dev-login", json={"username": username, "role": "user"})
    assert login.status_code == 200
    body = login.json()
    hdr = {"Authorization": f"Bearer {body['access_token']}"}
    user_id = body["user"]["id"]
    tenant_id = body["user"]["tenant_id"]

    async with app.state.db.session_factory() as session:
        session.add(
            Device(
                id=device_id,
                owner_user_id=user_id,
                tenant_id=tenant_id,
                pool_name="standard",
                token_hash=hash_secret(f"devtok_{device_id}"),
                model_name="TestPhone",
                status="idle",
            )
        )
        await session.commit()

    inst = await client.post(
        "/api/v1/services/wechat-cs/instances",
        headers=hdr,
        json={
            "account_label": "并发测试客服",
            "wechat_account_name": "并发测试微信号",
            "wechat_id": wechat_id,
            "wechat_clone_slot": "primary",
            "bound_device_id": device_id,
            "mode": "external_mcp",
            "external_reply_only": True,
        },
    )
    assert inst.status_code == 201
    return hdr, inst.json()["subscription"]["id"]


@pytest.mark.asyncio
async def test_pg_cancel_waits_for_inflight_poll_claim_and_returns_409(isolated_pg_url: str, monkeypatch):
    app = create_app(
        database_url=isolated_pg_url,
        redis_url="",
        bootstrap_demo=True,
        start_background_loops=False,
    )
    async with app.router.lifespan_context(app):
        await _reset_pg_tables(app)
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://127.0.0.1") as client:
            hdr, sub_id = await _setup_sub(
                app,
                client,
                username="race_owner_1",
                device_id="phone-race-1",
                wechat_id="wx_race_1",
            )
            dev_res = await client.post("/api/v1/services/wechat-cs/superbots/device", json={})
            assert dev_res.status_code == 200
            device_code = dev_res.json()["device_code"]
            user_code = dev_res.json()["user_code"]

            ap_res = await client.post(
                "/api/v1/services/wechat-cs/superbots/consent/approve",
                headers=hdr,
                json={"user_code": user_code, "subscription_id": sub_id},
            )
            assert ap_res.status_code == 200

            entered_consuming = asyncio.Event()
            orig_eval = superbots_svc.evaluate_subscription_eligibility

            async def _paused_eval(session, *, user, sub, exclude_auth_id="", now=None):
                if exclude_auth_id:
                    entered_consuming.set()
                    await asyncio.sleep(0.2)
                return await orig_eval(session, user=user, sub=sub, exclude_auth_id=exclude_auth_id, now=now)

            monkeypatch.setattr(superbots_svc, "evaluate_subscription_eligibility", _paused_eval)

            poll_task = asyncio.create_task(
                client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": device_code})
            )
            await entered_consuming.wait()
            cancel_task = asyncio.create_task(
                client.post("/api/v1/services/wechat-cs/superbots/cancel", json={"device_code": device_code})
            )
            poll_res, cancel_res = await asyncio.gather(poll_task, cancel_task)

            assert poll_res.status_code == 200
            poll_body = poll_res.json()
            assert poll_body["status"] == "approved"
            assert poll_body["channel_token"].startswith("tl_sb_")
            assert cancel_res.status_code == 409

            async with app.state.db.session_factory() as session:
                auth_row = (
                    await session.execute(
                        select(WeChatCsDeviceAuthorization).where(
                            WeChatCsDeviceAuthorization.device_code_hash == hash_secret(device_code)
                        )
                    )
                ).scalar_one()
                assert auth_row.status == "consumed"
                assert auth_row.claimed_at is not None

                grant_row = (
                    await session.execute(
                        select(WeChatCsChannelGrant).where(
                            WeChatCsChannelGrant.authorization_id == auth_row.id
                        )
                    )
                ).scalar_one()
                assert grant_row.token_hash == hash_secret(poll_body["channel_token"])
                assert grant_row.revoked_at is None


@pytest.mark.asyncio
async def test_pg_real_concurrent_poll_and_cancel_approved(isolated_pg_url: str):
    app = create_app(
        database_url=isolated_pg_url,
        redis_url="",
        bootstrap_demo=True,
        start_background_loops=False,
    )
    async with app.router.lifespan_context(app):
        await _reset_pg_tables(app)
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://127.0.0.1") as client:
            hdr, sub_id = await _setup_sub(
                app,
                client,
                username="race_owner_2",
                device_id="phone-race-2",
                wechat_id="wx_race_2",
            )
            for idx in range(6):
                dev_res = await client.post("/api/v1/services/wechat-cs/superbots/device", json={})
                assert dev_res.status_code == 200
                device_code = dev_res.json()["device_code"]
                user_code = dev_res.json()["user_code"]

                ap_res = await client.post(
                    "/api/v1/services/wechat-cs/superbots/consent/approve",
                    headers=hdr,
                    json={"user_code": user_code, "subscription_id": sub_id},
                )
                assert ap_res.status_code == 200

                poll_res, cancel_res = await asyncio.gather(
                    client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": device_code}),
                    client.post("/api/v1/services/wechat-cs/superbots/cancel", json={"device_code": device_code}),
                )

                assert poll_res.status_code == 200
                poll_body = poll_res.json()

                async with app.state.db.session_factory() as session:
                    auth_row = (
                        await session.execute(
                            select(WeChatCsDeviceAuthorization).where(
                                WeChatCsDeviceAuthorization.device_code_hash == hash_secret(device_code)
                            )
                        )
                    ).scalar_one()
                    grant_row = (
                        await session.execute(
                            select(WeChatCsChannelGrant).where(
                                WeChatCsChannelGrant.authorization_id == auth_row.id
                            )
                        )
                    ).scalar_one_or_none()

                if poll_body.get("status") == "approved":
                    assert poll_body["channel_token"].startswith("tl_sb_")
                    assert cancel_res.status_code == 409
                    assert auth_row.status == "consumed"
                    assert auth_row.claimed_at is not None
                    assert grant_row is not None
                    rev_res = await client.post(
                        "/api/v1/services/wechat-cs/superbots/revoke",
                        headers=hdr,
                        json={"subscription_id": sub_id},
                    )
                    assert rev_res.status_code == 200
                else:
                    assert poll_body == {"status": "expired"}, f"round {idx} unexpected poll_body={poll_body}"
                    assert cancel_res.status_code == 200
                    assert cancel_res.json() == {"ok": True, "status": "cancelled"}
                    assert auth_row.status == "cancelled"
                    assert auth_row.claimed_at is None
                    assert grant_row is None


@pytest.mark.asyncio
async def test_sqlite_cancel_approved_and_consumed_behavior(tmp_path: Path):
    db_path = tmp_path / "cancel_race_sqlite.db"
    app = create_app(
        database_url=f"sqlite+aiosqlite:///{db_path}",
        redis_url="",
        bootstrap_demo=True,
        start_background_loops=False,
    )
    async with app.router.lifespan_context(app):
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://127.0.0.1") as client:
            hdr, sub_id = await _setup_sub(
                app,
                client,
                username="sqlite_race_owner",
                device_id="phone-sqlite-1",
                wechat_id="wx_sqlite_1",
            )

            d1 = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            assert (
                await client.post(
                    "/api/v1/services/wechat-cs/superbots/consent/approve",
                    headers=hdr,
                    json={"user_code": d1["user_code"], "subscription_id": sub_id},
                )
            ).status_code == 200

            c1 = await client.post("/api/v1/services/wechat-cs/superbots/cancel", json={"device_code": d1["device_code"]})
            assert c1.status_code == 200
            assert c1.json() == {"ok": True, "status": "cancelled"}
            p1 = await client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": d1["device_code"]})
            assert p1.json() == {"status": "expired"}

            d2 = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            assert (
                await client.post(
                    "/api/v1/services/wechat-cs/superbots/consent/approve",
                    headers=hdr,
                    json={"user_code": d2["user_code"], "subscription_id": sub_id},
                )
            ).status_code == 200
            p2 = await client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": d2["device_code"]})
            assert p2.status_code == 200
            assert p2.json()["status"] == "approved"

            c2 = await client.post("/api/v1/services/wechat-cs/superbots/cancel", json={"device_code": d2["device_code"]})
            assert c2.status_code == 409

            async with app.state.db.session_factory() as session:
                auth_row = (
                    await session.execute(
                        select(WeChatCsDeviceAuthorization).where(
                            WeChatCsDeviceAuthorization.device_code_hash == hash_secret(d2["device_code"])
                        )
                    )
                ).scalar_one()
                assert auth_row.status == "consumed"
                assert auth_row.claimed_at is not None

            c_missing = await client.post("/api/v1/services/wechat-cs/superbots/cancel", json={"device_code": "tl_sbd_nonexistent"})
            assert c_missing.status_code == 404
