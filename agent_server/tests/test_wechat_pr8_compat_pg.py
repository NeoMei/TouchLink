from __future__ import annotations

import asyncio
from datetime import datetime, timedelta, timezone
import json
import os
import shutil
import socket
import subprocess
import sys
import tempfile
from pathlib import Path
from typing import Any

for _raw_path in os.environ.get("TOUCHLINK_TEST_EXTRA_PYTHONPATH", "").split(os.pathsep):
    _candidate = Path(_raw_path.strip()) if _raw_path.strip() else None
    if _candidate is not None and _candidate.exists() and str(_candidate) not in sys.path:
        sys.path.insert(0, str(_candidate))

import httpx
import pytest
import uvicorn
import websockets
from sqlalchemy import select

from app.config import settings
from app.core.security import generate_token, hash_secret
from app.db.models import (
    Device,
    ServiceSubscription,
    WeChatCsChannelGrant,
    WeChatCsCustomer,
    WeChatCsDeviceAuthorization,
    WeChatCsEventLog,
    WeChatCsInboundEvent,
    WeChatCsRelaySession,
    utcnow,
)
from app.handlers.base import AppGroupConfig, RpcExecutionResult, TaskRuntimeContext
from app.handlers.wechat_cs_agent import WeChatCustomerServiceHandler
from app.main import create_app
from app.core.protocol import ObservationEnvelope, UiNode
from app.services.wechat_cs_channel import execute_idempotent_outbound_send
from app.services.wechat_operator_relay import issue_relay_handle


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


def _real_caps() -> list[str]:
    return [
        "intent",
        "a11y",
        "wechat_clone_isolation",
        "wechat_in_app_account_check",
        "wechat_stable_contact_id",
        "wechat_contact_profile_verify",
        "wechat_a11y_chat_backfill",
        "wechat_local_ocr_backfill",
    ]


class _CompatSimPhone:
    def __init__(self, ws_url: str, device_id: str, token: str, capabilities: list[str]) -> None:
        self.ws_url = ws_url
        self.device_id = device_id
        self.token = token
        self.capabilities = capabilities
        self.ws = None
        self._task: asyncio.Task[None] | None = None
        self._pending_acks: dict[str, asyncio.Future[dict[str, Any]]] = {}
        self.received_rpcs: list[dict[str, Any]] = []
        self.stage = "home"
        self.logged_in_wechat_id = "wxid_cs_compat"
        self.active_clone_slot = "primary"
        self.active_chat_title = ""
        self.active_verified_stable_id = ""
        self.contacts: dict[str, tuple[str, str]] = {}
        self.last_typed = ""
        self.chat_inputs: dict[tuple[str, str], str] = {}
        self.sent_records: list[tuple[str, str, str]] = []

    async def connect(self) -> dict[str, Any]:
        self.ws = await websockets.connect(
            f"{self.ws_url}?device_id={self.device_id}",
            additional_headers={"Authorization": f"Bearer {self.token}"},
        )
        self._task = asyncio.create_task(self._recv_loop())
        return await self._call(
            "device.register",
            {
                "device_id": self.device_id,
                "device_type": "phone",
                "model": "OnePlus PJD110",
                "android_api": 36,
                "capabilities": self.capabilities,
                "supported_methods": ["action.exec", "observe.snapshot"],
            },
        )

    async def close(self) -> None:
        if self._task is not None:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
                pass
        if self.ws is not None:
            await self.ws.close()

    async def _call(self, method: str, params: dict[str, Any], req_id: str | None = None) -> dict[str, Any]:
        rid = req_id or f"req_{len(self._pending_acks) + 1}_{method}"
        fut: asyncio.Future[dict[str, Any]] = asyncio.get_running_loop().create_future()
        self._pending_acks[rid] = fut
        await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "method": method, "params": params}))
        return await asyncio.wait_for(fut, timeout=15.0)

    async def push_event(self, event_type: str, payload: dict[str, Any], req_id: str, *, method: str = "event.push") -> dict[str, Any]:
        return await self._call(method, {"type": event_type, "payload": payload}, req_id=req_id)

    def _obs(self, nodes: list[dict[str, Any]]) -> dict[str, Any]:
        return {
            "pkg": "com.tencent.mm",
            "activity": ".ui.LauncherUI",
            "screen_w": 1080,
            "screen_h": 2400,
            "node_count": len(nodes),
            "active_clone_slot": self.active_clone_slot,
            "logged_in_wechat_id": self.logged_in_wechat_id,
            "stable_contact_id_verified": bool(self.active_verified_stable_id),
            "verified_stable_contact_id": self.active_verified_stable_id,
            "nodes": nodes,
        }

    async def _handle_rpc(self, frame: dict[str, Any]) -> None:
        self.received_rpcs.append(frame)
        rid = frame.get("id")
        method = frame.get("method")
        if method == "action.exec":
            act = (frame.get("params") or {}).get("action") or {}
            atype = act.get("type")
            if atype == "open_app":
                self.stage = "home"
                await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True}}))
            elif atype == "set_text":
                txt = str(act.get("text") or "")
                self.last_typed = txt
                if self.stage == "search":
                    self.stage = "search_results"
                    self._pending_search_query = txt
                elif self.stage == "chat":
                    chat_key = (self.active_chat_title, self.active_verified_stable_id)
                    prev = "" if act.get("clear_first") else self.chat_inputs.get(chat_key, "")
                    self.chat_inputs[chat_key] = f"{prev}{txt}"
                await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True}}))
            elif atype == "tap":
                x, y = int(act.get("x") or 0), int(act.get("y") or 0)
                if self.stage == "home" and x >= 700 and y <= 200:
                    self.stage = "search"
                    await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True}}))
                elif self.stage == "search_results":
                    q = getattr(self, "_pending_search_query", "")
                    if q in self.contacts:
                        self.active_chat_title, self.active_verified_stable_id = self.contacts[q]
                    self.stage = "chat"
                    await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True}}))
                elif self.stage == "chat" and x >= 750 and y >= 850:
                    chat_key = (self.active_chat_title, self.active_verified_stable_id)
                    sent_text = self.chat_inputs.pop(chat_key, "")
                    if sent_text:
                        self.sent_records.append((self.active_chat_title, self.active_verified_stable_id, sent_text))
                    obs_nodes = [
                        {"cls": "android.widget.TextView", "text": "返回", "desc": "返回", "bounds": [20, 40, 120, 110]},
                        {"cls": "android.widget.TextView", "text": self.active_chat_title, "bounds": [300, 40, 700, 110]},
                    ]
                    if sent_text:
                        obs_nodes.append({"cls": "android.widget.TextView", "text": sent_text, "bounds": [400, 600, 950, 700]})
                    obs_nodes.extend(
                        [
                            {"cls": "android.widget.EditText", "text": "", "hint": "输入消息", "bounds": [120, 880, 760, 960]},
                            {"cls": "android.widget.Button", "text": "发送", "bounds": [800, 880, 960, 960]},
                        ]
                    )
                    obs = self._obs(obs_nodes)
                    await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True, "observation": obs}}))
                else:
                    await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True}}))
        elif method == "observe.snapshot":
            if self.stage == "home":
                nodes = [
                    {"cls": "android.widget.TextView", "text": "搜索", "desc": "搜索", "bounds": [860, 40, 960, 110]},
                    {"cls": "android.widget.TextView", "text": "微信", "bounds": [50, 920, 200, 980]},
                    {"cls": "android.widget.TextView", "text": "通讯录", "bounds": [300, 920, 450, 980]},
                ]
            elif self.stage == "search":
                nodes = [{"cls": "android.widget.EditText", "hint": "搜索", "text": "", "bounds": [120, 60, 850, 130]}]
            elif self.stage == "search_results":
                q = getattr(self, "_pending_search_query", "")
                if q in self.contacts:
                    cname, wxid = self.contacts[q]
                    nodes = [
                        {"cls": "android.widget.TextView", "text": "联系人", "bounds": [60, 180, 300, 230]},
                        {"cls": "android.widget.TextView", "text": cname, "bounds": [140, 250, 760, 300]},
                    ]
                    if wxid:
                        nodes.append({"cls": "android.widget.TextView", "text": f"微信号：{wxid}", "bounds": [140, 305, 760, 345]})
                else:
                    nodes = [{"cls": "android.widget.TextView", "text": "联系人", "bounds": [60, 180, 300, 230]}]
            else:
                cur_input = self.chat_inputs.get((self.active_chat_title, self.active_verified_stable_id), "")
                nodes = [
                    {"cls": "android.widget.TextView", "text": "返回", "desc": "返回", "bounds": [20, 40, 120, 110]},
                    {"cls": "android.widget.TextView", "text": self.active_chat_title, "bounds": [300, 40, 700, 110]},
                    {"cls": "android.widget.EditText", "text": cur_input, "hint": "输入消息", "bounds": [120, 880, 760, 960]},
                    {"cls": "android.widget.Button", "text": "发送", "bounds": [800, 880, 960, 960]},
                ]
            await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True, "observation": self._obs(nodes)}}))

    async def _recv_loop(self) -> None:
        assert self.ws is not None
        rpc_tasks: set[asyncio.Task[None]] = set()
        try:
            async for raw in self.ws:
                frame = json.loads(raw)
                rid = frame.get("id")
                method = frame.get("method")
                if not method and rid and rid in self._pending_acks:
                    fut = self._pending_acks.pop(rid)
                    if not fut.done():
                        fut.set_result(frame)
                    continue
                if method in ("action.exec", "observe.snapshot"):
                    t = asyncio.create_task(self._handle_rpc(frame))
                    rpc_tasks.add(t)
                    t.add_done_callback(rpc_tasks.discard)
        finally:
            for t in list(rpc_tasks):
                t.cancel()


@pytest.fixture
async def pg_compat_env():
    pytest.importorskip("asyncpg")
    initdb_bin, pg_ctl_bin = _resolve_pg_bin_pair()
    if not initdb_bin or not pg_ctl_bin:
        pytest.skip("PostgreSQL binaries not configured")

    tmpdir = Path(tempfile.mkdtemp(prefix="tl-pg-compat-"))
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

    orig_db_url = settings.database_url
    orig_boot = settings.bootstrap_demo_data
    orig_llm = settings.llm_api_key
    orig_env = settings.app_env
    db_url = f"postgresql+asyncpg://touchlink:tl_test_pw@127.0.0.1:{pg_port}/postgres"
    app = create_app(
        database_url=db_url,
        redis_url="",
        bootstrap_demo=True,
        start_background_loops=False,
    )
    port = _free_port()
    config = uvicorn.Config(app, host="127.0.0.1", port=port, log_level="warning")
    server = uvicorn.Server(config)
    srv_task = asyncio.create_task(server.serve())

    try:
        for _ in range(100):
            if server.started:
                break
            await asyncio.sleep(0.05)
        assert server.started

        base_url = f"http://127.0.0.1:{port}"
        ws_url = f"ws://127.0.0.1:{port}/ws/v1/device"
        async with httpx.AsyncClient(base_url=base_url, timeout=15.0) as client:
            login = await client.post("/api/v1/auth/dev-login", json={"username": "compat_pg_ops", "role": "admin"})
            hdr = {"Authorization": f"Bearer {login.json()['access_token']}"}
            user_id = login.json()["user"]["id"]
            tenant_id = login.json()["user"]["tenant_id"]
            ws0 = (await client.get("/api/v1/services/wechat-cs", headers=hdr)).json()
            sub_id = ws0["subscription"]["id"]
            old_tok = "devtok_pg_old_01"
            new_tok = "devtok_pg_new_02"
            sim_tok = "devtok_pg_sim_03"
            async with app.state.db.session_factory() as session:
                session.add_all(
                    [
                        Device(
                            id="dev-pg-old-01",
                            owner_user_id=user_id,
                            tenant_id=tenant_id,
                            pool_name="standard",
                            device_type="phone",
                            token_hash=hash_secret(old_tok),
                            capabilities=["intent", "a11y"],
                            status="offline",
                        ),
                        Device(
                            id="dev-pg-new-02",
                            owner_user_id=user_id,
                            tenant_id=tenant_id,
                            pool_name="standard",
                            device_type="phone",
                            token_hash=hash_secret(new_tok),
                            capabilities=_real_caps(),
                            status="offline",
                        ),
                        Device(
                            id="dev-pg-sim-03",
                            owner_user_id=user_id,
                            tenant_id=tenant_id,
                            pool_name="standard",
                            device_type="phone",
                            token_hash=hash_secret(sim_tok),
                            capabilities=["intent", "a11y", "simulated_test_device"],
                            status="offline",
                        ),
                    ]
                )
                await session.commit()
            await client.put(
                "/api/v1/services/wechat-cs/config",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "mode": "external_mcp",
                    "external_reply_only": True,
                    "auto_reply_enabled": False,
                    "bound_device_id": "dev-pg-old-01",
                    "wechat_account_name": "兼容客服主号",
                    "wechat_id": "wxid_cs_compat",
                    "wechat_clone_slot": "primary",
                },
            )
            mcp_tok = (
                await client.post(f"/api/v1/services/wechat-cs/mcp-token/rotate?subscription_id={sub_id}", headers=hdr)
            ).json()["mcp_token"]
            yield {
                "app": app,
                "db": app.state.db,
                "ws_hub": app.state.ws_hub,
                "client": client,
                "hdr": hdr,
                "mcp_hdr": {"Authorization": f"Bearer {mcp_tok}"},
                "user_id": user_id,
                "tenant_id": tenant_id,
                "sub_id": sub_id,
                "ws_url": ws_url,
                "old_tok": old_tok,
                "new_tok": new_tok,
                "sim_tok": sim_tok,
            }
    finally:
        settings.app_env = orig_env
        server.should_exit = True
        await srv_task
        settings.database_url = orig_db_url
        settings.bootstrap_demo_data = orig_boot
        settings.llm_api_key = orig_llm
        subprocess.run([pg_ctl_bin, "-D", str(pgdata), "stop", "-m", "immediate"], capture_output=True)
        shutil.rmtree(tmpdir, ignore_errors=True)


@pytest.mark.asyncio
async def test_outbound_prod_legacy_compat_and_strict_non_downgrade_pg(pg_compat_env):
    c: httpx.AsyncClient = pg_compat_env["client"]
    hdr = pg_compat_env["hdr"]
    mcp_hdr = pg_compat_env["mcp_hdr"]
    sub_id = pg_compat_env["sub_id"]
    db = pg_compat_env["db"]
    ws_hub = pg_compat_env["ws_hub"]

    old_phone = _CompatSimPhone(pg_compat_env["ws_url"], "dev-pg-old-01", pg_compat_env["old_tok"], ["intent", "a11y"])
    old_phone.contacts["旧版客户林女士"] = ("旧版客户林女士", "")
    new_phone = _CompatSimPhone(pg_compat_env["ws_url"], "dev-pg-new-02", pg_compat_env["new_tok"], _real_caps())
    sim_phone = _CompatSimPhone(
        pg_compat_env["ws_url"],
        "dev-pg-sim-03",
        pg_compat_env["sim_tok"],
        ["intent", "a11y", "simulated_test_device"],
    )
    sim_phone.contacts["旧版客户林女士"] = ("旧版客户林女士", "")

    await old_phone.connect()
    await new_phone.connect()
    await sim_phone.connect()
    orig_env = settings.app_env
    try:
        settings.app_env = "prod"
        assert settings.is_prod is True

        legacy_ok = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "prod_legacy_ok_1",
                    "customer_name": "旧版客户林女士",
                    "reply_text": "您好，旧版兼容流程正常回复",
                },
            )
        ).json()
        assert legacy_ok["ok"] is True
        assert legacy_ok["outbound"]["status"] == "ui_displayed"
        assert "stable_contact_verified" not in legacy_ok["outbound"]["verification"]
        assert old_phone.sent_records == [("旧版客户林女士", "", "您好，旧版兼容流程正常回复")]

        async with db.session_factory() as session:
            session.add_all(
                [
                    WeChatCsCustomer(
                        subscription_id=sub_id,
                        user_id=pg_compat_env["user_id"],
                        customer_name="同名旧客户",
                        customer_key="wxid:wxid_dup_old_1",
                        stable_contact_id="wxid_dup_old_1",
                        stable_contact_verified=False,
                    ),
                    WeChatCsCustomer(
                        subscription_id=sub_id,
                        user_id=pg_compat_env["user_id"],
                        customer_name="同名旧客户",
                        customer_key="wxid:wxid_dup_old_2",
                        stable_contact_id="wxid_dup_old_2",
                        stable_contact_verified=False,
                    ),
                ]
            )
            await session.commit()

        dup_blk = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "prod_legacy_dup_blk",
                    "customer_name": "同名旧客户",
                    "reply_text": "不得仅凭名字消歧",
                },
            )
        ).json()
        assert dup_blk["ok"] is False
        assert dup_blk["error_code"] == "AMBIGUOUS_CUSTOMER"

        explicit_stable_blk = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "prod_explicit_stable_blk",
                    "customer_name": "稳定身份客户",
                    "customer_ref": "stable:wxid_explicit_unverified",
                    "reply_text": "未核验不得发",
                },
            )
        ).json()
        assert explicit_stable_blk["ok"] is False
        assert explicit_stable_blk["error_code"] == "STABLE_CONTACT_UNVERIFIED"

        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            assert sub is not None
            sim_relay_blk = await execute_idempotent_outbound_send(
                db,
                ws_hub,
                sub=sub,
                customer_name="旧版客户林女士",
                reply_text="生产禁模拟中继",
                client_request_id="prod_sim_relay_blk",
                actor="human_operator_relay",
                relay_authorization={"operator_id": "op_1", "handle_code": "001", "identity_confidence": "simulated"},
            )
            assert sim_relay_blk["ok"] is False
            assert sim_relay_blk["error_code"] == "SIMULATED_IDENTITY_FORBIDDEN"

            sub.bound_device_id = "dev-pg-sim-03"
            await session.commit()

        sim_dev_blk = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "prod_sim_dev_blk",
                    "customer_name": "旧版客户林女士",
                    "reply_text": "生产禁模拟设备",
                },
            )
        ).json()
        assert sim_dev_blk["ok"] is False
        assert sim_dev_blk["error_code"] == "SIMULATED_IDENTITY_FORBIDDEN"
        assert sim_phone.sent_records == []

        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            assert sub is not None
            sub.bound_device_id = "dev-pg-new-02"
            await session.commit()

        new_dev_blk = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "prod_new_dev_blk",
                    "customer_name": "新设备未核验客户",
                    "reply_text": "具备核验能力不得降级",
                },
            )
        ).json()
        assert new_dev_blk["ok"] is False
        assert new_dev_blk["error_code"] == "STABLE_CONTACT_UNVERIFIED"

        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            assert sub is not None
            sub.bound_device_id = "dev-pg-old-01"
            sub.channel_config_json = {"strict_stable_contact_outbound": True}
            await session.commit()

        strict_cfg_blk = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "prod_strict_cfg_blk",
                    "customer_name": "严格模式客户",
                    "reply_text": "严格模式不得降级",
                },
            )
        ).json()
        assert strict_cfg_blk["ok"] is False
        assert strict_cfg_blk["error_code"] == "STABLE_CONTACT_UNVERIFIED"

        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            assert sub is not None
            sub.channel_config_json = {}
            await session.commit()

        await c.put(
            "/api/v1/services/wechat-cs/operator-relay/config",
            headers=hdr,
            json={"subscription_id": sub_id, "enabled": True},
        )
        relay_enabled_blk = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "prod_relay_enabled_blk",
                    "customer_name": "中继开启客户",
                    "reply_text": "中继开启不得降级",
                },
            )
        ).json()
        assert relay_enabled_blk["ok"] is False
        assert relay_enabled_blk["error_code"] == "STABLE_CONTACT_UNVERIFIED"

        await c.put(
            "/api/v1/services/wechat-cs/operator-relay/config",
            headers=hdr,
            json={"subscription_id": sub_id, "enabled": False},
        )
        sb_plain = generate_token("tl_sb")
        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            assert sub is not None
            auth_row = WeChatCsDeviceAuthorization(
                device_code_hash=hash_secret(generate_token("tl_sbd")),
                user_code="SBPG0001",
                status="consumed",
                subscription_id=sub.id,
                user_id=sub.user_id,
                expires_at=utcnow() + timedelta(minutes=5),
            )
            session.add(auth_row)
            await session.flush()
            session.add(
                WeChatCsChannelGrant(
                    subscription_id=sub.id,
                    active_subscription_id=sub.id,
                    user_id=sub.user_id,
                    authorization_id=auth_row.id,
                    provider="superbots",
                    token_hash=hash_secret(sb_plain),
                    token_prefix=f"{sb_plain[:10]}...",
                    binding_version=int(sub.binding_version or 1),
                    bound_device_id=sub.bound_device_id,
                    wechat_account_name=sub.wechat_account_name,
                    wechat_id=sub.wechat_id,
                    wechat_clone_slot=sub.wechat_clone_slot or "primary",
                )
            )
            await session.commit()

        sb_blk = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers={"Authorization": f"Bearer {sb_plain}"},
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "prod_superbots_blk",
                    "customer_name": "SuperBots客户",
                    "reply_text": "SuperBots不得降级",
                },
            )
        ).json()
        assert sb_blk["ok"] is False
        assert sb_blk["error_code"] == "STABLE_CONTACT_UNVERIFIED"
    finally:
        settings.app_env = orig_env
        await old_phone.close()
        await new_phone.close()
        await sim_phone.close()


@pytest.mark.asyncio
async def test_issue_relay_handle_concurrent_serialization_idempotency_pause_and_compat_pg(pg_compat_env, tmp_path: Path):
    c: httpx.AsyncClient = pg_compat_env["client"]
    hdr = pg_compat_env["hdr"]
    mcp_hdr = pg_compat_env["mcp_hdr"]
    sub_id = pg_compat_env["sub_id"]
    db = pg_compat_env["db"]

    await c.put(
        "/api/v1/services/wechat-cs/config",
        headers=hdr,
        json={
            "subscription_id": sub_id,
            "bound_device_id": "dev-pg-new-02",
            "wechat_account_name": "兼容客服主号",
            "wechat_id": "wxid_cs_compat",
            "wechat_clone_slot": "primary",
        },
    )
    await c.put(
        "/api/v1/services/wechat-cs/operator-relay/config",
        headers=hdr,
        json={"subscription_id": sub_id, "enabled": True, "allow_simulated_identity": False},
    )

    phone = _CompatSimPhone(pg_compat_env["ws_url"], "dev-pg-new-02", pg_compat_env["new_tok"], _real_caps())
    phone.contacts["wxid_wang_mgr"] = ("王经理", "wxid_wang_mgr")
    phone.contacts["wxid_conc_a"] = ("并发客户甲", "wxid_conc_a")
    await phone.connect()

    try:
        pair_res = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/pairings",
                headers=mcp_hdr,
                json={"subscription_id": sub_id, "expected_operator_display_name": "王经理"},
            )
        ).json()
        pairing_id = pair_res["pairing"]["id"]
        pairing_code = pair_res["pairing_code"]

        mgr_ctv = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "operator",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_compat",
                    "stable_contact_id": "wxid_wang_mgr",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "王经理",
                    "pairing_code": pairing_code,
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_mgr_compat_1",
                },
                req_id="ctv_mgr_compat_1",
            )
        )["result"]
        assert mgr_ctv["ok"] is True

        tn = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/notices",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "kind": "binding_test_notice",
                "text": "并发测试配对确认通知",
                "client_request_id": "tn_compat_1",
            },
        )
        assert tn.status_code == 200
        assert tn.json()["delivery_status"] == "ui_displayed"

        conf = await c.post(
            f"/api/v1/services/wechat-cs/operator-relay/pairings/{pairing_id}/confirm",
            headers=mcp_hdr,
            json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
        )
        assert conf.status_code == 200
        assert conf.json()["operator_relay"]["binding_state"] == "bound"

        cust_a_ctv = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_compat",
                    "stable_contact_id": "wxid_conc_a",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "并发客户甲",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_conc_a",
                },
                req_id="ctv_conc_a",
            )
        )["result"]
        assert cust_a_ctv["ok"] is True

        r1, r2 = await asyncio.gather(
            c.post(
                "/api/v1/services/wechat-cs/operator-relay/handles/issue",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "customer_ref": "stable:wxid_conc_a",
                    "round_seq_hint": 37,
                    "pause_customer": True,
                    "reason": "并发转交甲",
                },
            ),
            c.post(
                "/api/v1/services/wechat-cs/operator-relay/handles/issue",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "customer_name": "并发客户乙",
                    "round_seq_hint": 37,
                    "pause_customer": True,
                    "reason": "并发转交乙",
                },
            ),
        )
        assert r1.status_code == 201, r1.text
        assert r2.status_code == 201, r2.text
        h1 = r1.json()["handle"]
        h2 = r2.json()["handle"]
        assert {h1["round_seq"], h2["round_seq"]} == {37, 38}
        assert {h1["handle_code"], h2["handle_code"]} == {"037", "038"}
        assert h1["customer_id"] != h2["customer_id"]

        idem1, idem2 = await asyncio.gather(
            c.post(
                "/api/v1/services/wechat-cs/operator-relay/handles/issue",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "customer_name": "幂等客户丙",
                    "client_request_id": "pg_idem_conc_1",
                    "pause_customer": True,
                },
            ),
            c.post(
                "/api/v1/services/wechat-cs/operator-relay/handles/issue",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "customer_name": "幂等客户丙",
                    "client_request_id": "pg_idem_conc_1",
                    "pause_customer": True,
                },
            ),
        )
        assert idem1.status_code == 201 and idem2.status_code == 201
        hi1 = idem1.json()["handle"]
        hi2 = idem2.json()["handle"]
        assert hi1["id"] == hi2["id"]
        assert hi1["round_seq"] == hi2["round_seq"] == 39
        assert hi1["handle_code"] == hi2["handle_code"] == "039"

        async with db.session_factory() as session:
            c_bing = (
                await session.execute(
                    select(WeChatCsCustomer).where(
                        WeChatCsCustomer.subscription_id == sub_id,
                        WeChatCsCustomer.customer_name == "幂等客户丙",
                    )
                )
            ).scalar_one()
            assert c_bing.human_takeover is True
            assert int(c_bing.takeover_version or 0) == 1

            sub_row = await session.get(ServiceSubscription, sub_id)
            assert sub_row is not None
            sub_row.status = "paused"
            await session.commit()

        paused_resp = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=hdr,
            json={"subscription_id": sub_id, "customer_name": "暂停保护客户"},
        )
        assert paused_resp.status_code == 409
        assert "SUBSCRIPTION_INACTIVE" in paused_resp.text

        async with db.session_factory() as session:
            sub_row = await session.get(ServiceSubscription, sub_id)
            assert sub_row is not None
            sub_row.status = "active"
            cur_bv = int(sub_row.binding_version or 1)
            await session.commit()

        op_live_ctv = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "operator",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_compat",
                    "stable_contact_id": "wxid_wang_mgr",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "王经理",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_mgr_live_compat_1",
                },
                req_id="ctv_mgr_live_compat_1",
            )
        )["result"]
        code_for_a = h1["handle_code"]
        tk_ack = (
            await phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": cur_bv,
                    "verified_wechat_id": "wxid_cs_compat",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_wang_mgr",
                    "role": "operator",
                    "observed_header_title": "王经理",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "op_live_tk_compat_1",
                    "content_text": f"接管 {code_for_a}",
                    "occurred_at": datetime.now(timezone.utc).isoformat(),
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "op_live_tk_compat_1",
                    "contact_verification_id": op_live_ctv["contact_verification_id"],
                },
                req_id="op_live_tk_compat_1",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert tk_ack["ok"] is True, tk_ack
        rep_ack = (
            await phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": cur_bv,
                    "verified_wechat_id": "wxid_cs_compat",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_wang_mgr",
                    "role": "operator",
                    "observed_header_title": "王经理",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "op_live_rep_compat_1",
                    "content_text": f"回 {code_for_a} 并发短号已核实发送",
                    "occurred_at": datetime.now(timezone.utc).isoformat(),
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "op_live_rep_compat_1",
                    "contact_verification_id": op_live_ctv["contact_verification_id"],
                },
                req_id="op_live_rep_compat_1",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert rep_ack["ok"] is True, rep_ack
        for _ in range(100):
            if any(rec == ("并发客户甲", "wxid_conc_a", "并发短号已核实发送") for rec in phone.sent_records):
                break
            await asyncio.sleep(0.05)
        assert any(rec == ("并发客户甲", "wxid_conc_a", "并发短号已核实发送") for rec in phone.sent_records)
    finally:
        await phone.close()

    sqlite_db = tmp_path / "relay_issue_sqlite.db"
    sq_app = create_app(
        database_url=f"sqlite+aiosqlite:///{sqlite_db}",
        redis_url="",
        bootstrap_demo=True,
        start_background_loops=False,
    )
    async with sq_app.router.lifespan_context(sq_app):
        from httpx import ASGITransport

        async with httpx.AsyncClient(transport=ASGITransport(app=sq_app), base_url="http://127.0.0.1") as sq_client:
            sq_login = await sq_client.post("/api/v1/auth/dev-login", json={"username": "sq_relay_ops", "role": "admin"})
            sq_hdr = {"Authorization": f"Bearer {sq_login.json()['access_token']}"}
            sq_sub_id = (await sq_client.get("/api/v1/services/wechat-cs", headers=sq_hdr)).json()["subscription"]["id"]
            await sq_client.put(
                "/api/v1/services/wechat-cs/operator-relay/config",
                headers=sq_hdr,
                json={
                    "subscription_id": sq_sub_id,
                    "enabled": True,
                    "operator_id": "op_sq",
                    "operator_display_name": "王经理",
                    "operator_wechat_id": "wxid_wang_sq",
                    "binding_state": "bound",
                    "allow_simulated_identity": True,
                    "identity_confidence": "simulated",
                },
            )
            sr1, sr2 = await asyncio.gather(
                sq_client.post(
                    "/api/v1/services/wechat-cs/operator-relay/handles/issue",
                    headers=sq_hdr,
                    json={"subscription_id": sq_sub_id, "customer_name": "SQLite客户A", "round_seq_hint": 10, "pause_customer": True},
                ),
                sq_client.post(
                    "/api/v1/services/wechat-cs/operator-relay/handles/issue",
                    headers=sq_hdr,
                    json={"subscription_id": sq_sub_id, "customer_name": "SQLite客户B", "round_seq_hint": 10, "pause_customer": True},
                ),
            )
            assert sr1.status_code == 201, sr1.text
            assert sr2.status_code == 201, sr2.text
            assert {sr1.json()["handle"]["round_seq"], sr2.json()["handle"]["round_seq"]} == {10, 11}
            assert {sr1.json()["handle"]["handle_code"], sr2.json()["handle"]["handle_code"]} == {"010", "011"}


@pytest.mark.parametrize("patrol_mode", ["hybrid", "official_agent"])
@pytest.mark.asyncio
async def test_patrol_skips_ambiguous_same_name_customers_and_continues_pg(pg_compat_env, patrol_mode: str):
    c: httpx.AsyncClient = pg_compat_env["client"]
    hdr = pg_compat_env["hdr"]
    sub_id = pg_compat_env["sub_id"]
    db = pg_compat_env["db"]

    await c.put(
        "/api/v1/services/wechat-cs/config",
        headers=hdr,
        json={
            "subscription_id": sub_id,
            "mode": patrol_mode,
            "external_reply_only": False,
            "auto_reply_enabled": True,
        },
    )

    async with db.session_factory() as session:
        dup_rows = list(
            (
                await session.execute(
                    select(WeChatCsCustomer).where(
                        WeChatCsCustomer.subscription_id == sub_id,
                        WeChatCsCustomer.customer_name == "张伟",
                    )
                )
            ).scalars().all()
        )
        if not dup_rows:
            session.add_all(
                [
                    WeChatCsCustomer(
                        subscription_id=sub_id,
                        user_id=pg_compat_env["user_id"],
                        customer_name="张伟",
                        customer_key="wxid:wxid_patrol_zw_1",
                        stable_contact_id="wxid_patrol_zw_1",
                        stable_contact_verified=True,
                        stable_contact_binding_version=1,
                    ),
                    WeChatCsCustomer(
                        subscription_id=sub_id,
                        user_id=pg_compat_env["user_id"],
                        customer_name="张伟",
                        customer_key="wxid:wxid_patrol_zw_2",
                        stable_contact_id="wxid_patrol_zw_2",
                        stable_contact_verified=True,
                        stable_contact_binding_version=1,
                    ),
                ]
            )
            await session.commit()

    handler = WeChatCustomerServiceHandler(db_override=db)
    handler.llm.api_key = ""
    grp = AppGroupConfig(
        code="wechat_cs_agent",
        name="WeChat CS",
        target_packages=["com.tencent.mm"],
        policy={"humanize": "stealth"},
        handler_type="wechat_cs_agent",
        handler_config={},
    )
    target_other = f"正常客户_{patrol_mode}"
    home_obs = ObservationEnvelope(
        screen_w=1080,
        screen_h=2400,
        nodes=[
            UiNode(text="张伟 未读 你好在吗", bounds=[100, 320, 900, 440]),
            UiNode(text=f"{target_other} 未读 请问发货吗", bounds=[100, 500, 900, 620]),
            UiNode(text="微信", bounds=[50, 2240, 220, 2360]),
            UiNode(text="通讯录", bounds=[300, 2240, 500, 2360]),
        ],
    )
    ctx_home = TaskRuntimeContext(
        task_id=f"tsk_home_{patrol_mode}",
        tenant_id=pg_compat_env["tenant_id"],
        device_id="dev-pg-old-01",
        app_group_code="wechat_cs_agent",
        input_payload={"subscription_id": sub_id, "user_id": pg_compat_env["user_id"], "max_replies": 1, "dry_run": False},
        context_state={"stage": "check_wechat_home", "handled": [], "visited_customers": []},
        step_count=1,
        max_steps=20,
    )
    d1 = await handler.on_observation(ctx_home, grp, home_obs, RpcExecutionResult(ok=True))
    assert d1.kind == "exec"
    assert d1.context_patch["active_customer"] == target_other
    assert any(item["customer"] == "张伟" and item["skipped"] is True for item in d1.context_patch["handled"])

    chat_other_obs = ObservationEnvelope(
        screen_w=1080,
        screen_h=2400,
        nodes=[
            UiNode(text=target_other, bounds=[200, 80, 500, 150]),
            UiNode(cls="android.widget.EditText", text="", bounds=[150, 2200, 820, 2340]),
            UiNode(cls="android.widget.Button", text="发送", bounds=[860, 2200, 1040, 2340]),
        ],
    )
    ctx_other = TaskRuntimeContext(
        task_id=f"tsk_home_{patrol_mode}",
        tenant_id=pg_compat_env["tenant_id"],
        device_id="dev-pg-old-01",
        app_group_code="wechat_cs_agent",
        input_payload={"subscription_id": sub_id, "user_id": pg_compat_env["user_id"], "max_replies": 1, "dry_run": False},
        context_state=d1.context_patch,
        step_count=2,
        max_steps=20,
    )
    d2 = await handler.on_observation(ctx_other, grp, chat_other_obs, RpcExecutionResult(ok=True))
    assert d2.kind == "batch"
    assert d2.context_patch["handled"][-1]["customer"] == target_other
    assert d2.context_patch["handled"][-1].get("skipped") is not True

    chat_zw_obs = ObservationEnvelope(
        screen_w=1080,
        screen_h=2400,
        nodes=[
            UiNode(text="张伟", bounds=[200, 80, 500, 150]),
            UiNode(text="请问我的订单", bounds=[120, 360, 720, 440]),
            UiNode(cls="android.widget.EditText", text="", bounds=[150, 2200, 820, 2340]),
            UiNode(cls="android.widget.Button", text="发送", bounds=[860, 2200, 1040, 2340]),
        ],
    )
    ctx_direct = TaskRuntimeContext(
        task_id=f"tsk_direct_{patrol_mode}",
        tenant_id=pg_compat_env["tenant_id"],
        device_id="dev-pg-old-01",
        app_group_code="wechat_cs_agent",
        input_payload={"subscription_id": sub_id, "user_id": pg_compat_env["user_id"], "max_replies": 1, "dry_run": False},
        context_state={
            "stage": "read_and_reply",
            "active_customer": "张伟",
            "visited_customers": ["张伟"],
            "preview_text": "请问我的订单",
            "handled": [],
        },
        step_count=1,
        max_steps=20,
    )
    d_direct = await handler.on_observation(ctx_direct, grp, chat_zw_obs, RpcExecutionResult(ok=True))
    assert d_direct.kind == "exec"
    assert d_direct.directive["action"]["type"] == "press_back"
    assert d_direct.context_patch["stage"] == "return_to_home"
    assert d_direct.context_patch["handled"][0]["skipped"] is True

    async with db.session_factory() as session:
        zw_custs = list(
            (
                await session.execute(
                    select(WeChatCsCustomer).where(
                        WeChatCsCustomer.subscription_id == sub_id,
                        WeChatCsCustomer.customer_name == "张伟",
                    )
                )
            ).scalars().all()
        )
        assert len(zw_custs) == 2
        assert all(int(c_row.message_count or 0) == 0 for c_row in zw_custs)

        ambig_logs = list(
            (
                await session.execute(
                    select(WeChatCsEventLog).where(
                        WeChatCsEventLog.subscription_id == sub_id,
                        WeChatCsEventLog.customer_name == "张伟",
                        WeChatCsEventLog.status == "skipped_ambiguous",
                    )
                )
            ).scalars().all()
        )
        assert len(ambig_logs) >= 2
        assert all(l.action_taken == "skip" and "AMBIGUOUS_CUSTOMER" in l.action_detail for l in ambig_logs)
