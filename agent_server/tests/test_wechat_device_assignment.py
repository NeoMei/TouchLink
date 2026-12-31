from __future__ import annotations

from datetime import timedelta
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import threading
import time

import httpx
import pytest
import uvicorn
import websockets
from sqlalchemy import select, update

from app.core.security import hash_secret
from app.db.models import (
    Base,
    Device,
    ServiceSubscription,
    Tenant,
    User,
    WeChatCsEventLog,
    WeChatCsManagedDeviceAssignment,
    utcnow,
)
from app.db.session import DatabaseManager
from app.main import create_app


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
    pg_dir = tmp_path_factory.mktemp("assign_pg")
    cluster = _LocalPgCluster(pg_dir)
    url = cluster.start()
    try:
        yield url
    finally:
        cluster.stop()


@pytest.fixture
def live_pg_server(isolated_pg_url: str):
    port = _free_port()
    app = create_app(
        database_url=isolated_pg_url,
        redis_url="",
        bootstrap_demo=True,
        start_background_loops=False,
    )
    config = uvicorn.Config(app, host="127.0.0.1", port=port, log_level="warning", workers=1)
    server = uvicorn.Server(config)
    thread = threading.Thread(target=server.run, daemon=True)
    thread.start()

    deadline = time.time() + 12.0
    while time.time() < deadline:
        try:
            r = httpx.get(f"http://127.0.0.1:{port}/healthz", timeout=1.0)
            if r.status_code == 200:
                break
        except Exception:
            time.sleep(0.1)
    else:
        raise RuntimeError("Live PG server failed to start")

    yield {
        "pg_url": isolated_pg_url,
        "base_url": f"http://127.0.0.1:{port}",
        "ws_url": f"ws://127.0.0.1:{port}/ws/v1/device",
    }

    server.should_exit = True
    thread.join(timeout=5.0)


async def _reset_pg_tables(db: DatabaseManager) -> None:
    from sqlalchemy import text

    table_names = ", ".join(t.name for t in reversed(Base.metadata.sorted_tables))
    async with db.engine.begin() as conn:
        await conn.execute(text(f"TRUNCATE TABLE {table_names} RESTART IDENTITY CASCADE"))
    from app.bootstrap import bootstrap_demo_if_empty

    await bootstrap_demo_if_empty(db)


async def _login_user(client: httpx.AsyncClient, username: str, role: str = "tenant_ops") -> tuple[dict[str, str], str]:
    res = await client.post("/api/v1/auth/dev-login", json={"username": username, "role": role})
    assert res.status_code == 200
    data = res.json()
    return {"Authorization": f"Bearer {data['access_token']}"}, data["user"]["id"]


async def _create_device(
    db: DatabaseManager,
    device_id: str,
    *,
    owner_user_id: str | None = None,
    tenant_id: str | None = None,
    device_type: str = "phone",
    pool_name: str = "standard",
    model_name: str = "TestPhone",
    capabilities: list[str] | None = None,
) -> str:
    tok = f"devtok_{device_id}_secret"
    async with db.session_factory() as session:
        session.add(
            Device(
                id=device_id,
                owner_user_id=owner_user_id,
                tenant_id=tenant_id,
                device_type=device_type,
                pool_name=pool_name,
                token_hash=hash_secret(tok),
                model_name=model_name,
                android_api=34 if device_type == "phone" else 0,
                capabilities=capabilities if capabilities is not None else (["intent", "a11y", "wechat_managed_profile_v1"] if device_type == "phone" else ["standalone_hw"]),
                status="idle",
            )
        )
        await session.commit()
    return tok


async def _create_cs_instance(
    client: httpx.AsyncClient,
    hdr: dict[str, str],
    *,
    account_label: str = "客服主号",
    wechat_account_name: str = "灵指客服小助手",
    wechat_id: str = "wx_assign_main_01",
    wechat_clone_slot: str = "primary",
    bound_device_id: str = "",
    mode: str = "external_mcp",
    external_reply_only: bool = True,
) -> dict:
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
    assert res.status_code == 201, res.text
    return res.json()["subscription"]


async def _grant_superbots(client: httpx.AsyncClient, hdr: dict[str, str], sub_id: str) -> str:
    dev_auth = (await client.post("/api/v1/services/wechat-cs/superbots/device", json={})).json()
    ap = await client.post(
        "/api/v1/services/wechat-cs/superbots/consent/approve",
        headers=hdr,
        json={"user_code": dev_auth["user_code"], "subscription_id": sub_id},
    )
    assert ap.status_code == 200, ap.text
    poll = await client.post(
        "/api/v1/services/wechat-cs/superbots/poll",
        json={"device_code": dev_auth["device_code"]},
    )
    assert poll.status_code == 200, poll.text
    body = poll.json()
    assert body["status"] == "approved"
    return body["channel_token"]


async def _ws_register(
    ws_url: str,
    device_id: str,
    token: str,
    *,
    capabilities: list[str] | None = None,
    device_type: str = "phone",
    model: str = "TestPhone",
    android_api: int = 34,
    pool_name: str = "standard",
    register_device_id_param: str | None = None,
):
    ws = await websockets.connect(
        f"{ws_url}?device_id={device_id}",
        additional_headers={"Authorization": f"Bearer {token}"},
    )
    await ws.send(
        json.dumps(
            {
                "jsonrpc": "2.0",
                "id": "reg-1",
                "method": "device.register",
                "params": {
                    "device_id": register_device_id_param or device_id,
                    "device_type": device_type,
                    "pool_name": pool_name,
                    "model": model,
                    "android_api": android_api,
                    "capabilities": capabilities if capabilities is not None else ["intent", "a11y", "wechat_managed_profile_v1"],
                    "protocol_version": "1.1",
                },
            }
        )
    )
    ack = json.loads(await ws.recv())
    return ws, ack


@pytest.mark.asyncio
async def test_pg_http_ws_managed_device_assignment_e2e_and_invalidation(live_pg_server):
    base_url = live_pg_server["base_url"]
    ws_url = live_pg_server["ws_url"]
    db = DatabaseManager(live_pg_server["pg_url"])
    try:
        await _reset_pg_tables(db)

        async with httpx.AsyncClient(base_url=base_url) as client:
            hdr_a, user_a = await _login_user(client, "assign_owner_a", role="tenant_ops")
            hdr_other, _ = await _login_user(client, "assign_other_u", role="tenant_ops")
            hdr_admin, _ = await _login_user(client, "assign_sys_admin", role="admin")

            tok_a = await _create_device(db, "phone-assign-a1", owner_user_id=user_a)
            sub_a = await _create_cs_instance(
                client,
                hdr_a,
                account_label="华东售前主号",
                wechat_account_name="华东小灵",
                wechat_id="wx_assign_e2e_01",
                bound_device_id="phone-assign-a1",
            )

            st_before_grant = (
                await client.get(
                    f"/api/v1/services/wechat-cs/managed-device/status?subscription_id={sub_a['id']}",
                    headers=hdr_a,
                )
            ).json()
            assert st_before_grant["eligible"] is False
            assert st_before_grant["enabled"] is False
            assert any(b["code"] == "SUPERBOTS_GRANT_REQUIRED" for b in st_before_grant["blockers"])

            sb_token = await _grant_superbots(client, hdr_a, sub_a["id"])

            st_ready = (
                await client.get(
                    f"/api/v1/services/wechat-cs/managed-device/status?subscription_id={sub_a['id']}",
                    headers=hdr_a,
                )
            ).json()
            assert st_ready["eligible"] is True
            assert st_ready["enabled"] is False

            no_confirm = await client.post(
                "/api/v1/services/wechat-cs/managed-device/enable",
                headers=hdr_a,
                json={"subscription_id": sub_a["id"], "confirm_primary_only": False},
            )
            assert no_confirm.status_code == 400

            for foreign_hdr in (hdr_other, hdr_admin):
                assert (
                    await client.get(
                        f"/api/v1/services/wechat-cs/managed-device/status?subscription_id={sub_a['id']}",
                        headers=foreign_hdr,
                    )
                ).status_code == 403
                assert (
                    await client.post(
                        "/api/v1/services/wechat-cs/managed-device/enable",
                        headers=foreign_hdr,
                        json={"subscription_id": sub_a["id"], "confirm_primary_only": True},
                    )
                ).status_code == 403
                assert (
                    await client.post(
                        "/api/v1/services/wechat-cs/managed-device/disable",
                        headers=foreign_hdr,
                        json={"subscription_id": sub_a["id"]},
                    )
                ).status_code == 403

            enabled_res = await client.post(
                "/api/v1/services/wechat-cs/managed-device/enable",
                headers=hdr_a,
                json={"subscription_id": sub_a["id"], "confirm_primary_only": True},
            )
            assert enabled_res.status_code == 200, enabled_res.text
            enabled_body = enabled_res.json()
            assert enabled_body["enabled"] is True
            assert enabled_body["assignment"]["device_id"] == "phone-assign-a1"
            assert enabled_body["assignment"]["wechat_clone_slot"] == "primary"
            assert enabled_body["assignment"]["wechat_id"] == "wx_assign_e2e_01"
            assert enabled_body["assignment"]["binding_version"] == 1

            cfg_inject = await client.put(
                "/api/v1/services/wechat-cs/config",
                headers=hdr_a,
                json={
                    "subscription_id": sub_a["id"],
                    "channel_config": {"managed_device_profile": {"enabled": False}},
                },
            )
            assert cfg_inject.status_code == 200
            assert cfg_inject.json()["subscription"]["channel_config"] == {}

            assert (
                await client.get(
                    "/api/v1/services/wechat-cs/channel/status",
                    headers={"Authorization": f"Bearer {sb_token}"},
                )
            ).status_code == 200

            async with db.session_factory() as session:
                logs = list(
                    (
                        await session.execute(
                            select(WeChatCsEventLog).where(
                                WeChatCsEventLog.subscription_id == sub_a["id"],
                                WeChatCsEventLog.action_taken == "managed_device_sync_enabled",
                            )
                        )
                    ).scalars().all()
                )
                assert len(logs) == 1
                assert logs[0].redacted is True
                assert "wx_assign_e2e_01" not in logs[0].action_detail
                assert "wx_" not in logs[0].action_detail
                assert "微信号" not in logs[0].action_detail
                assert sb_token not in logs[0].action_detail
                assert st_ready["sync_notice"] == "只把当前客服微信的资料同步给绑定手机，不共享个人账号或登录凭据。"

            ws, reg_ack = await _ws_register(ws_url, "phone-assign-a1", tok_a)
            try:
                assert reg_ack["result"]["ok"] is True
                profile = reg_ack["result"]["wechat_managed_profile"]
                assert profile["reconcile_epoch"].startswith("v1:")
                assert isinstance(profile["needs_unread_reconcile"], bool)
                assert {k: v for k, v in profile.items() if k not in ("needs_unread_reconcile", "reconcile_epoch")} == {
                    "enabled": True,
                    "device_id": "phone-assign-a1",
                    "subscription_id": sub_a["id"],
                    "binding_version": 1,
                    "wechat_clone_slot": "primary",
                    "wechat_id": "wx_assign_e2e_01",
                    "wechat_account_name": "华东小灵",
                }
                assert set(profile.keys()) == {
                    "enabled",
                    "device_id",
                    "subscription_id",
                    "binding_version",
                    "wechat_clone_slot",
                    "wechat_id",
                    "wechat_account_name",
                    "needs_unread_reconcile",
                    "reconcile_epoch",
                }
                for forbidden in ("token", "email", "phone", "username", "user_id", "grant_id", "password"):
                    assert forbidden not in profile

                await ws.send(
                    json.dumps(
                        {
                            "jsonrpc": "2.0",
                            "id": "hb-1",
                            "method": "device.heartbeat",
                            "params": {"foreground_pkg": "com.tencent.mm", "phone_battery": 88},
                        }
                    )
                )
                hb_ack = json.loads(await ws.recv())
                assert hb_ack["id"] == "hb-1"
                assert hb_ack["result"]["wechat_managed_profile"] == profile

                await ws.send(
                    json.dumps(
                        {
                            "jsonrpc": "2.0",
                            "method": "device.heartbeat",
                            "params": {"foreground_pkg": "com.tencent.mm", "phone_battery": 87},
                        }
                    )
                )
                await ws.send(json.dumps({"jsonrpc": "2.0", "id": "ping-1", "method": "device.ping", "params": {}}))
                ping_ack = json.loads(await ws.recv())
                assert ping_ack["id"] == "ping-1"

                await ws.send(json.dumps({"jsonrpc": "2.0", "id": "mp-1", "method": "wechat.managedProfile", "params": {}}))
                mp_ack = json.loads(await ws.recv())
                assert mp_ack["id"] == "mp-1"
                assert mp_ack["result"]["wechat_managed_profile"] == profile

                dis_res = await client.post(
                    "/api/v1/services/wechat-cs/managed-device/disable",
                    headers=hdr_a,
                    json={"subscription_id": sub_a["id"]},
                )
                assert dis_res.status_code == 200
                assert dis_res.json()["enabled"] is False

                await ws.send(json.dumps({"jsonrpc": "2.0", "id": "mp-2", "method": "wechat.managedProfile", "params": {}}))
                mp2 = json.loads(await ws.recv())
                assert mp2["result"]["wechat_managed_profile"] == {"enabled": False}

                await ws.send(
                    json.dumps(
                        {
                            "jsonrpc": "2.0",
                            "id": "hb-2",
                            "method": "device.heartbeat",
                            "params": {"phone_battery": 86},
                        }
                    )
                )
                hb2 = json.loads(await ws.recv())
                assert hb2["result"]["wechat_managed_profile"] == {"enabled": False}
            finally:
                await ws.close()

            ws_legacy, reg_legacy = await _ws_register(
                ws_url,
                "phone-assign-a1",
                tok_a,
                capabilities=["intent", "a11y"],
            )
            try:
                assert reg_legacy["result"]["ok"] is True
                assert "wechat_managed_profile" not in reg_legacy["result"]
                await ws_legacy.send(
                    json.dumps({"jsonrpc": "2.0", "id": "hb-leg", "method": "device.heartbeat", "params": {"phone_battery": 90}})
                )
                hb_leg = json.loads(await ws_legacy.recv())
                assert hb_leg["result"] == {"ok": True}
                await ws_legacy.send(
                    json.dumps({"jsonrpc": "2.0", "id": "mp-leg", "method": "wechat.managedProfile", "params": {}})
                )
                mp_leg = json.loads(await ws_legacy.recv())
                assert mp_leg["result"]["wechat_managed_profile"] == {"enabled": False}
            finally:
                await ws_legacy.close()

            st_legacy = (
                await client.get(
                    f"/api/v1/services/wechat-cs/managed-device/status?subscription_id={sub_a['id']}",
                    headers=hdr_a,
                )
            ).json()
            assert st_legacy["eligible"] is False
            assert any(
                b["code"] == "DEVICE_CAPABILITY_UNSUPPORTED"
                and "更新" in b["message"]
                and "重新接入" in b["message"]
                for b in st_legacy["blockers"]
            )
            en_legacy = await client.post(
                "/api/v1/services/wechat-cs/managed-device/enable",
                headers=hdr_a,
                json={"subscription_id": sub_a["id"], "confirm_primary_only": True},
            )
            assert en_legacy.status_code == 409
            assert "更新" in en_legacy.json()["detail"]
            assert "重新接入" in en_legacy.json()["detail"]

            dis_legacy = await client.post(
                "/api/v1/services/wechat-cs/managed-device/disable",
                headers=hdr_a,
                json={"subscription_id": sub_a["id"]},
            )
            assert dis_legacy.status_code == 200
            assert dis_legacy.json()["enabled"] is False

            ws_upgraded, reg_upgraded = await _ws_register(ws_url, "phone-assign-a1", tok_a)
            try:
                assert reg_upgraded["result"]["ok"] is True
            finally:
                await ws_upgraded.close()

            assert (
                await client.post(
                    "/api/v1/services/wechat-cs/managed-device/enable",
                    headers=hdr_a,
                    json={"subscription_id": sub_a["id"], "confirm_primary_only": True},
                )
            ).status_code == 200
            assert (
                await client.post(
                    "/api/v1/services/wechat-cs/superbots/revoke",
                    headers=hdr_a,
                    json={"subscription_id": sub_a["id"]},
                )
            ).status_code == 200
            ws2, reg2 = await _ws_register(ws_url, "phone-assign-a1", tok_a)
            try:
                assert reg2["result"]["wechat_managed_profile"] == {"enabled": False}
            finally:
                await ws2.close()

            _ = await _grant_superbots(client, hdr_a, sub_a["id"])
            st_after_regrant = (
                await client.get(
                    f"/api/v1/services/wechat-cs/managed-device/status?subscription_id={sub_a['id']}",
                    headers=hdr_a,
                )
            ).json()
            assert st_after_regrant["enabled"] is False
            assert st_after_regrant["eligible"] is True

            assert (
                await client.post(
                    "/api/v1/services/wechat-cs/managed-device/enable",
                    headers=hdr_a,
                    json={"subscription_id": sub_a["id"], "confirm_primary_only": True},
                )
            ).status_code == 200
            await client.put(
                "/api/v1/services/wechat-cs/config",
                headers=hdr_a,
                json={"subscription_id": sub_a["id"], "wechat_id": "wx_assign_e2e_02"},
            )
            ws3, reg3 = await _ws_register(ws_url, "phone-assign-a1", tok_a)
            try:
                assert reg3["result"]["wechat_managed_profile"] == {"enabled": False}
            finally:
                await ws3.close()

            _ = await _grant_superbots(client, hdr_a, sub_a["id"])
            assert (
                await client.post(
                    "/api/v1/services/wechat-cs/managed-device/enable",
                    headers=hdr_a,
                    json={"subscription_id": sub_a["id"], "confirm_primary_only": True},
                )
            ).status_code == 200
            async with db.session_factory() as session:
                await session.execute(
                    update(ServiceSubscription)
                    .where(ServiceSubscription.id == sub_a["id"])
                    .values(expires_at=utcnow() - timedelta(minutes=5))
                )
                await session.commit()
            ws4, reg4 = await _ws_register(ws_url, "phone-assign-a1", tok_a)
            try:
                assert reg4["result"]["wechat_managed_profile"] == {"enabled": False}
            finally:
                await ws4.close()

            async with db.session_factory() as session:
                await session.execute(
                    update(ServiceSubscription)
                    .where(ServiceSubscription.id == sub_a["id"])
                    .values(expires_at=utcnow() + timedelta(days=7))
                )
                await session.commit()
            _ = await _grant_superbots(client, hdr_a, sub_a["id"])
            assert (
                await client.post(
                    "/api/v1/services/wechat-cs/managed-device/enable",
                    headers=hdr_a,
                    json={"subscription_id": sub_a["id"], "confirm_primary_only": True},
                )
            ).status_code == 200
            async with db.session_factory() as session:
                await session.execute(
                    update(ServiceSubscription)
                    .where(ServiceSubscription.id == sub_a["id"])
                    .values(binding_version=99)
                )
                await session.commit()
            ws5, reg5 = await _ws_register(ws_url, "phone-assign-a1", tok_a)
            try:
                assert reg5["result"]["wechat_managed_profile"] == {"enabled": False}
            finally:
                await ws5.close()
    finally:
        await db.close()


@pytest.mark.asyncio
async def test_pg_eligibility_rejections_and_ws_scope_isolation(live_pg_server):
    base_url = live_pg_server["base_url"]
    ws_url = live_pg_server["ws_url"]
    db = DatabaseManager(live_pg_server["pg_url"])
    try:
        await _reset_pg_tables(db)

        async with httpx.AsyncClient(base_url=base_url) as client:
            hdr_a, user_a = await _login_user(client, "scope_owner_a", role="tenant_ops")
            hdr_b, user_b = await _login_user(client, "scope_owner_b", role="tenant_ops")

            async with db.session_factory() as session:
                ua = await session.get(User, user_a)
                assert ua is not None
                other_tenant = Tenant(
                    code="other_assign_t",
                    name="Other Assign Tenant",
                    api_key_hash=hash_secret("tk_other_assign_t"),
                    webhook_secret="wh_other_assign_t",
                )
                session.add(other_tenant)
                await session.flush()
                other_tenant_id = other_tenant.id
                await session.commit()

            tok_a = await _create_device(db, "phone-scope-a", owner_user_id=user_a)
            tok_b = await _create_device(db, "phone-scope-b", owner_user_id=user_b)
            tok_esp = await _create_device(
                db,
                "esp32-scope-a",
                owner_user_id=user_a,
                device_type="esp32",
                pool_name="clean_hw",
                model_name="TouchLink-ESP32-S3",
            )
            tok_shared = await _create_device(db, "phone-shared-pool", owner_user_id=None, pool_name="shared")
            await _create_device(db, "phone-other-tenant", owner_user_id=user_a, tenant_id=other_tenant_id)
            tok_a_clone = await _create_device(db, "phone-clone-a", owner_user_id=user_a)
            await _create_device(db, "phone-dup-a", owner_user_id=user_a)

            sub_a = await _create_cs_instance(
                client, hdr_a, account_label="A主号", wechat_id="wx_scope_a_01", bound_device_id="phone-scope-a"
            )
            await _grant_superbots(client, hdr_a, sub_a["id"])
            assert (
                await client.post(
                    "/api/v1/services/wechat-cs/managed-device/enable",
                    headers=hdr_a,
                    json={"subscription_id": sub_a["id"], "confirm_primary_only": True},
                )
            ).status_code == 200

            sub_b = await _create_cs_instance(
                client, hdr_b, account_label="B主号", wechat_id="wx_scope_b_01", bound_device_id="phone-scope-b"
            )
            await _grant_superbots(client, hdr_b, sub_b["id"])
            assert (
                await client.post(
                    "/api/v1/services/wechat-cs/managed-device/enable",
                    headers=hdr_b,
                    json={"subscription_id": sub_b["id"], "confirm_primary_only": True},
                )
            ).status_code == 200

            sub_esp = await _create_cs_instance(
                client, hdr_a, account_label="ESP测试", wechat_id="wx_scope_esp", bound_device_id="esp32-scope-a"
            )
            await _grant_superbots(client, hdr_a, sub_esp["id"])
            r_esp = await client.post(
                "/api/v1/services/wechat-cs/managed-device/enable",
                headers=hdr_a,
                json={"subscription_id": sub_esp["id"], "confirm_primary_only": True},
            )
            assert r_esp.status_code == 409

            sub_shared = await _create_cs_instance(
                client, hdr_a, account_label="共享测试", wechat_id="wx_scope_shared", bound_device_id="phone-shared-pool"
            )
            await _grant_superbots(client, hdr_a, sub_shared["id"])
            r_shared = await client.post(
                "/api/v1/services/wechat-cs/managed-device/enable",
                headers=hdr_a,
                json={"subscription_id": sub_shared["id"], "confirm_primary_only": True},
            )
            assert r_shared.status_code == 409

            sub_clone = await _create_cs_instance(
                client,
                hdr_a,
                account_label="分身测试",
                wechat_id="wx_scope_clone",
                wechat_clone_slot="clone",
                bound_device_id="phone-clone-a",
            )
            await _grant_superbots(client, hdr_a, sub_clone["id"])
            r_clone = await client.post(
                "/api/v1/services/wechat-cs/managed-device/enable",
                headers=hdr_a,
                json={"subscription_id": sub_clone["id"], "confirm_primary_only": True},
            )
            assert r_clone.status_code == 409

            sub_other_t = await _create_cs_instance(
                client, hdr_a, account_label="异团队测试", wechat_id="wx_scope_ot", bound_device_id="phone-other-tenant"
            )
            r_other_t = await client.post(
                "/api/v1/services/wechat-cs/managed-device/enable",
                headers=hdr_a,
                json={"subscription_id": sub_other_t["id"], "confirm_primary_only": True},
            )
            assert r_other_t.status_code == 409

            sub_dup1 = await _create_cs_instance(
                client, hdr_a, account_label="主号1", wechat_id="wx_dup_01", bound_device_id="phone-dup-a"
            )
            await _grant_superbots(client, hdr_a, sub_dup1["id"])
            async with db.session_factory() as session:
                session.add(
                    ServiceSubscription(
                        user_id=user_a,
                        tenant_id=ua.tenant_id or "",
                        service_code="wechat_cs",
                        account_label="冲突主号2",
                        channel_type="device_wechat",
                        mode="external_mcp",
                        external_reply_only=True,
                        status="active",
                        expires_at=utcnow() + timedelta(days=7),
                        bound_device_id="phone-dup-a",
                        wechat_account_name="冲突主号",
                        wechat_id="wx_dup_02",
                        wechat_clone_slot="primary",
                        binding_version=1,
                    )
                )
                await session.commit()
            r_dup = await client.post(
                "/api/v1/services/wechat-cs/managed-device/enable",
                headers=hdr_a,
                json={"subscription_id": sub_dup1["id"], "confirm_primary_only": True},
            )
            assert r_dup.status_code == 409

            ws_unreg = await websockets.connect(
                f"{ws_url}?device_id=phone-scope-a",
                additional_headers={"Authorization": f"Bearer {tok_a}"},
            )
            try:
                await ws_unreg.send(
                    json.dumps({"jsonrpc": "2.0", "id": "early-mp", "method": "wechat.managedProfile", "params": {}})
                )
                early_ack = json.loads(await ws_unreg.recv())
                assert early_ack["error"]["code"] == -32002
                await ws_unreg.send(
                    json.dumps({"jsonrpc": "2.0", "id": "early-hb", "method": "device.heartbeat", "params": {}})
                )
                early_hb = json.loads(await ws_unreg.recv())
                assert early_hb["error"]["code"] == -32002
            finally:
                await ws_unreg.close()

            ws_spoof, reg_spoof = await _ws_register(
                ws_url,
                "phone-clone-a",
                tok_a_clone,
                register_device_id_param="phone-scope-a",
            )
            try:
                assert reg_spoof["result"]["wechat_managed_profile"] == {"enabled": False}
                await ws_spoof.send(
                    json.dumps(
                        {
                            "jsonrpc": "2.0",
                            "id": "mp-spoof",
                            "method": "wechat.managedProfile",
                            "params": {"device_id": "phone-scope-a", "subscription_id": sub_a["id"]},
                        }
                    )
                )
                mp_spoof = json.loads(await ws_spoof.recv())
                assert mp_spoof["result"]["wechat_managed_profile"] == {"enabled": False}
            finally:
                await ws_spoof.close()

            ws_b, reg_b = await _ws_register(ws_url, "phone-scope-b", tok_b)
            try:
                assert reg_b["result"]["wechat_managed_profile"]["device_id"] == "phone-scope-b"
                assert reg_b["result"]["wechat_managed_profile"]["subscription_id"] == sub_b["id"]
                await ws_b.send(
                    json.dumps(
                        {
                            "jsonrpc": "2.0",
                            "id": "mp-b-cross",
                            "method": "wechat.managedProfile",
                            "params": {"device_id": "phone-scope-a", "subscription_id": sub_a["id"]},
                        }
                    )
                )
                mp_b_cross = json.loads(await ws_b.recv())
                assert mp_b_cross["result"]["wechat_managed_profile"]["device_id"] == "phone-scope-b"
                assert mp_b_cross["result"]["wechat_managed_profile"]["subscription_id"] == sub_b["id"]
            finally:
                await ws_b.close()

            ws_esp, reg_esp = await _ws_register(
                ws_url,
                "esp32-scope-a",
                tok_esp,
                device_type="esp32",
                pool_name="clean_hw",
                model="TouchLink-ESP32-S3",
                android_api=0,
                capabilities=["standalone_hw", "wechat_managed_profile_v1"],
            )
            try:
                assert reg_esp["result"]["wechat_managed_profile"] == {"enabled": False}
                await ws_esp.send(json.dumps({"jsonrpc": "2.0", "id": "mp-esp", "method": "wechat.managedProfile", "params": {}}))
                assert json.loads(await ws_esp.recv())["result"]["wechat_managed_profile"] == {"enabled": False}
            finally:
                await ws_esp.close()

            ws_sh, reg_sh = await _ws_register(ws_url, "phone-shared-pool", tok_shared, pool_name="shared")
            try:
                assert reg_sh["result"]["wechat_managed_profile"] == {"enabled": False}
            finally:
                await ws_sh.close()

            async with db.session_factory() as session:
                await session.execute(
                    update(Device)
                    .where(Device.id == "phone-scope-a")
                    .values(owner_user_id=user_b)
                )
                await session.commit()

            ws_a_after_owner_change, reg_a_after = await _ws_register(ws_url, "phone-scope-a", tok_a)
            try:
                assert reg_a_after["result"]["wechat_managed_profile"] == {"enabled": False}
            finally:
                await ws_a_after_owner_change.close()

            async with db.session_factory() as session:
                row = (
                    await session.execute(
                        select(WeChatCsManagedDeviceAssignment).where(
                            WeChatCsManagedDeviceAssignment.subscription_id == sub_a["id"]
                        )
                    )
                ).scalar_one_or_none()
                assert row is not None
                assert row.enabled is False
                assert row.active_device_id is None
                assert row.disabled_reason != ""
    finally:
        await db.close()


class _FakeSocket:
    def __init__(self) -> None:
        self.sent: list[dict] = []
        self.closed = False

    async def send_json(self, payload: dict) -> None:
        self.sent.append(payload)

    async def close(self, code: int = 1000, reason: str = "") -> None:
        self.closed = True


@pytest.mark.asyncio
async def test_ws_hub_session_isolation_prevents_old_session_crossover():
    from app.gateway.ws_hub import DeviceWsHub

    hub = DeviceWsHub()
    ws_old = _FakeSocket()
    ws_new = _FakeSocket()

    sess_old = await hub.attach("phone-hub-1", ws_old, authenticated=True, auth_token_hash="hash_a")
    assert hub.mark_registered("phone-hub-1", supports_wechat_managed_profile=True, session=sess_old) is True

    sess_new = await hub.attach("phone-hub-1", ws_new, authenticated=True, auth_token_hash="hash_a")
    assert ws_old.closed is True
    assert sess_new.registered is False
    assert hub.mark_registered("phone-hub-1", supports_wechat_managed_profile=True, session=sess_old) is False
    assert sess_new.registered is False
    assert sess_new.supports_wechat_managed_profile is False

    assert (
        await hub.send_session_raw(
            sess_old,
            {"jsonrpc": "2.0", "id": "mp-old", "result": {"wechat_managed_profile": {"wechat_id": "wx_leak"}}},
            require_registered=True,
        )
        is False
    )
    assert ws_old.sent == []
    assert ws_new.sent == []

    assert (
        await hub.send_session_raw(
            sess_new,
            {"jsonrpc": "2.0", "id": "mp-unreg", "result": {"wechat_managed_profile": {"wechat_id": "wx_leak"}}},
            require_registered=True,
        )
        is False
    )
    assert ws_new.sent == []

    ws_unauth = _FakeSocket()
    sess_unauth = await hub.attach("phone-hub-2", ws_unauth, authenticated=False, auth_token_hash="")
    assert (
        await hub.send_session_raw(
            sess_unauth,
            {"jsonrpc": "2.0", "id": "mp-unauth", "result": {"wechat_managed_profile": {"wechat_id": "wx_leak"}}},
            require_registered=False,
        )
        is False
    )
    assert ws_unauth.sent == []


@pytest.mark.asyncio
async def test_pg_ws_reconnect_isolation_and_token_rotation_guard(live_pg_server):
    base_url = live_pg_server["base_url"]
    ws_url = live_pg_server["ws_url"]
    db = DatabaseManager(live_pg_server["pg_url"])
    try:
        await _reset_pg_tables(db)

        async with httpx.AsyncClient(base_url=base_url) as client:
            hdr_a, user_a = await _login_user(client, "reconn_owner_a", role="tenant_ops")
            tok_a = await _create_device(db, "phone-reconn-a", owner_user_id=user_a)
            sub_a = await _create_cs_instance(
                client,
                hdr_a,
                account_label="重连测试主号",
                wechat_account_name="重连小灵",
                wechat_id="wx_reconn_01",
                bound_device_id="phone-reconn-a",
            )
            await _grant_superbots(client, hdr_a, sub_a["id"])
            assert (
                await client.post(
                    "/api/v1/services/wechat-cs/managed-device/enable",
                    headers=hdr_a,
                    json={"subscription_id": sub_a["id"], "confirm_primary_only": True},
                )
            ).status_code == 200

            ws_old, reg_old = await _ws_register(ws_url, "phone-reconn-a", tok_a)
            assert reg_old["result"]["wechat_managed_profile"]["wechat_id"] == "wx_reconn_01"

            ws_new = await websockets.connect(
                f"{ws_url}?device_id=phone-reconn-a",
                additional_headers={"Authorization": f"Bearer {tok_a}"},
            )
            try:
                await ws_new.send(
                    json.dumps({"jsonrpc": "2.0", "id": "new-early-mp", "method": "wechat.managedProfile", "params": {}})
                )
                early_res = json.loads(await ws_new.recv())
                assert early_res["id"] == "new-early-mp"
                assert early_res["error"]["code"] == -32002

                await ws_new.send(
                    json.dumps(
                        {
                            "jsonrpc": "2.0",
                            "id": "reg-new",
                            "method": "device.register",
                            "params": {
                                "device_id": "phone-reconn-a",
                                "device_type": "phone",
                                "pool_name": "standard",
                                "model": "TestPhone",
                                "android_api": 34,
                                "capabilities": ["intent", "a11y", "wechat_managed_profile_v1"],
                                "protocol_version": "1.1",
                            },
                        }
                    )
                )
                reg_new = json.loads(await ws_new.recv())
                assert reg_new["id"] == "reg-new"
                assert reg_new["result"]["wechat_managed_profile"]["wechat_id"] == "wx_reconn_01"

                async with db.session_factory() as session:
                    await session.execute(
                        update(Device)
                        .where(Device.id == "phone-reconn-a")
                        .values(token_hash=hash_secret("rotated_secret_token"))
                    )
                    await session.commit()

                await ws_new.send(
                    json.dumps({"jsonrpc": "2.0", "id": "after-rotate-mp", "method": "wechat.managedProfile", "params": {}})
                )
                after_rot = json.loads(await ws_new.recv())
                assert after_rot["id"] == "after-rotate-mp"
                assert after_rot["result"]["wechat_managed_profile"] == {"enabled": False}
            finally:
                await ws_old.close()
                await ws_new.close()
    finally:
        await db.close()


@pytest.mark.asyncio
async def test_pg_old_vs_new_device_capability_eligibility_and_disable(live_pg_server):
    base_url = live_pg_server["base_url"]
    ws_url = live_pg_server["ws_url"]
    db = DatabaseManager(live_pg_server["pg_url"])
    try:
        await _reset_pg_tables(db)

        async with httpx.AsyncClient(base_url=base_url) as client:
            hdr, user_id = await _login_user(client, "cap_owner", role="tenant_ops")

            tok_old = await _create_device(
                db,
                "phone-cap-old",
                owner_user_id=user_id,
                capabilities=["intent", "a11y"],
            )
            tok_new = await _create_device(
                db,
                "phone-cap-new",
                owner_user_id=user_id,
                capabilities=["intent", "a11y", "wechat_managed_profile_v1"],
            )

            sub_old = await _create_cs_instance(
                client,
                hdr,
                account_label="旧设备实例",
                wechat_id="wx_cap_old_01",
                bound_device_id="phone-cap-old",
            )
            await _grant_superbots(client, hdr, sub_old["id"])

            st_old = (
                await client.get(
                    f"/api/v1/services/wechat-cs/managed-device/status?subscription_id={sub_old['id']}",
                    headers=hdr,
                )
            ).json()
            assert st_old["eligible"] is False
            assert st_old["enabled"] is False
            assert [b["code"] for b in st_old["blockers"]] == ["DEVICE_CAPABILITY_UNSUPPORTED"]
            assert "更新" in st_old["blockers"][0]["message"]
            assert "重新接入" in st_old["blockers"][0]["message"]

            en_old = await client.post(
                "/api/v1/services/wechat-cs/managed-device/enable",
                headers=hdr,
                json={"subscription_id": sub_old["id"], "confirm_primary_only": True},
            )
            assert en_old.status_code == 409
            assert "更新" in en_old.json()["detail"]
            assert "重新接入" in en_old.json()["detail"]

            sub_new = await _create_cs_instance(
                client,
                hdr,
                account_label="新设备实例",
                wechat_id="wx_cap_new_01",
                bound_device_id="phone-cap-new",
            )
            await _grant_superbots(client, hdr, sub_new["id"])

            st_new = (
                await client.get(
                    f"/api/v1/services/wechat-cs/managed-device/status?subscription_id={sub_new['id']}",
                    headers=hdr,
                )
            ).json()
            assert st_new["eligible"] is True
            assert st_new["blockers"] == []

            en_new = await client.post(
                "/api/v1/services/wechat-cs/managed-device/enable",
                headers=hdr,
                json={"subscription_id": sub_new["id"], "confirm_primary_only": True},
            )
            assert en_new.status_code == 200
            assert en_new.json()["enabled"] is True

            ws_new, reg_new = await _ws_register(ws_url, "phone-cap-new", tok_new)
            try:
                assert reg_new["result"]["wechat_managed_profile"]["wechat_id"] == "wx_cap_new_01"
            finally:
                await ws_new.close()

            async with db.session_factory() as session:
                await session.execute(
                    update(Device)
                    .where(Device.id == "phone-cap-new")
                    .values(capabilities=["intent", "a11y"])
                )
                await session.commit()

            dis_downgraded = await client.post(
                "/api/v1/services/wechat-cs/managed-device/disable",
                headers=hdr,
                json={"subscription_id": sub_new["id"]},
            )
            assert dis_downgraded.status_code == 200
            dis_body = dis_downgraded.json()
            assert dis_body["enabled"] is False
            assert dis_body["eligible"] is False
            assert dis_body["assignment"]["disabled_reason"] == "admin_disabled"
            assert [b["code"] for b in dis_body["blockers"]] == ["DEVICE_CAPABILITY_UNSUPPORTED"]

            en_downgraded = await client.post(
                "/api/v1/services/wechat-cs/managed-device/enable",
                headers=hdr,
                json={"subscription_id": sub_new["id"], "confirm_primary_only": True},
            )
            assert en_downgraded.status_code == 409

            ws_old_upgraded, reg_old_upgraded = await _ws_register(
                ws_url,
                "phone-cap-old",
                tok_old,
                capabilities=["intent", "a11y", "wechat_managed_profile_v1"],
            )
            try:
                assert reg_old_upgraded["result"]["ok"] is True
                assert reg_old_upgraded["result"]["wechat_managed_profile"] == {"enabled": False}
            finally:
                await ws_old_upgraded.close()

            st_old_upgraded = (
                await client.get(
                    f"/api/v1/services/wechat-cs/managed-device/status?subscription_id={sub_old['id']}",
                    headers=hdr,
                )
            ).json()
            assert st_old_upgraded["eligible"] is True
            assert st_old_upgraded["blockers"] == []

            en_old_upgraded = await client.post(
                "/api/v1/services/wechat-cs/managed-device/enable",
                headers=hdr,
                json={"subscription_id": sub_old["id"], "confirm_primary_only": True},
            )
            assert en_old_upgraded.status_code == 200
            assert en_old_upgraded.json()["enabled"] is True

            ws_old_enabled, reg_old_enabled = await _ws_register(
                ws_url,
                "phone-cap-old",
                tok_old,
                capabilities=["intent", "a11y", "wechat_managed_profile_v1"],
            )
            try:
                assert reg_old_enabled["result"]["wechat_managed_profile"]["wechat_id"] == "wx_cap_old_01"
            finally:
                await ws_old_enabled.close()
    finally:
        await db.close()
