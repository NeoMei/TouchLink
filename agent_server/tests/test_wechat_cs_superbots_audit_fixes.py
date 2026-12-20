from __future__ import annotations

import asyncio
from datetime import timedelta
import logging
import os
from pathlib import Path
import shutil
import socket
import subprocess

import pytest
from httpx import ASGITransport, AsyncClient
from sqlalchemy import select, update

from app.core.security import hash_secret
from app.db.models import (
    Base,
    Device,
    ServiceSubscription,
    Tenant,
    User,
    WeChatCsChannelGrant,
    WeChatCsDeviceAuthorization,
    WeChatCsEventLog,
    utcnow,
)
from app.main import create_app
from app.services.wechat_cs_superbots import cleanup_stale_superbots_records

FORBIDDEN_TECH_TERMS = (
    "wechat_id",
    "wechat_account_name",
    "bound_device_id",
    "external_reply_only",
    "device_wechat",
    "wechat_clone_slot",
    "active_agent_session_id",
    "subscription_id",
    "binding_version",
    "channel_type",
    "JWT",
)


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
            [self.initdb, "-D", str(self.data_dir), "-U", "postgres", "-A", "trust", "-E", "UTF8"],
            check=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
        opts = f"-p {self.port} -h 127.0.0.1 -c unix_socket_directories="
        subprocess.run(
            [self.pg_ctl, "-D", str(self.data_dir), "-l", str(self.log_file), "-o", opts, "-w", "start"],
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
    pg_dir = tmp_path_factory.mktemp("audit_pg")
    cluster = _LocalPgCluster(pg_dir)
    url = cluster.start()
    try:
        yield url
    finally:
        cluster.stop()


def _make_pg_app(pg_url: str):
    return create_app(
        database_url=pg_url,
        redis_url="",
        bootstrap_demo=True,
        start_background_loops=False,
    )


async def _reset_pg_tables(app) -> None:
    from sqlalchemy import text

    table_names = ", ".join(t.name for t in reversed(Base.metadata.sorted_tables))
    async with app.state.db.engine.begin() as conn:
        await conn.execute(text(f"TRUNCATE TABLE {table_names} RESTART IDENTITY CASCADE"))
    from app.bootstrap import bootstrap_demo_if_empty

    await bootstrap_demo_if_empty(app.state.db)


async def _login_user(client: AsyncClient, username: str, role: str = "user") -> tuple[dict[str, str], str]:
    res = await client.post("/api/v1/auth/dev-login", json={"username": username, "role": role})
    assert res.status_code == 200
    data = res.json()
    return {"Authorization": f"Bearer {data['access_token']}"}, data["user"]["id"]


async def _create_device(
    app,
    device_id: str,
    *,
    owner_user_id: str | None = None,
    tenant_id: str | None = None,
    model_name: str = "TestPhone",
) -> None:
    async with app.state.db.session_factory() as session:
        session.add(
            Device(
                id=device_id,
                owner_user_id=owner_user_id,
                tenant_id=tenant_id,
                pool_name="standard",
                token_hash=hash_secret(f"devtok_{device_id}"),
                model_name=model_name,
                status="idle",
            )
        )
        await session.commit()


async def _create_cs_instance(
    client: AsyncClient,
    hdr: dict[str, str],
    *,
    account_label: str = "客服实例",
    wechat_account_name: str = "客服昵称",
    wechat_id: str = "wx_audit_01",
    wechat_clone_slot: str = "primary",
    bound_device_id: str = "",
    mode: str = "external_mcp",
    external_reply_only: bool = True,
) -> tuple[dict, str]:
    res = await client.post(
        "/api/v1/services/wechat-cs/instances",
        headers=hdr,
        json={
            "account_label": account_label,
            "wechat_account_name": wechat_account_name,
            "wechat_id": wechat_id,
            "wechat_clone_slot": wechat_clone_slot,
            "bound_device_id": bound_device_id,
            "mode": mode,
            "external_reply_only": external_reply_only,
        },
    )
    assert res.status_code == 201
    body = res.json()
    return body["subscription"], body["new_mcp_token"]


def _assert_no_tech_terms(text: str) -> None:
    for term in FORBIDDEN_TECH_TERMS:
        assert term not in text, f"Found technical term {term!r} in {text!r}"


@pytest.mark.asyncio
async def test_wechat_id_strict_no_nickname_fallback_across_all_stages(isolated_pg_url: str):
    app = _make_pg_app(isolated_pg_url)
    async with app.router.lifespan_context(app):
        await _reset_pg_tables(app)
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://127.0.0.1") as client:
            hdr, user_id = await _login_user(client, "wx_strict_user")
            await _create_device(app, "phone-wx-strict", owner_user_id=user_id)

            sub_only_nick, _ = await _create_cs_instance(
                client,
                hdr,
                account_label="仅昵称实例",
                wechat_account_name="小灵客服昵称",
                wechat_id="",
                bound_device_id="phone-wx-strict",
            )
            d1 = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            c1 = (await client.get(f"/api/v1/services/wechat-cs/superbots/consent?user_code={d1['user_code']}", headers=hdr)).json()
            inst1 = next(i for i in c1["instances"] if i["id"] == sub_only_nick["id"])
            assert inst1["eligible"] is False
            assert len(inst1["missing_fields"]) >= 1
            assert any("微信号" in m for m in inst1["missing_fields"])
            for m in inst1["missing_fields"]:
                _assert_no_tech_terms(m)

            ap1 = await client.post(
                "/api/v1/services/wechat-cs/superbots/consent/approve",
                headers=hdr,
                json={"user_code": d1["user_code"], "subscription_id": sub_only_nick["id"]},
            )
            assert ap1.status_code == 409
            assert "微信号" in ap1.json()["detail"]
            _assert_no_tech_terms(ap1.json()["detail"])

            for bad_id in ("wx_***", "wx...", "小灵昵称", "wx_", "wx", "none"):
                await client.put(
                    "/api/v1/services/wechat-cs/config",
                    headers=hdr,
                    json={"subscription_id": sub_only_nick["id"], "wechat_id": bad_id},
                )
                c_bad = (await client.get(f"/api/v1/services/wechat-cs/superbots/consent?user_code={d1['user_code']}", headers=hdr)).json()
                inst_bad = next(i for i in c_bad["instances"] if i["id"] == sub_only_nick["id"])
                assert inst_bad["eligible"] is False
                assert any("微信号" in m for m in inst_bad["missing_fields"])
                for m in inst_bad["missing_fields"]:
                    _assert_no_tech_terms(m)
                ap_bad = await client.post(
                    "/api/v1/services/wechat-cs/superbots/consent/approve",
                    headers=hdr,
                    json={"user_code": d1["user_code"], "subscription_id": sub_only_nick["id"]},
                )
                assert ap_bad.status_code == 409
                _assert_no_tech_terms(ap_bad.json()["detail"])

            await client.put(
                "/api/v1/services/wechat-cs/config",
                headers=hdr,
                json={"subscription_id": sub_only_nick["id"], "wechat_id": "wx_valid_01"},
            )
            ap_ok = await client.post(
                "/api/v1/services/wechat-cs/superbots/consent/approve",
                headers=hdr,
                json={"user_code": d1["user_code"], "subscription_id": sub_only_nick["id"]},
            )
            assert ap_ok.status_code == 200

            async with app.state.db.session_factory() as session:
                await session.execute(
                    update(ServiceSubscription)
                    .where(ServiceSubscription.id == sub_only_nick["id"])
                    .values(wechat_id="")
                )
                await session.commit()
            poll_after_clear = await client.post(
                "/api/v1/services/wechat-cs/superbots/poll",
                json={"device_code": d1["device_code"]},
            )
            assert poll_after_clear.status_code == 200
            assert poll_after_clear.json() == {"status": "expired"}

            d2 = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            async with app.state.db.session_factory() as session:
                await session.execute(
                    update(ServiceSubscription)
                    .where(ServiceSubscription.id == sub_only_nick["id"])
                    .values(wechat_id="wx_valid_02")
                )
                await session.commit()
            assert (
                await client.post(
                    "/api/v1/services/wechat-cs/superbots/consent/approve",
                    headers=hdr,
                    json={"user_code": d2["user_code"], "subscription_id": sub_only_nick["id"]},
                )
            ).status_code == 200
            tok = (
                await client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": d2["device_code"]})
            ).json()["channel_token"]
            assert (
                await client.get("/api/v1/services/wechat-cs/channel/status", headers={"Authorization": f"Bearer {tok}"})
            ).status_code == 200

            async with app.state.db.session_factory() as session:
                await session.execute(
                    update(ServiceSubscription)
                    .where(ServiceSubscription.id == sub_only_nick["id"])
                    .values(wechat_id="")
                )
                await session.commit()
            assert (
                await client.get("/api/v1/services/wechat-cs/channel/status", headers={"Authorization": f"Bearer {tok}"})
            ).status_code == 403
            assert (
                await client.get("/api/v1/services/wechat-cs/channel/status", headers={"Authorization": f"Bearer {tok}"})
            ).status_code == 401


@pytest.mark.asyncio
async def test_device_existence_and_user_permissions_consistent_across_all_stages(isolated_pg_url: str):
    app = _make_pg_app(isolated_pg_url)
    async with app.router.lifespan_context(app):
        await _reset_pg_tables(app)
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://127.0.0.1") as client:
            hdr_a, user_a = await _login_user(client, "dev_perm_a", role="user")
            hdr_b, user_b = await _login_user(client, "dev_perm_b", role="user")
            hdr_admin, admin_id = await _login_user(client, "dev_perm_admin", role="admin")

            async with app.state.db.session_factory() as session:
                ua = await session.get(User, user_a)
                ub = await session.get(User, user_b)
                assert ua is not None and ub is not None and ua.tenant_id == ub.tenant_id
                shared_tenant_id = ua.tenant_id
                other_tenant = Tenant(
                    code="other_t",
                    name="Other Tenant",
                    api_key_hash=hash_secret("tk_other_t"),
                    webhook_secret="wh_other_t",
                )
                session.add(other_tenant)
                await session.flush()
                other_tenant_id = other_tenant.id
                await session.commit()

            await _create_device(app, "phone-owned-a", owner_user_id=user_a, tenant_id=shared_tenant_id)
            await _create_device(app, "phone-owned-b-same-t", owner_user_id=user_b, tenant_id=shared_tenant_id)
            await _create_device(app, "phone-other-tenant-pool", owner_user_id=None, tenant_id=other_tenant_id)
            await _create_device(app, "phone-same-tenant-pool", owner_user_id=None, tenant_id=shared_tenant_id)
            await _create_device(app, "phone-global-pool", owner_user_id=None, tenant_id=None)

            sub_missing, _ = await _create_cs_instance(
                client, hdr_a, account_label="不存在设备", wechat_id="wx_dev_missing", bound_device_id="phone-does-not-exist"
            )
            sub_other_owner, _ = await _create_cs_instance(
                client, hdr_a, account_label="他人设备", wechat_id="wx_dev_other_u", bound_device_id=""
            )
            async with app.state.db.session_factory() as session:
                await session.execute(
                    update(ServiceSubscription)
                    .where(ServiceSubscription.id == sub_other_owner["id"])
                    .values(bound_device_id="phone-owned-b-same-t")
                )
                await session.commit()

            sub_other_t, _ = await _create_cs_instance(
                client, hdr_a, account_label="异团队设备", wechat_id="wx_dev_other_t", bound_device_id="phone-other-tenant-pool"
            )
            sub_same_t_pool, _ = await _create_cs_instance(
                client, hdr_a, account_label="同团队池设备", wechat_id="wx_dev_same_tp", bound_device_id="phone-same-tenant-pool"
            )
            sub_global_pool, _ = await _create_cs_instance(
                client, hdr_a, account_label="公共池设备", wechat_id="wx_dev_global", bound_device_id="phone-global-pool"
            )
            sub_own, _ = await _create_cs_instance(
                client, hdr_a, account_label="自有设备", wechat_id="wx_dev_own", bound_device_id="phone-owned-a"
            )

            d = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            ctx = (await client.get(f"/api/v1/services/wechat-cs/superbots/consent?user_code={d['user_code']}", headers=hdr_a)).json()
            by_id = {i["id"]: i for i in ctx["instances"]}

            assert by_id[sub_missing["id"]]["eligible"] is False
            assert by_id[sub_other_owner["id"]]["eligible"] is False
            assert by_id[sub_other_t["id"]]["eligible"] is False
            assert by_id[sub_same_t_pool["id"]]["eligible"] is True
            assert by_id[sub_global_pool["id"]]["eligible"] is True
            assert by_id[sub_own["id"]]["eligible"] is True

            for blocked_id in (sub_missing["id"], sub_other_owner["id"], sub_other_t["id"]):
                ap = await client.post(
                    "/api/v1/services/wechat-cs/superbots/consent/approve",
                    headers=hdr_a,
                    json={"user_code": d["user_code"], "subscription_id": blocked_id},
                )
                assert ap.status_code == 409
                _assert_no_tech_terms(ap.json()["detail"])

            assert (
                await client.post(
                    "/api/v1/services/wechat-cs/superbots/consent/approve",
                    headers=hdr_a,
                    json={"user_code": d["user_code"], "subscription_id": sub_own["id"]},
                )
            ).status_code == 200
            async with app.state.db.session_factory() as session:
                await session.execute(update(Device).where(Device.id == "phone-owned-a").values(owner_user_id=user_b))
                await session.commit()
            p_changed_owner = await client.post(
                "/api/v1/services/wechat-cs/superbots/poll",
                json={"device_code": d["device_code"]},
            )
            assert p_changed_owner.json() == {"status": "expired"}

            async with app.state.db.session_factory() as session:
                await session.execute(update(Device).where(Device.id == "phone-owned-a").values(owner_user_id=user_a))
                await session.commit()
            d2 = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            assert (
                await client.post(
                    "/api/v1/services/wechat-cs/superbots/consent/approve",
                    headers=hdr_a,
                    json={"user_code": d2["user_code"], "subscription_id": sub_own["id"]},
                )
            ).status_code == 200
            tok = (
                await client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": d2["device_code"]})
            ).json()["channel_token"]
            assert (
                await client.get("/api/v1/services/wechat-cs/channel/status", headers={"Authorization": f"Bearer {tok}"})
            ).status_code == 200

            async with app.state.db.session_factory() as session:
                dev = await session.get(Device, "phone-owned-a")
                assert dev is not None
                await session.delete(dev)
                await session.commit()
            assert (
                await client.get("/api/v1/services/wechat-cs/channel/status", headers={"Authorization": f"Bearer {tok}"})
            ).status_code == 403
            assert (
                await client.get("/api/v1/services/wechat-cs/channel/status", headers={"Authorization": f"Bearer {tok}"})
            ).status_code == 401

            sub_admin, _ = await _create_cs_instance(
                client,
                hdr_admin,
                account_label="管理员实例",
                wechat_id="wx_admin_01",
                wechat_clone_slot="clone",
                bound_device_id="phone-owned-b-same-t",
            )
            d_adm = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            assert (
                await client.post(
                    "/api/v1/services/wechat-cs/superbots/consent/approve",
                    headers=hdr_admin,
                    json={"user_code": d_adm["user_code"], "subscription_id": sub_admin["id"]},
                )
            ).status_code == 200
            tok_adm = (
                await client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": d_adm["device_code"]})
            ).json()["channel_token"]
            assert (
                await client.get("/api/v1/services/wechat-cs/channel/status", headers={"Authorization": f"Bearer {tok_adm}"})
            ).status_code == 200
            assert admin_id != user_b


@pytest.mark.asyncio
async def test_post_approval_revoke_occupancy_changes_and_concurrent_approvals_claims(isolated_pg_url: str):
    app = _make_pg_app(isolated_pg_url)
    async with app.router.lifespan_context(app):
        await _reset_pg_tables(app)
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://127.0.0.1") as client:
            hdr, user_id = await _login_user(client, "race_user")
            await _create_device(app, "phone-race-1", owner_user_id=user_id)
            sub, mcp_tok = await _create_cs_instance(
                client, hdr, account_label="并发占用实例", wechat_id="wx_race_01", bound_device_id="phone-race-1"
            )
            sub_id = sub["id"]

            d_rev = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            assert (
                await client.post(
                    "/api/v1/services/wechat-cs/superbots/consent/approve",
                    headers=hdr,
                    json={"user_code": d_rev["user_code"], "subscription_id": sub_id},
                )
            ).status_code == 200
            st_pending = (await client.get(f"/api/v1/services/wechat-cs/superbots/status?subscription_id={sub_id}", headers=hdr)).json()
            assert st_pending["authorized"] is False
            assert st_pending["pending_claim"] is True

            mcp_during_pending = await client.post(
                "/mcp/wechat-cs",
                headers={"Authorization": f"Bearer {mcp_tok}"},
                json={"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"clientInfo": {"name": "BlockedMcp"}}},
            )
            assert mcp_during_pending.status_code == 409

            rev_res = await client.post(
                "/api/v1/services/wechat-cs/superbots/revoke",
                headers=hdr,
                json={"subscription_id": sub_id},
            )
            assert rev_res.status_code == 200
            assert rev_res.json()["revoked_count"] >= 1
            assert (
                await client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": d_rev["device_code"]})
            ).json() == {"status": "expired"}

            st_after_rev = (await client.get(f"/api/v1/services/wechat-cs/superbots/status?subscription_id={sub_id}", headers=hdr)).json()
            assert st_after_rev["pending_claim"] is False
            assert st_after_rev["eligible"] is True

            d_a = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            d_b = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            ap_pair = await asyncio.gather(
                client.post(
                    "/api/v1/services/wechat-cs/superbots/consent/approve",
                    headers=hdr,
                    json={"user_code": d_a["user_code"], "subscription_id": sub_id},
                ),
                client.post(
                    "/api/v1/services/wechat-cs/superbots/consent/approve",
                    headers=hdr,
                    json={"user_code": d_b["user_code"], "subscription_id": sub_id},
                ),
            )
            codes = sorted(r.status_code for r in ap_pair)
            assert codes == [200, 409]
            winner_d = d_a if ap_pair[0].status_code == 200 else d_b
            loser_d = d_b if ap_pair[0].status_code == 200 else d_a
            assert (
                await client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": loser_d["device_code"]})
            ).json() == {"status": "pending"}

            poll_pair = await asyncio.gather(
                *[
                    client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": winner_d["device_code"]})
                    for _ in range(10)
                ]
            )
            wins = [r.json() for r in poll_pair if r.json().get("status") == "approved"]
            exps = [r.json() for r in poll_pair if r.json().get("status") == "expired"]
            assert len(wins) == 1
            assert len(exps) == 9
            sb_tok = wins[0]["channel_token"]

            async with app.state.db.session_factory() as session:
                await session.execute(
                    update(ServiceSubscription)
                    .where(ServiceSubscription.id == sub_id)
                    .values(active_agent_session_id="ags_intruder", active_agent_name="IntruderAgent")
                )
                await session.commit()
            assert (
                await client.get("/api/v1/services/wechat-cs/channel/status", headers={"Authorization": f"Bearer {sb_tok}"})
            ).status_code == 403
            assert (
                await client.get("/api/v1/services/wechat-cs/channel/status", headers={"Authorization": f"Bearer {sb_tok}"})
            ).status_code == 401

            d_occ = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            c_occ = (await client.get(f"/api/v1/services/wechat-cs/superbots/consent?user_code={d_occ['user_code']}", headers=hdr)).json()
            inst_occ = next(i for i in c_occ["instances"] if i["id"] == sub_id)
            assert inst_occ["eligible"] is False
            assert any("IntruderAgent" in m for m in inst_occ["missing_fields"])
            for m in inst_occ["missing_fields"]:
                _assert_no_tech_terms(m)


@pytest.mark.asyncio
async def test_expiry_zero_residue_original_binding_and_old_auths_unaffected(isolated_pg_url: str):
    app = _make_pg_app(isolated_pg_url)
    async with app.router.lifespan_context(app):
        await _reset_pg_tables(app)
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://127.0.0.1") as client:
            hdr, user_id = await _login_user(client, "preserve_user")
            await _create_device(app, "phone-pres-1", owner_user_id=user_id)
            await _create_device(app, "phone-pres-2", owner_user_id=user_id)

            sub_a, mcp_a = await _create_cs_instance(
                client, hdr, account_label="实例A", wechat_account_name="客服A", wechat_id="wx_pres_a", bound_device_id="phone-pres-1"
            )
            sub_b, mcp_b = await _create_cs_instance(
                client, hdr, account_label="实例B", wechat_account_name="客服B", wechat_id="wx_pres_b", bound_device_id="phone-pres-2"
            )

            d_a = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            assert (
                await client.post(
                    "/api/v1/services/wechat-cs/superbots/consent/approve",
                    headers=hdr,
                    json={"user_code": d_a["user_code"], "subscription_id": sub_a["id"]},
                )
            ).status_code == 200
            tok_a = (
                await client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": d_a["device_code"]})
            ).json()["channel_token"]

            async with app.state.db.session_factory() as session:
                sub_a_before = await session.get(ServiceSubscription, sub_a["id"])
                assert sub_a_before is not None
                orig_snapshot = (
                    sub_a_before.bound_device_id,
                    sub_a_before.wechat_account_name,
                    sub_a_before.wechat_id,
                    sub_a_before.wechat_clone_slot,
                    sub_a_before.binding_version,
                    sub_a_before.mcp_token_hash,
                )

            d_fail = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            assert (
                await client.post(
                    "/api/v1/services/wechat-cs/superbots/consent/approve",
                    headers=hdr,
                    json={"user_code": d_fail["user_code"], "subscription_id": sub_a["id"]},
                )
            ).status_code == 409
            assert (
                await client.post(
                    "/api/v1/services/wechat-cs/superbots/consent/deny",
                    headers=hdr,
                    json={"user_code": d_fail["user_code"]},
                )
            ).status_code == 200

            d_b_exp = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            assert (
                await client.post(
                    "/api/v1/services/wechat-cs/superbots/consent/approve",
                    headers=hdr,
                    json={"user_code": d_b_exp["user_code"], "subscription_id": sub_b["id"]},
                )
            ).status_code == 200
            async with app.state.db.session_factory() as session:
                await session.execute(
                    update(WeChatCsDeviceAuthorization)
                    .where(WeChatCsDeviceAuthorization.user_code == d_b_exp["user_code"])
                    .values(expires_at=utcnow() - timedelta(seconds=5))
                )
                await session.commit()

            st_b_after_exp = (
                await client.get(f"/api/v1/services/wechat-cs/superbots/status?subscription_id={sub_b['id']}", headers=hdr)
            ).json()
            assert st_b_after_exp["authorized"] is False
            assert st_b_after_exp["pending_claim"] is False
            assert st_b_after_exp["eligible"] is True

            mcp_b_res = await client.post(
                "/mcp/wechat-cs",
                headers={"Authorization": f"Bearer {mcp_b}"},
                json={"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"clientInfo": {"name": "McpAgentB"}}},
            )
            assert mcp_b_res.status_code == 200

            async with app.state.db.session_factory() as session:
                await session.execute(
                    update(WeChatCsDeviceAuthorization)
                    .where(WeChatCsDeviceAuthorization.user_code == d_b_exp["user_code"])
                    .values(expires_at=utcnow() - timedelta(hours=30))
                )
                await cleanup_stale_superbots_records(session)
                await session.commit()
                gone = (
                    await session.execute(
                        select(WeChatCsDeviceAuthorization).where(WeChatCsDeviceAuthorization.user_code == d_b_exp["user_code"])
                    )
                ).scalar_one_or_none()
                assert gone is None
                grant_b = (
                    await session.execute(
                        select(WeChatCsChannelGrant).where(WeChatCsChannelGrant.subscription_id == sub_b["id"])
                    )
                ).scalar_one_or_none()
                assert grant_b is None

            assert (
                await client.get("/api/v1/services/wechat-cs/channel/status", headers={"Authorization": f"Bearer {tok_a}"})
            ).status_code == 200
            assert (
                await client.get("/api/v1/services/wechat-cs/channel/status", headers={"Authorization": f"Bearer {mcp_a}"})
            ).status_code == 200

            async with app.state.db.session_factory() as session:
                sub_a_after = await session.get(ServiceSubscription, sub_a["id"])
                assert sub_a_after is not None
                assert (
                    sub_a_after.bound_device_id,
                    sub_a_after.wechat_account_name,
                    sub_a_after.wechat_id,
                    sub_a_after.wechat_clone_slot,
                    sub_a_after.binding_version,
                    sub_a_after.mcp_token_hash,
                ) == orig_snapshot


@pytest.mark.asyncio
async def test_logs_urls_no_secrets_and_no_device_code_echo(isolated_pg_url: str, caplog):
    app = _make_pg_app(isolated_pg_url)
    caplog.set_level(logging.DEBUG)
    async with app.router.lifespan_context(app):
        await _reset_pg_tables(app)
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://127.0.0.1") as client:
            hdr, user_id = await _login_user(client, "sec_user")
            await _create_device(app, "phone-sec-1", owner_user_id=user_id)
            sub, mcp_tok = await _create_cs_instance(
                client, hdr, account_label="安全审计实例", wechat_id="wx_sec_01", bound_device_id="phone-sec-1"
            )

            dev = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            device_code = dev["device_code"]
            user_code = dev["user_code"]

            p1 = await client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": device_code})
            assert device_code not in p1.text

            echo_check = await client.get(
                f"/api/v1/services/wechat-cs/superbots/consent?user_code={device_code}",
                headers=hdr,
            )
            assert echo_check.status_code == 200
            assert echo_check.json()["found"] is False
            assert echo_check.json()["user_code"] == ""
            assert device_code not in echo_check.text

            c_ok = await client.get(f"/api/v1/services/wechat-cs/superbots/consent?user_code={user_code}", headers=hdr)
            c_body = c_ok.json()
            assert device_code not in c_ok.text
            for p in c_body["permissions"] + c_body["excluded_permissions"]:
                _assert_no_tech_terms(p)

            ap = await client.post(
                "/api/v1/services/wechat-cs/superbots/consent/approve",
                headers=hdr,
                json={"user_code": user_code, "subscription_id": sub["id"]},
            )
            assert ap.status_code == 200
            assert device_code not in ap.text
            assert "channel_token" not in ap.text

            p2 = await client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": device_code})
            channel_token = p2.json()["channel_token"]
            assert device_code not in p2.text

            sb_st = await client.get(f"/api/v1/services/wechat-cs/superbots/status?subscription_id={sub['id']}", headers=hdr)
            assert channel_token not in sb_st.text
            assert device_code not in sb_st.text
            assert mcp_tok not in sb_st.text

            ch_st = await client.get("/api/v1/services/wechat-cs/channel/status", headers={"Authorization": f"Bearer {channel_token}"})
            assert channel_token not in ch_st.text
            assert device_code not in ch_st.text
            assert mcp_tok not in ch_st.text

            rev = await client.post("/api/v1/services/wechat-cs/superbots/revoke", headers=hdr, json={"subscription_id": sub["id"]})
            assert rev.status_code == 200
            assert channel_token not in rev.text
            assert device_code not in rev.text

            logs_res = await client.get(f"/api/v1/services/wechat-cs/logs?subscription_id={sub['id']}", headers=hdr)
            assert logs_res.status_code == 200
            assert channel_token not in logs_res.text
            assert device_code not in logs_res.text
            assert mcp_tok not in logs_res.text

            async with app.state.db.session_factory() as session:
                rows = list(
                    (await session.execute(select(WeChatCsEventLog).where(WeChatCsEventLog.subscription_id == sub["id"]))).scalars().all()
                )
                for row in rows:
                    combined = f"{row.incoming_text or ''} {row.reply_text or ''} {row.action_detail or ''}"
                    assert channel_token not in combined
                    assert device_code not in combined
                    assert mcp_tok not in combined

            for rec in caplog.records:
                if rec.name.startswith("httpx"):
                    continue
                msg = rec.getMessage()
                assert channel_token not in msg
                assert device_code not in msg
                assert mcp_tok not in msg

            from app.services.unihub_client import UniHubClient

            class _FakeUniHub(UniHubClient):
                @property
                def is_web_sso_configured(self) -> bool:
                    return True

                def build_web_login_url(self, *, state: str, intent: str = "login", ref: str = "") -> str:
                    return f"https://unihub.example/login?state={state}"

                async def exchange_web_code(self, *, code: str) -> dict:
                    return {"userId": "uh-sec-1", "registrationEmail": "sec@example.com"}

            app.state.unihub = _FakeUniHub()
            bad_redir = await client.get(
                "/api/v1/auth/unihub/login-url",
                params={"return_to": "//evil.example/steal?token=leak"},
            )
            assert bad_redir.status_code == 200
            cb_bad = await client.get(
                f"/api/v1/auth/unihub/callback?code=fake&state={bad_redir.json()['state']}",
                follow_redirects=False,
            )
            assert cb_bad.status_code == 302
            assert cb_bad.headers["location"].startswith("/console?")
            assert "evil.example" not in cb_bad.headers["location"]

            dirty_ret = await client.get(
                "/api/v1/auth/unihub/login-url",
                params={
                    "return_to": f"/console?section=wechat_cs&superbots_code={user_code}&device_code={device_code}&channel_token={channel_token}"
                },
            )
            assert device_code not in dirty_ret.json()["login_url"]
            assert channel_token not in dirty_ret.json()["login_url"]
            cb_clean = await client.get(
                f"/api/v1/auth/unihub/callback?code=fake&state={dirty_ret.json()['state']}",
                follow_redirects=False,
            )
            assert cb_clean.status_code == 302
            loc = cb_clean.headers["location"]
            assert f"superbots_code={user_code}" in loc
            assert device_code not in loc
            assert channel_token not in loc


@pytest.mark.asyncio
async def test_subscription_and_mode_consistency_across_all_stages(isolated_pg_url: str):
    app = _make_pg_app(isolated_pg_url)
    async with app.router.lifespan_context(app):
        await _reset_pg_tables(app)
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://127.0.0.1") as client:
            hdr, user_id = await _login_user(client, "sub_cons_user")
            await _create_device(app, "phone-sub-cons", owner_user_id=user_id)
            sub, _ = await _create_cs_instance(
                client,
                hdr,
                account_label="一致性检查实例",
                wechat_id="wx_cons_01",
                bound_device_id="phone-sub-cons",
                mode="external_mcp",
                external_reply_only=True,
            )
            sub_id = sub["id"]

            mutations = [
                {"mode": "official_agent", "external_reply_only": False},
                {"mode": "hybrid", "external_reply_only": False},
                {"status": "paused"},
                {"expires_at": utcnow() - timedelta(minutes=1)},
                {"channel_type": "wecom_kf"},
                {"wechat_clone_slot": "invalid"},
            ]
            d_base = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
            for mut in mutations:
                async with app.state.db.session_factory() as session:
                    await session.execute(
                        update(ServiceSubscription).where(ServiceSubscription.id == sub_id).values(**mut)
                    )
                    await session.commit()

                ctx = (
                    await client.get(
                        f"/api/v1/services/wechat-cs/superbots/consent?user_code={d_base['user_code']}",
                        headers=hdr,
                    )
                ).json()
                inst = next(i for i in ctx["instances"] if i["id"] == sub_id)
                assert inst["eligible"] is False
                for m in inst["missing_fields"]:
                    _assert_no_tech_terms(m)

                ap = await client.post(
                    "/api/v1/services/wechat-cs/superbots/consent/approve",
                    headers=hdr,
                    json={"user_code": d_base["user_code"], "subscription_id": sub_id},
                )
                assert ap.status_code == 409
                _assert_no_tech_terms(ap.json()["detail"])

                async with app.state.db.session_factory() as session:
                    await session.execute(
                        update(ServiceSubscription)
                        .where(ServiceSubscription.id == sub_id)
                        .values(
                            mode="external_mcp",
                            external_reply_only=True,
                            status="active",
                            expires_at=utcnow() + timedelta(days=7),
                            channel_type="device_wechat",
                            wechat_clone_slot="primary",
                        )
                    )
                    await session.commit()

            for mut in mutations:
                d_poll = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
                assert (
                    await client.post(
                        "/api/v1/services/wechat-cs/superbots/consent/approve",
                        headers=hdr,
                        json={"user_code": d_poll["user_code"], "subscription_id": sub_id},
                    )
                ).status_code == 200
                async with app.state.db.session_factory() as session:
                    await session.execute(
                        update(ServiceSubscription).where(ServiceSubscription.id == sub_id).values(**mut)
                    )
                    await session.commit()
                p_res = await client.post(
                    "/api/v1/services/wechat-cs/superbots/poll",
                    json={"device_code": d_poll["device_code"]},
                )
                assert p_res.json() == {"status": "expired"}

                async with app.state.db.session_factory() as session:
                    await session.execute(
                        update(ServiceSubscription)
                        .where(ServiceSubscription.id == sub_id)
                        .values(
                            mode="external_mcp",
                            external_reply_only=True,
                            status="active",
                            expires_at=utcnow() + timedelta(days=7),
                            channel_type="device_wechat",
                            wechat_clone_slot="primary",
                        )
                    )
                    await session.commit()

                d_use = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
                assert (
                    await client.post(
                        "/api/v1/services/wechat-cs/superbots/consent/approve",
                        headers=hdr,
                        json={"user_code": d_use["user_code"], "subscription_id": sub_id},
                    )
                ).status_code == 200
                tok = (
                    await client.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": d_use["device_code"]})
                ).json()["channel_token"]

                async with app.state.db.session_factory() as session:
                    await session.execute(
                        update(ServiceSubscription).where(ServiceSubscription.id == sub_id).values(**mut)
                    )
                    await session.commit()
                assert (
                    await client.get("/api/v1/services/wechat-cs/channel/status", headers={"Authorization": f"Bearer {tok}"})
                ).status_code == 403
                assert (
                    await client.get("/api/v1/services/wechat-cs/channel/status", headers={"Authorization": f"Bearer {tok}"})
                ).status_code == 401

                async with app.state.db.session_factory() as session:
                    await session.execute(
                        update(ServiceSubscription)
                        .where(ServiceSubscription.id == sub_id)
                        .values(
                            mode="external_mcp",
                            external_reply_only=True,
                            status="active",
                            expires_at=utcnow() + timedelta(days=7),
                            channel_type="device_wechat",
                            wechat_clone_slot="primary",
                        )
                    )
                    await session.commit()
