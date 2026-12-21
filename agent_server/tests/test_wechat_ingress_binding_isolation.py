from __future__ import annotations

import asyncio
from datetime import datetime, timedelta, timezone
import json
import socket
from pathlib import Path
from typing import Any

import httpx
import pytest
import uvicorn
import websockets
from sqlalchemy import select

from app.config import settings
from app.core.security import hash_secret
from app.db.models import (
    Device,
    ServiceSubscription,
    WeChatCsCustomer,
    WeChatCsInboundEvent,
    WeChatCsOperatorCommand,
    WeChatCsOperatorMessage,
    WeChatCsOperatorPairing,
)
from app.db.session import DatabaseManager
from app.main import create_app
from app.services.wechat_cs_channel import (
    SCOPED_INGRESS_CAPABILITY,
    record_device_notification_event,
)
from app.services.wechat_operator_relay import (
    issue_operator_pairing,
    issue_relay_handle,
    update_operator_relay_config,
)


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


@pytest.fixture
async def iso_env(tmp_path: Path):
    db_path = tmp_path / "ingress_isolation.db"
    orig_db_url = settings.database_url
    orig_boot = settings.bootstrap_demo_data
    orig_llm = settings.llm_api_key
    settings.database_url = f"sqlite+aiosqlite:///{db_path}"
    settings.bootstrap_demo_data = True
    settings.llm_api_key = ""

    app = create_app(
        database_url=f"sqlite+aiosqlite:///{db_path}",
        redis_url="",
        bootstrap_demo=True,
        start_background_loops=False,
    )
    port = _free_port()
    config = uvicorn.Config(app, host="127.0.0.1", port=port, log_level="warning")
    server = uvicorn.Server(config)
    srv_task = asyncio.create_task(server.serve())
    while not server.started:
        await asyncio.sleep(0.05)

    try:
        async with httpx.AsyncClient(base_url=f"http://127.0.0.1:{port}", timeout=15.0) as client:
            login = await client.post("/api/v1/auth/dev-login", json={"username": "iso_owner", "role": "user"})
            assert login.status_code == 200, login.text
            token = login.json()["access_token"]
            hdr = {"Authorization": f"Bearer {token}"}
            user_id = login.json()["user"]["id"]

            dev_tok = "tok_iso_dev_01"
            async with app.state.db.session_factory() as session:
                session.add(
                    Device(
                        id="dev-iso-01",
                        tenant_id="ten_demo",
                        pool_name="standard",
                        owner_user_id=user_id,
                        token_hash=hash_secret(dev_tok),
                        device_type="phone",
                        status="idle",
                    )
                )
                await session.commit()

            sub_resp = await client.get("/api/v1/services/wechat-cs", headers=hdr)
            assert sub_resp.status_code == 200, sub_resp.text
            sub_a_id = sub_resp.json()["subscription"]["id"]
            cfg_r = await client.put(
                "/api/v1/services/wechat-cs/config",
                headers=hdr,
                json={
                    "subscription_id": sub_a_id,
                    "bound_device_id": "dev-iso-01",
                    "wechat_account_name": "客服号A",
                    "wechat_id": "wxid_cs_a",
                    "wechat_clone_slot": "primary",
                    "mode": "hybrid",
                    "auto_reply_enabled": True,
                },
            )
            assert cfg_r.status_code == 200, cfg_r.text

            yield {
                "app": app,
                "db": app.state.db,
                "ws_hub": app.state.ws_hub,
                "client": client,
                "hdr": hdr,
                "user_id": user_id,
                "sub_a_id": sub_a_id,
                "device_id": "dev-iso-01",
                "dev_token": dev_tok,
                "ws_base": f"ws://127.0.0.1:{port}",
            }
    finally:
        server.should_exit = True
        await srv_task
        settings.database_url = orig_db_url
        settings.bootstrap_demo_data = orig_boot
        settings.llm_api_key = orig_llm


async def _ws_register_and_push(
    ws,
    *,
    req_id: str,
    event_type: str,
    payload: dict[str, Any],
) -> dict[str, Any]:
    await ws.send(
        json.dumps(
            {
                "jsonrpc": "2.0",
                "id": req_id,
                "method": "event.pushEventWithAck",
                "params": {"type": event_type, "payload": payload},
            }
        )
    )
    return json.loads(await asyncio.wait_for(ws.recv(), timeout=5.0))


def _ctv_payload(
    *,
    verified_wxid: str,
    stable_id: str,
    display_name: str,
    dedupe_key: str,
    subscription_id: str | None = None,
    binding_version: Any = ...,
) -> dict[str, Any]:
    out: dict[str, Any] = {
        "clone_slot": "primary",
        "android_user_id": 0,
        "is_clone": False,
        "role": "customer",
        "source_proof": "a11y_contact_profile",
        "source_mode": "real_device_a11y",
        "stable_contact_id_verified": True,
        "verified_wechat_id": verified_wxid,
        "contact_display_name": display_name,
        "stable_contact_id": stable_id,
        "dedupe_key": dedupe_key,
    }
    if subscription_id is not None:
        out["subscription_id"] = subscription_id
    if binding_version is not ...:
        out["binding_version"] = binding_version
    return out


def _backfill_payload(
    *,
    verified_wxid: str,
    customer_name: str,
    msg_text: str,
    dedupe_key: str,
    subscription_id: str | None = None,
    binding_version: Any = ...,
) -> dict[str, Any]:
    out: dict[str, Any] = {
        "clone_slot": "primary",
        "android_user_id": 0,
        "is_clone": False,
        "is_group": False,
        "target_customer_name": customer_name,
        "observed_header_title": customer_name,
        "verified_wechat_id": verified_wxid,
        "source_mode": "real_device_a11y",
        "source_proof": "a11y_chat_visible",
        "capture_consent_mode": "a11y_visible",
        "history_only": True,
        "auto_reply_allowed": False,
        "messages": [
            {
                "direction": "inbound",
                "content_text": msg_text,
                "msg_type": "text",
                "source_msg_id": f"src_{dedupe_key}",
                "dedupe_key": dedupe_key,
            }
        ],
    }
    if subscription_id is not None:
        out["subscription_id"] = subscription_id
    if binding_version is not ...:
        out["binding_version"] = binding_version
    return out


@pytest.mark.asyncio
async def test_scoped_vs_legacy_ingress_and_ws_passthrough(iso_env):
    db: DatabaseManager = iso_env["db"]
    hub = iso_env["ws_hub"]
    sub_a_id = iso_env["sub_a_id"]
    device_id = iso_env["device_id"]

    async with db.session_factory() as session:
        sub_a = await session.get(ServiceSubscription, sub_a_id)
        assert sub_a is not None
        sub_a_bv = int(sub_a.binding_version or 1)
        seq_before = int(sub_a.event_seq or 0)

    ws_url = f"{iso_env['ws_base']}/ws/v1/device?device_id={device_id}"
    ws_hdr = {"Authorization": f"Bearer {iso_env['dev_token']}"}

    async with websockets.connect(ws_url, additional_headers=ws_hdr) as ws_legacy:
        await ws_legacy.send(
            json.dumps(
                {
                    "jsonrpc": "2.0",
                    "id": "reg_legacy",
                    "method": "device.register",
                    "params": {
                        "device_id": device_id,
                        "device_type": "phone",
                        "capabilities": ["intent", "a11y", "wechat_contact_profile_verify", "wechat_a11y_chat_backfill"],
                    },
                }
            )
        )
        reg_ack = json.loads(await asyncio.wait_for(ws_legacy.recv(), timeout=5.0))
        assert reg_ack["result"]["ok"] is True

        legacy_ctv = await _ws_register_and_push(
            ws_legacy,
            req_id="legacy_ctv_ok",
            event_type="WECHAT_CONTACT_VERIFIED",
            payload=_ctv_payload(
                verified_wxid="wxid_cs_a",
                stable_id="wxid_cust_legacy_1",
                display_name="旧版客户",
                dedupe_key="leg_ctv_1",
            ),
        )
        assert legacy_ctv["result"]["ok"] is True
        assert legacy_ctv["result"]["subscription_id"] == sub_a_id
        assert legacy_ctv["result"]["binding_version"] == sub_a_bv
        legacy_ctv_id = legacy_ctv["result"]["contact_verification_id"]
        assert legacy_ctv_id

        legacy_bkf = await _ws_register_and_push(
            ws_legacy,
            req_id="legacy_bkf_ok",
            event_type="WECHAT_CHAT_BACKFILL",
            payload=_backfill_payload(
                verified_wxid="wxid_cs_a",
                customer_name="旧版客户",
                msg_text="旧版历史首条",
                dedupe_key="leg_bkf_1",
            ),
        )
        assert legacy_bkf["result"]["ok"] is True
        assert legacy_bkf["result"]["subscription_id"] == sub_a_id
        assert legacy_bkf["result"]["ingested_count"] == 1

        async with db.session_factory() as session:
            sub_mid_legacy = await session.get(ServiceSubscription, sub_a_id)
            assert sub_mid_legacy is not None
            seq_after_legacy_ok = int(sub_mid_legacy.event_seq or 0)
            assert seq_after_legacy_ok >= seq_before + 2

        partial_cases = [
            _ctv_payload(verified_wxid="wxid_cs_a", stable_id="wxid_cust_partial", display_name="部分1", dedupe_key="p1", subscription_id=sub_a_id),
            _ctv_payload(verified_wxid="wxid_cs_a", stable_id="wxid_cust_partial", display_name="部分2", dedupe_key="p2", binding_version=sub_a_bv),
            _ctv_payload(verified_wxid="wxid_cs_a", stable_id="wxid_cust_partial", display_name="部分3", dedupe_key="p3", subscription_id="", binding_version=sub_a_bv),
            _ctv_payload(verified_wxid="wxid_cs_a", stable_id="wxid_cust_partial", display_name="部分4", dedupe_key="p4", subscription_id=sub_a_id, binding_version=0),
            _ctv_payload(verified_wxid="wxid_cs_a", stable_id="wxid_cust_partial", display_name="部分5", dedupe_key="p5", subscription_id=sub_a_id, binding_version="1"),
            _ctv_payload(verified_wxid="wxid_cs_a", stable_id="wxid_cust_partial", display_name="部分6", dedupe_key="p6", subscription_id=sub_a_id, binding_version=True),
        ]
        for idx, pl in enumerate(partial_cases):
            res = (await _ws_register_and_push(ws_legacy, req_id=f"partial_ctv_{idx}", event_type="WECHAT_CONTACT_VERIFIED", payload=pl))["result"]
            assert res["ok"] is False, (idx, res)
            assert res["error_code"] in ("SUBSCRIPTION_ID_REQUIRED", "BINDING_VERSION_REQUIRED")
            assert "contact_verification_id" not in res

        partial_bkf = (
            await _ws_register_and_push(
                ws_legacy,
                req_id="partial_bkf_only_sub",
                event_type="WECHAT_CHAT_BACKFILL",
                payload=_backfill_payload(
                    verified_wxid="wxid_cs_a",
                    customer_name="部分补收",
                    msg_text="不应入库",
                    dedupe_key="partial_bkf_1",
                    subscription_id=sub_a_id,
                ),
            )
        )["result"]
        assert partial_bkf["ok"] is False
        assert partial_bkf["error_code"] == "BINDING_VERSION_REQUIRED"

        assert hub.get_wechat_contact_verification(device_id, legacy_ctv_id) is not None

        async with db.session_factory() as session:
            sub_after_legacy = await session.get(ServiceSubscription, sub_a_id)
            assert sub_after_legacy is not None
            assert int(sub_after_legacy.event_seq or 0) == seq_after_legacy_ok

    async with websockets.connect(ws_url, additional_headers=ws_hdr) as ws_scoped:
        await ws_scoped.send(
            json.dumps(
                {
                    "jsonrpc": "2.0",
                    "id": "reg_scoped",
                    "method": "device.register",
                    "params": {
                        "device_id": device_id,
                        "device_type": "phone",
                        "capabilities": [
                            "intent",
                            "a11y",
                            "wechat_contact_profile_verify",
                            "wechat_a11y_chat_backfill",
                            SCOPED_INGRESS_CAPABILITY,
                        ],
                    },
                }
            )
        )
        reg_ack2 = json.loads(await asyncio.wait_for(ws_scoped.recv(), timeout=5.0))
        assert reg_ack2["result"]["ok"] is True

        async with db.session_factory() as session:
            sub_after_reg2 = await session.get(ServiceSubscription, sub_a_id)
            assert sub_after_reg2 is not None
            seq_after_reg2 = int(sub_after_reg2.event_seq or 0)

        missing_both_ctv = (
            await _ws_register_and_push(
                ws_scoped,
                req_id="scoped_miss_ctv",
                event_type="WECHAT_CONTACT_VERIFIED",
                payload=_ctv_payload(
                    verified_wxid="wxid_cs_a",
                    stable_id="wxid_cust_miss",
                    display_name="缺字段客户",
                    dedupe_key="scoped_miss_1",
                ),
            )
        )["result"]
        assert missing_both_ctv["ok"] is False
        assert missing_both_ctv["error_code"] == "SUBSCRIPTION_ID_REQUIRED"

        missing_both_bkf = (
            await _ws_register_and_push(
                ws_scoped,
                req_id="scoped_miss_bkf",
                event_type="WECHAT_CHAT_BACKFILL",
                payload=_backfill_payload(
                    verified_wxid="wxid_cs_a",
                    customer_name="缺字段客户",
                    msg_text="缺字段不应入库",
                    dedupe_key="scoped_miss_bkf_1",
                ),
            )
        )["result"]
        assert missing_both_bkf["ok"] is False
        assert missing_both_bkf["error_code"] == "SUBSCRIPTION_ID_REQUIRED"

        ok_ctv = (
            await _ws_register_and_push(
                ws_scoped,
                req_id="scoped_ok_ctv",
                event_type="WECHAT_CONTACT_VERIFIED",
                payload=_ctv_payload(
                    verified_wxid="wxid_cs_a",
                    stable_id="wxid_cust_scoped_1",
                    display_name="新版本客户",
                    dedupe_key="scoped_ctv_1",
                    subscription_id=sub_a_id,
                    binding_version=sub_a_bv,
                ),
            )
        )["result"]
        assert ok_ctv["ok"] is True
        assert ok_ctv["subscription_id"] == sub_a_id
        assert ok_ctv["binding_version"] == sub_a_bv
        scoped_ctv_id = ok_ctv["contact_verification_id"]
        assert scoped_ctv_id

        ok_bkf = (
            await _ws_register_and_push(
                ws_scoped,
                req_id="scoped_ok_bkf",
                event_type="WECHAT_CHAT_BACKFILL",
                payload=_backfill_payload(
                    verified_wxid="wxid_cs_a",
                    customer_name="新版本客户",
                    msg_text="新版本带作用域补收",
                    dedupe_key="scoped_bkf_1",
                    subscription_id=sub_a_id,
                    binding_version=sub_a_bv,
                ),
            )
        )["result"]
        assert ok_bkf["ok"] is True
        assert ok_bkf["subscription_id"] == sub_a_id
        assert ok_bkf["binding_version"] == sub_a_bv
        assert ok_bkf["ingested_count"] == 1

        replay_ctv = (
            await _ws_register_and_push(
                ws_scoped,
                req_id="scoped_replay_ctv",
                event_type="WECHAT_CONTACT_VERIFIED",
                payload=_ctv_payload(
                    verified_wxid="wxid_cs_a",
                    stable_id="wxid_cust_scoped_1",
                    display_name="新版本客户",
                    dedupe_key="scoped_ctv_1",
                    subscription_id=sub_a_id,
                    binding_version=sub_a_bv,
                ),
            )
        )["result"]
        assert replay_ctv["ok"] is True
        assert replay_ctv["deduplicated"] is True

        replay_bkf = (
            await _ws_register_and_push(
                ws_scoped,
                req_id="scoped_replay_bkf",
                event_type="WECHAT_CHAT_BACKFILL",
                payload=_backfill_payload(
                    verified_wxid="wxid_cs_a",
                    customer_name="新版本客户",
                    msg_text="新版本带作用域补收",
                    dedupe_key="scoped_bkf_1",
                    subscription_id=sub_a_id,
                    binding_version=sub_a_bv,
                ),
            )
        )["result"]
        assert replay_bkf["ok"] is True
        assert replay_bkf["ingested_count"] == 0
        assert replay_bkf["deduplicated_count"] == 1

        live_ok = (
            await _ws_register_and_push(
                ws_scoped,
                req_id="scoped_live_ok",
                event_type="WECHAT_CHAT_LIVE",
                payload={
                    "subscription_id": sub_a_id,
                    "binding_version": sub_a_bv,
                    "wechat_clone_slot": "primary",
                    "clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "source_proof": "a11y_verified_live_chat",
                    "source_mode": "real_device_a11y",
                    "direction": "inbound",
                    "is_group": False,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "role": "customer",
                    "verified_wechat_id": "wxid_cs_a",
                    "stable_contact_id": "wxid_cust_scoped_1",
                    "observed_header_title": "新版本客户",
                    "source_msg_id": "live_msg_scoped_1",
                    "dedupe_key": "live_dk_scoped_1",
                    "content_text": "实时消息保持严格可用",
                    "occurred_at": "2026-12-21T04:00:00Z",
                    "contact_verification_id": scoped_ctv_id,
                },
            )
        )["result"]
        assert live_ok["ok"] is True
        assert live_ok["accepted"] is True

        async with db.session_factory() as session:
            sub_after_scoped = await session.get(ServiceSubscription, sub_a_id)
            assert sub_after_scoped is not None
            assert int(sub_after_scoped.event_seq or 0) == seq_after_reg2 + 3


@pytest.mark.asyncio
async def test_rebind_and_stale_binding_version_do_not_leak_or_clear_current_identity(iso_env):
    db: DatabaseManager = iso_env["db"]
    hub = iso_env["ws_hub"]
    sub_a_id = iso_env["sub_a_id"]
    device_id = iso_env["device_id"]

    async with db.session_factory() as session:
        sub_a = await session.get(ServiceSubscription, sub_a_id)
        assert sub_a is not None
        sub_a_bv = int(sub_a.binding_version or 1)
        sub_a.bound_device_id = ""
        sub_b = ServiceSubscription(
            user_id=iso_env["user_id"],
            tenant_id="ten_demo",
            service_code="wechat_cs",
            status="active",
            channel_type="device_wechat",
            bound_device_id=device_id,
            wechat_clone_slot="primary",
            wechat_id="wxid_cs_b",
            wechat_account_name="客服号B",
            binding_version=2,
            mode="hybrid",
        )
        session.add(sub_b)
        await session.commit()
        sub_b_id = sub_b.id

    ws_url = f"{iso_env['ws_base']}/ws/v1/device?device_id={device_id}"
    ws_hdr = {"Authorization": f"Bearer {iso_env['dev_token']}"}
    async with websockets.connect(ws_url, additional_headers=ws_hdr) as ws:
        await ws.send(
            json.dumps(
                {
                    "jsonrpc": "2.0",
                    "id": "reg_rebind",
                    "method": "device.register",
                    "params": {
                        "device_id": device_id,
                        "device_type": "phone",
                        "capabilities": ["intent", "a11y", "wechat_contact_profile_verify", "wechat_a11y_chat_backfill", SCOPED_INGRESS_CAPABILITY],
                    },
                }
            )
        )
        assert json.loads(await asyncio.wait_for(ws.recv(), timeout=5.0))["result"]["ok"] is True

        cur_ctv = (
            await _ws_register_and_push(
                ws,
                req_id="ctv_sub_b_v2",
                event_type="WECHAT_CONTACT_VERIFIED",
                payload=_ctv_payload(
                    verified_wxid="wxid_cs_b",
                    stable_id="wxid_cust_b1",
                    display_name="B客户",
                    dedupe_key="b_ctv_v2",
                    subscription_id=sub_b_id,
                    binding_version=2,
                ),
            )
        )["result"]
        assert cur_ctv["ok"] is True
        cur_ctv_id = cur_ctv["contact_verification_id"]
        assert hub.get_wechat_contact_verification(device_id, cur_ctv_id) is not None
        assert hub.get_wechat_login_verification(device_id, sub_b_id, binding_version=2, wechat_id="wxid_cs_b") is not None

        async with db.session_factory() as session:
            sub_a_before = await session.get(ServiceSubscription, sub_a_id)
            sub_b_before = await session.get(ServiceSubscription, sub_b_id)
            seq_a_before = int(sub_a_before.event_seq or 0)
            seq_b_before = int(sub_b_before.event_seq or 0)

        stale_sub_ctv = (
            await _ws_register_and_push(
                ws,
                req_id="stale_sub_ctv",
                event_type="WECHAT_CONTACT_VERIFIED",
                payload=_ctv_payload(
                    verified_wxid="wxid_cs_a",
                    stable_id="wxid_cust_stale_a",
                    display_name="旧绑定客户",
                    dedupe_key="stale_a_ctv",
                    subscription_id=sub_a_id,
                    binding_version=sub_a_bv,
                ),
            )
        )["result"]
        assert stale_sub_ctv["ok"] is False
        assert stale_sub_ctv["error_code"] == "SUBSCRIPTION_MISMATCH"
        assert "contact_verification_id" not in stale_sub_ctv

        stale_sub_bkf = (
            await _ws_register_and_push(
                ws,
                req_id="stale_sub_bkf",
                event_type="WECHAT_CHAT_BACKFILL",
                payload=_backfill_payload(
                    verified_wxid="wxid_cs_a",
                    customer_name="旧绑定客户",
                    msg_text="改绑前历史不应入新绑定",
                    dedupe_key="stale_a_bkf",
                    subscription_id=sub_a_id,
                    binding_version=sub_a_bv,
                ),
            )
        )["result"]
        assert stale_sub_bkf["ok"] is False
        assert stale_sub_bkf["error_code"] == "SUBSCRIPTION_MISMATCH"

        stale_bv_ctv = (
            await _ws_register_and_push(
                ws,
                req_id="stale_bv_ctv",
                event_type="WECHAT_CONTACT_VERIFIED",
                payload=_ctv_payload(
                    verified_wxid="wxid_cs_b",
                    stable_id="wxid_cust_b_old_bv",
                    display_name="旧版本客户",
                    dedupe_key="stale_bv_ctv",
                    subscription_id=sub_b_id,
                    binding_version=1,
                ),
            )
        )["result"]
        assert stale_bv_ctv["ok"] is False
        assert stale_bv_ctv["error_code"] == "BINDING_VERSION_MISMATCH"
        assert "contact_verification_id" not in stale_bv_ctv

        stale_bv_bkf = (
            await _ws_register_and_push(
                ws,
                req_id="stale_bv_bkf",
                event_type="WECHAT_CHAT_BACKFILL",
                payload=_backfill_payload(
                    verified_wxid="wxid_cs_b",
                    customer_name="旧版本客户",
                    msg_text="旧版本历史不应入库",
                    dedupe_key="stale_bv_bkf",
                    subscription_id=sub_b_id,
                    binding_version=1,
                ),
            )
        )["result"]
        assert stale_bv_bkf["ok"] is False
        assert stale_bv_bkf["error_code"] == "BINDING_VERSION_MISMATCH"

        assert hub.get_wechat_contact_verification(device_id, cur_ctv_id) is not None
        assert hub.get_wechat_login_verification(device_id, sub_b_id, binding_version=2, wechat_id="wxid_cs_b") is not None

        async with db.session_factory() as session:
            sub_a_after = await session.get(ServiceSubscription, sub_a_id)
            sub_b_after = await session.get(ServiceSubscription, sub_b_id)
            assert int(sub_a_after.event_seq or 0) == seq_a_before
            assert int(sub_b_after.event_seq or 0) == seq_b_before
            evs = list((await session.execute(select(WeChatCsInboundEvent))).scalars().all())
            assert not any("旧绑定" in (e.customer_name or "") or "旧版本" in (e.customer_name or "") or "改绑前历史" in (e.content_text or "") for e in evs)


@pytest.mark.asyncio
async def test_same_device_same_slot_ambiguity_rejects_ingress_and_blocks_notification_leak(iso_env):
    db: DatabaseManager = iso_env["db"]
    hub = iso_env["ws_hub"]
    sub_p1_id = iso_env["sub_a_id"]
    device_id = iso_env["device_id"]

    async with db.session_factory() as session:
        sub_p1 = await session.get(ServiceSubscription, sub_p1_id)
        assert sub_p1 is not None
        sub_p1.needs_unread_reconcile = False
        sub_p2 = ServiceSubscription(
            user_id=iso_env["user_id"],
            tenant_id="ten_demo",
            service_code="wechat_cs",
            status="active",
            channel_type="device_wechat",
            bound_device_id=device_id,
            wechat_clone_slot="primary",
            wechat_id="wxid_cs_a2",
            wechat_account_name="同槽第二个主号",
            binding_version=1,
            mode="hybrid",
            auto_reply_enabled=True,
            needs_unread_reconcile=False,
        )
        session.add(sub_p2)
        await session.flush()
        await update_operator_relay_config(
            session,
            sub=sub_p2,
            enabled=True,
            operator_display_name="王经理",
            operator_wechat_id="wxid_mgr_amb",
        )
        _, raw_pair_code, _ = await issue_operator_pairing(
            session,
            sub=sub_p2,
            ws_hub=hub,
            expected_operator_display_name="王经理",
        )
        await session.commit()
        sub_p2_id = sub_p2.id
        seq_p1_before = int(sub_p1.event_seq or 0)
        seq_p2_before = int(sub_p2.event_seq or 0)

    ws_url = f"{iso_env['ws_base']}/ws/v1/device?device_id={device_id}"
    ws_hdr = {"Authorization": f"Bearer {iso_env['dev_token']}"}
    async with websockets.connect(ws_url, additional_headers=ws_hdr) as ws:
        await ws.send(
            json.dumps(
                {
                    "jsonrpc": "2.0",
                    "id": "reg_amb",
                    "method": "device.register",
                    "params": {
                        "device_id": device_id,
                        "device_type": "phone",
                        "capabilities": ["intent", "a11y", "wechat_contact_profile_verify", "wechat_a11y_chat_backfill"],
                    },
                }
            )
        )
        assert json.loads(await asyncio.wait_for(ws.recv(), timeout=5.0))["result"]["ok"] is True

        async with db.session_factory() as session:
            p1_reg = await session.get(ServiceSubscription, sub_p1_id)
            p2_reg = await session.get(ServiceSubscription, sub_p2_id)
            assert p1_reg is not None and p2_reg is not None
            p1_reg.needs_unread_reconcile = False
            p2_reg.needs_unread_reconcile = False
            await session.commit()
            seq_p1_after_reg = int(p1_reg.event_seq or 0)
            seq_p2_after_reg = int(p2_reg.event_seq or 0)

        for mode_label, sub_arg, bv_arg in (
            ("legacy", None, ...),
            ("scoped", sub_p1_id, 1),
        ):
            amb_ctv = (
                await _ws_register_and_push(
                    ws,
                    req_id=f"amb_ctv_{mode_label}",
                    event_type="WECHAT_CONTACT_VERIFIED",
                    payload=_ctv_payload(
                        verified_wxid="wxid_cs_a",
                        stable_id="wxid_cust_amb",
                        display_name="歧义客户",
                        dedupe_key=f"amb_ctv_{mode_label}",
                        subscription_id=sub_arg,
                        binding_version=bv_arg,
                    ),
                )
            )["result"]
            assert amb_ctv["ok"] is False
            assert amb_ctv["error_code"] == "AMBIGUOUS_DEVICE_SUBSCRIPTION"
            assert "contact_verification_id" not in amb_ctv

            amb_bkf = (
                await _ws_register_and_push(
                    ws,
                    req_id=f"amb_bkf_{mode_label}",
                    event_type="WECHAT_CHAT_BACKFILL",
                    payload=_backfill_payload(
                        verified_wxid="wxid_cs_a",
                        customer_name="歧义客户",
                        msg_text="同槽歧义正文",
                        dedupe_key=f"amb_bkf_{mode_label}",
                        subscription_id=sub_arg,
                        binding_version=bv_arg,
                    ),
                )
            )["result"]
            assert amb_bkf["ok"] is False
            assert amb_bkf["error_code"] == "AMBIGUOUS_DEVICE_SUBSCRIPTION"

        async with db.session_factory() as session:
            p1_mid = await session.get(ServiceSubscription, sub_p1_id)
            p2_mid = await session.get(ServiceSubscription, sub_p2_id)
            assert p1_mid is not None and p2_mid is not None
            assert int(p1_mid.event_seq or 0) == seq_p1_after_reg
            assert int(p2_mid.event_seq or 0) == seq_p2_after_reg
            assert p1_mid.needs_unread_reconcile is False
            assert p2_mid.needs_unread_reconcile is False

    await asyncio.sleep(0.1)
    async with db.session_factory() as session:
        p1_pre_notif = await session.get(ServiceSubscription, sub_p1_id)
        p2_pre_notif = await session.get(ServiceSubscription, sub_p2_id)
        assert p1_pre_notif is not None and p2_pre_notif is not None
        p1_pre_notif.needs_unread_reconcile = False
        p2_pre_notif.needs_unread_reconcile = False
        await session.commit()
        seq_p1_pre_notif = int(p1_pre_notif.event_seq or 0)
        seq_p2_pre_notif = int(p2_pre_notif.event_seq or 0)

    woke = await record_device_notification_event(
        db,
        device_id=device_id,
        pkg="com.tencent.mm",
        title="王经理",
        text=f"绑定 {raw_pair_code}",
        ts_ms=1766230001000,
        payload={"clone_slot": "primary", "android_user_id": 0, "is_clone": False, "source_msg_id": "amb_notif_1"},
        ws_hub=hub,
    )
    assert woke == []

    woke_customer_body = await record_device_notification_event(
        db,
        device_id=device_id,
        pkg="com.tencent.mm",
        title="敏感客户李四",
        text="绝对不能泄漏给同槽另一账号的正文",
        ts_ms=1766230002000,
        payload={"clone_slot": "primary", "android_user_id": 0, "is_clone": False, "source_msg_id": "amb_notif_2"},
        ws_hub=hub,
    )
    assert woke_customer_body == []

    async with db.session_factory() as session:
        p1_after = await session.get(ServiceSubscription, sub_p1_id)
        p2_after = await session.get(ServiceSubscription, sub_p2_id)
        assert p1_after is not None and p2_after is not None
        assert p1_after.needs_unread_reconcile is True
        assert p2_after.needs_unread_reconcile is True
        assert int(p1_after.event_seq or 0) == seq_p1_pre_notif
        assert int(p2_after.event_seq or 0) == seq_p2_pre_notif
        hints = list(
            (
                await session.execute(
                    select(WeChatCsInboundEvent).where(
                        WeChatCsInboundEvent.subscription_id.in_((sub_p1_id, sub_p2_id)),
                        WeChatCsInboundEvent.event_type.in_(
                            ("notification_hint", "contact_verified", "inbound_message", "unread_detected")
                        ),
                    )
                )
            ).scalars().all()
        )
        assert hints == []
        op_cmds = list((await session.execute(select(WeChatCsOperatorCommand))).scalars().all())
        op_msgs = list((await session.execute(select(WeChatCsOperatorMessage))).scalars().all())
        pair_row = (
            await session.execute(
                select(WeChatCsOperatorPairing).where(WeChatCsOperatorPairing.subscription_id == sub_p2_id)
            )
        ).scalar_one()
        assert op_cmds == []
        assert op_msgs == []
        assert pair_row.status == "pending"


@pytest.mark.asyncio
async def test_same_device_primary_and_clone_slots_remain_mutually_isolated(iso_env):
    db: DatabaseManager = iso_env["db"]
    hub = iso_env["ws_hub"]
    sub_primary_id = iso_env["sub_a_id"]
    device_id = iso_env["device_id"]

    async with db.session_factory() as session:
        sub_primary = await session.get(ServiceSubscription, sub_primary_id)
        assert sub_primary is not None
        sub_primary_bv = int(sub_primary.binding_version or 1)
        sub_clone = ServiceSubscription(
            user_id=iso_env["user_id"],
            tenant_id="ten_demo",
            service_code="wechat_cs",
            status="active",
            channel_type="device_wechat",
            bound_device_id=device_id,
            wechat_clone_slot="clone",
            wechat_id="wxid_clone_b",
            wechat_account_name="分身号B",
            binding_version=1,
            mode="hybrid",
            auto_reply_enabled=True,
        )
        session.add(sub_clone)
        await session.commit()
        sub_clone_id = sub_clone.id
        clone_seq_before = int(sub_clone.event_seq or 0)

    ws_url = f"{iso_env['ws_base']}/ws/v1/device?device_id={device_id}"
    ws_hdr = {"Authorization": f"Bearer {iso_env['dev_token']}"}
    async with websockets.connect(ws_url, additional_headers=ws_hdr) as ws:
        await ws.send(
            json.dumps(
                {
                    "jsonrpc": "2.0",
                    "id": "reg_dual_slot",
                    "method": "device.register",
                    "params": {
                        "device_id": device_id,
                        "device_type": "phone",
                        "capabilities": ["intent", "a11y", "wechat_contact_profile_verify", "wechat_a11y_chat_backfill", SCOPED_INGRESS_CAPABILITY],
                    },
                }
            )
        )
        assert json.loads(await asyncio.wait_for(ws.recv(), timeout=5.0))["result"]["ok"] is True

        ctv_primary = (
            await _ws_register_and_push(
                ws,
                req_id="dual_slot_ctv",
                event_type="WECHAT_CONTACT_VERIFIED",
                payload=_ctv_payload(
                    verified_wxid="wxid_cs_a",
                    stable_id="wxid_cust_primary_only",
                    display_name="主槽客户",
                    dedupe_key="dual_primary_ctv",
                    subscription_id=sub_primary_id,
                    binding_version=sub_primary_bv,
                ),
            )
        )["result"]
        assert ctv_primary["ok"] is True
        assert ctv_primary["subscription_id"] == sub_primary_id

        bkf_primary = (
            await _ws_register_and_push(
                ws,
                req_id="dual_slot_bkf",
                event_type="WECHAT_CHAT_BACKFILL",
                payload=_backfill_payload(
                    verified_wxid="wxid_cs_a",
                    customer_name="主槽客户",
                    msg_text="仅归属主槽",
                    dedupe_key="dual_primary_bkf",
                    subscription_id=sub_primary_id,
                    binding_version=sub_primary_bv,
                ),
            )
        )["result"]
        assert bkf_primary["ok"] is True
        assert bkf_primary["subscription_id"] == sub_primary_id

        clone_ctv_pl = _ctv_payload(
            verified_wxid="wxid_clone_b",
            stable_id="wxid_cust_clone_try",
            display_name="分身试图核验",
            dedupe_key="dual_clone_ctv",
            subscription_id=sub_clone_id,
            binding_version=1,
        )
        clone_ctv_pl["clone_slot"] = "clone"
        clone_ctv_pl["android_user_id"] = 999
        clone_ctv_pl["is_clone"] = True
        clone_ctv_res = (await _ws_register_and_push(ws, req_id="dual_clone_ctv", event_type="WECHAT_CONTACT_VERIFIED", payload=clone_ctv_pl))["result"]
        assert clone_ctv_res["ok"] is False
        assert clone_ctv_res["error_code"] == "CLONE_SLOT_FORBIDDEN"

    await asyncio.sleep(0.1)
    async with db.session_factory() as session:
        sub_clone_pre_notif = await session.get(ServiceSubscription, sub_clone_id)
        assert sub_clone_pre_notif is not None
        clone_seq_pre_notif = int(sub_clone_pre_notif.event_seq or 0)

    woke_clone = await record_device_notification_event(
        db,
        device_id=device_id,
        pkg="com.tencent.mm",
        title="分身联系人",
        text="只进分身订阅",
        ts_ms=1766230005000,
        payload={"clone_slot": "clone", "android_user_id": 999, "is_clone": True, "source_msg_id": "slot_clone_n1"},
        ws_hub=hub,
    )
    assert woke_clone == [sub_clone_id]

    woke_primary = await record_device_notification_event(
        db,
        device_id=device_id,
        pkg="com.tencent.mm",
        title="主槽联系人",
        text="只进主槽订阅",
        ts_ms=1766230006000,
        payload={"clone_slot": "primary", "android_user_id": 0, "is_clone": False, "source_msg_id": "slot_primary_n1"},
        ws_hub=hub,
    )
    assert woke_primary == [sub_primary_id]

    async with db.session_factory() as session:
        primary_evs = list(
            (
                await session.execute(
                    select(WeChatCsInboundEvent).where(WeChatCsInboundEvent.subscription_id == sub_primary_id)
                )
            ).scalars().all()
        )
        clone_evs = list(
            (
                await session.execute(
                    select(WeChatCsInboundEvent).where(WeChatCsInboundEvent.subscription_id == sub_clone_id)
                )
            ).scalars().all()
        )
        assert any(e.customer_name == "主槽客户" for e in primary_evs)
        assert any(e.customer_name == "主槽联系人" for e in primary_evs)
        assert not any("分身" in (e.customer_name or "") or "只进分身" in (e.raw_summary or "") for e in primary_evs)
        clone_domain_evs = [
            e
            for e in clone_evs
            if e.event_type not in ("device_online", "resync_required", "device_offline")
        ]
        assert len(clone_domain_evs) == 1
        assert clone_domain_evs[0].event_type == "notification_hint"
        assert clone_domain_evs[0].customer_name == "分身联系人"
        assert clone_domain_evs[0].raw_summary == "只进分身订阅"
        sub_clone_after = await session.get(ServiceSubscription, sub_clone_id)
        assert sub_clone_after is not None
        assert int(sub_clone_after.event_seq or 0) == clone_seq_pre_notif + 1


@pytest.mark.asyncio
async def test_notification_source_validation_rejects_conflicts_and_blocks_operator_misroute(iso_env):
    db: DatabaseManager = iso_env["db"]
    hub = iso_env["ws_hub"]
    sub_id = iso_env["sub_a_id"]
    device_id = iso_env["device_id"]

    async with db.session_factory() as session:
        sub = await session.get(ServiceSubscription, sub_id)
        assert sub is not None
        sub.needs_unread_reconcile = False
        await update_operator_relay_config(
            session,
            sub=sub,
            enabled=True,
            operator_id="op_mgr_1",
            operator_display_name="王经理",
            operator_wechat_id="wxid_mgr_1",
            binding_state="bound",
            identity_confidence="simulated",
            allow_simulated_identity=True,
        )
        h = await issue_relay_handle(session, sub=sub, customer_name="陈女士", round_seq_hint=37)
        _, raw_pair_code, _ = await issue_operator_pairing(
            session,
            sub=sub,
            ws_hub=hub,
            expected_operator_display_name="王经理",
        )
        await session.commit()
        handle_code = h.handle_code

    legacy_woke = await record_device_notification_event(
        db,
        device_id=device_id,
        pkg="com.tencent.mm",
        title="旧版客户",
        text="旧单主号无来源字段兼容",
        ts_ms=1766230101000,
        payload={"source_msg_id": "legacy_notif_no_fields"},
        ws_hub=hub,
    )
    assert legacy_woke == [sub_id]

    async with db.session_factory() as session:
        sub_mid = await session.get(ServiceSubscription, sub_id)
        assert sub_mid is not None
        sub_mid.needs_unread_reconcile = False
        await session.commit()
        seq_before_bad = int(sub_mid.event_seq or 0)

    bad_payloads = [
        {"clone_slot": "primary", "android_user_id": 999, "is_clone": True},
        {"clone_slot": "primary", "wechat_clone_slot": "clone"},
        {"clone_slot": "clone", "android_user_id": 0},
        {"android_user_id": 0, "is_clone": True},
        {"clone_slot": "unknown"},
        {"wechat_clone_slot": "mirror"},
        {"clone_slot": ""},
        {"clone_slot": 123},
        {"android_user_id": -1},
        {"android_user_id": "bad"},
        {"android_user_id": True},
        {"android_user_id": 0, "user_id": 999},
        {"is_clone": "true"},
        {"is_clone": 1},
    ]
    for idx, bad_pl in enumerate(bad_payloads):
        pl_cust = {**bad_pl, "source_msg_id": f"bad_cust_{idx}"}
        assert (
            await record_device_notification_event(
                db,
                device_id=device_id,
                pkg="com.tencent.mm",
                title="错误来源客户",
                text=f"不能入库的正文_{idx}",
                ts_ms=1766230102000 + idx,
                payload=pl_cust,
                ws_hub=hub,
            )
            == []
        )
        pl_cmd = {
            **bad_pl,
            "source_msg_id": f"bad_cmd_{idx}",
            "sender_wechat_id": "wxid_mgr_1",
            "identity_confidence": "simulated",
        }
        assert (
            await record_device_notification_event(
                db,
                device_id=device_id,
                pkg="com.tencent.mm",
                title="王经理",
                text=f"接管 {handle_code}",
                ts_ms=1766230103000 + idx,
                payload=pl_cmd,
                ws_hub=hub,
            )
            == []
        )
        pl_pair = {**bad_pl, "source_msg_id": f"bad_pair_{idx}"}
        assert (
            await record_device_notification_event(
                db,
                device_id=device_id,
                pkg="com.tencent.mm",
                title="王经理",
                text=f"绑定 {raw_pair_code}",
                ts_ms=1766230104000 + idx,
                payload=pl_pair,
                ws_hub=hub,
            )
            == []
        )

    async with db.session_factory() as session:
        sub_after_bad = await session.get(ServiceSubscription, sub_id)
        assert sub_after_bad is not None
        assert int(sub_after_bad.event_seq or 0) == seq_before_bad
        assert sub_after_bad.needs_unread_reconcile is False
        assert (await session.execute(select(WeChatCsOperatorCommand))).scalars().all() == []
        assert (await session.execute(select(WeChatCsOperatorMessage))).scalars().all() == []
        pair_row = (
            await session.execute(
                select(WeChatCsOperatorPairing).where(WeChatCsOperatorPairing.subscription_id == sub_id)
            )
        ).scalar_one()
        assert pair_row.status == "pending"

    ok_cmd_woke = await record_device_notification_event(
        db,
        device_id=device_id,
        pkg="com.tencent.mm",
        title="王经理",
        text=f"接管 {handle_code}",
        ts_ms=1766230105000,
        payload={
            "clone_slot": "primary",
            "wechat_clone_slot": "primary",
            "android_user_id": 0,
            "is_clone": False,
            "sender_wechat_id": "wxid_mgr_1",
            "identity_confidence": "simulated",
            "source_msg_id": "valid_primary_cmd_1",
        },
        ws_hub=hub,
    )
    assert ok_cmd_woke == []
    async with db.session_factory() as session:
        cmds = list((await session.execute(select(WeChatCsOperatorCommand))).scalars().all())
        assert len(cmds) == 1
        assert cmds[0].subscription_id == sub_id


@pytest.mark.asyncio
async def test_expired_clone_without_dual_cap_blocks_sourceless_guess_and_expired_delivery(iso_env):
    db: DatabaseManager = iso_env["db"]
    hub = iso_env["ws_hub"]
    sub_primary_id = iso_env["sub_a_id"]
    device_id = iso_env["device_id"]

    async with db.session_factory() as session:
        sub_p = await session.get(ServiceSubscription, sub_primary_id)
        assert sub_p is not None
        sub_p.needs_unread_reconcile = False
        dev_row = await session.get(Device, device_id)
        assert dev_row is not None
        dev_row.capabilities = ["intent", "a11y"]
        await update_operator_relay_config(
            session,
            sub=sub_p,
            enabled=True,
            operator_id="op_mgr_exp",
            operator_display_name="王经理",
            operator_wechat_id="wxid_mgr_exp",
            binding_state="bound",
            identity_confidence="simulated",
            allow_simulated_identity=True,
        )
        await issue_relay_handle(session, sub=sub_p, customer_name="赵先生", round_seq_hint=41)
        sub_clone_exp = ServiceSubscription(
            user_id=iso_env["user_id"],
            tenant_id="ten_demo",
            service_code="wechat_cs",
            status="active",
            channel_type="device_wechat",
            bound_device_id=device_id,
            wechat_clone_slot="clone",
            wechat_id="wxid_clone_expired",
            wechat_account_name="已过期分身号",
            binding_version=1,
            expires_at=datetime.now(timezone.utc) - timedelta(hours=1),
            mode="hybrid",
            auto_reply_enabled=True,
            needs_unread_reconcile=False,
        )
        session.add(sub_clone_exp)
        await session.commit()
        sub_clone_exp_id = sub_clone_exp.id
        seq_p_before = int(sub_p.event_seq or 0)

    assert (
        await record_device_notification_event(
            db,
            device_id=device_id,
            pkg="com.tencent.mm",
            title="无来源客户",
            text="分身已过期且无dual能力，缺来源不能猜主号",
            ts_ms=1766230201000,
            payload={"source_msg_id": "exp_clone_sourceless_1"},
            ws_hub=hub,
        )
        == []
    )
    assert (
        await record_device_notification_event(
            db,
            device_id=device_id,
            pkg="com.tencent.mm",
            title="王经理",
            text="接管 041",
            ts_ms=1766230202000,
            payload={
                "source_msg_id": "exp_clone_sourceless_cmd",
                "sender_wechat_id": "wxid_mgr_exp",
                "identity_confidence": "simulated",
            },
            ws_hub=hub,
        )
        == []
    )

    assert (
        await record_device_notification_event(
            db,
            device_id=device_id,
            pkg="com.tencent.mm",
            title="过期分身消息",
            text="过期分身不能收也不得串主号",
            ts_ms=1766230203000,
            payload={"clone_slot": "clone", "android_user_id": 999, "is_clone": True, "source_msg_id": "exp_clone_only"},
            ws_hub=hub,
        )
        == []
    )

    async with db.session_factory() as session:
        p_mid = await session.get(ServiceSubscription, sub_primary_id)
        c_mid = await session.get(ServiceSubscription, sub_clone_exp_id)
        assert p_mid is not None and c_mid is not None
        assert p_mid.needs_unread_reconcile is True
        assert int(p_mid.event_seq or 0) == seq_p_before
        assert int(c_mid.event_seq or 0) == 0
        assert (await session.execute(select(WeChatCsOperatorCommand))).scalars().all() == []
        hints = list(
            (
                await session.execute(
                    select(WeChatCsInboundEvent).where(
                        WeChatCsInboundEvent.subscription_id.in_((sub_primary_id, sub_clone_exp_id)),
                        WeChatCsInboundEvent.event_type == "notification_hint",
                    )
                )
            ).scalars().all()
        )
        assert hints == []

    woke_primary = await record_device_notification_event(
        db,
        device_id=device_id,
        pkg="com.tencent.mm",
        title="明确主号消息",
        text="明确主号信号正常收",
        ts_ms=1766230204000,
        payload={"clone_slot": "primary", "android_user_id": 0, "is_clone": False, "source_msg_id": "exp_clone_primary_ok"},
        ws_hub=hub,
    )
    assert woke_primary == [sub_primary_id]

    async with db.session_factory() as session:
        c_obj = await session.get(ServiceSubscription, sub_clone_exp_id)
        dev_row = await session.get(Device, device_id)
        p_obj = await session.get(ServiceSubscription, sub_primary_id)
        assert c_obj is not None and dev_row is not None and p_obj is not None
        await session.delete(c_obj)
        dev_row.capabilities = ["intent", "a11y", "dual_wechat_present"]
        p_obj.needs_unread_reconcile = False
        await session.commit()
        seq_p_before_cap = int(p_obj.event_seq or 0)

    assert (
        await record_device_notification_event(
            db,
            device_id=device_id,
            pkg="com.tencent.mm",
            title="双开能力缺来源",
            text="只有1个主号但设备有dual_wechat_present且无来源不得猜",
            ts_ms=1766230205000,
            payload={"source_msg_id": "dual_cap_sourceless_1"},
            ws_hub=hub,
        )
        == []
    )
    async with db.session_factory() as session:
        p_after_cap = await session.get(ServiceSubscription, sub_primary_id)
        assert p_after_cap is not None
        assert p_after_cap.needs_unread_reconcile is True
        assert int(p_after_cap.event_seq or 0) == seq_p_before_cap
