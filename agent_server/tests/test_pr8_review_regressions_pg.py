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
from app.core.security import hash_secret
from app.db.models import (
    Device,
    ServiceSubscription,
    WeChatCsCustomer,
    WeChatCsEventLog,
    WeChatCsInboundEvent,
    WeChatCsOperatorCommand,
    WeChatCsOperatorPairing,
    WeChatCsOutboundMessage,
)
from app.gateway.ws_hub import RpcCallError
from app.main import create_app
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


class _SimRelayPhone:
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
        self.logged_in_wechat_id = "wxid_cs_pg"
        self.active_clone_slot = "primary"
        self.active_chat_title = ""
        self.active_verified_stable_id = ""
        self.contacts: dict[str, tuple[str, str]] = {}
        self.last_typed = ""
        self.chat_inputs: dict[tuple[str, str], str] = {}
        self.sent_records: list[tuple[str, str, str]] = []
        self.on_tap_send_hook = None
        self.on_rpc_hook = None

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

    async def send_event_no_wait(self, event_type: str, payload: dict[str, Any], req_id: str, *, method: str = "event.push") -> asyncio.Future[dict[str, Any]]:
        fut: asyncio.Future[dict[str, Any]] = asyncio.get_running_loop().create_future()
        self._pending_acks[req_id] = fut
        await self.ws.send(
            json.dumps(
                {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "method": method,
                    "params": {"type": event_type, "payload": payload},
                }
            )
        )
        return fut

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
        if self.on_rpc_hook is not None:
            res = self.on_rpc_hook(frame)
            if asyncio.iscoroutine(res):
                await res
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
                    if self.on_tap_send_hook is not None:
                        hook_res = self.on_tap_send_hook(frame)
                        if asyncio.iscoroutine(hook_res):
                            await hook_res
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
                        {"cls": "android.widget.TextView", "text": f"微信号：{wxid}", "bounds": [140, 305, 760, 345]},
                    ]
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
async def pg_reg_env():
    pytest.importorskip("asyncpg")
    initdb_bin, pg_ctl_bin = _resolve_pg_bin_pair()
    if not initdb_bin or not pg_ctl_bin:
        pytest.skip("PostgreSQL binaries not configured (set TOUCHLINK_TEST_PG_BIN_DIR or add initdb/pg_ctl to PATH)")

    tmpdir = Path(tempfile.mkdtemp(prefix="tl-pg-reg-"))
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
            login = await client.post("/api/v1/auth/dev-login", json={"username": "reg_pg_ops", "role": "admin"})
            hdr = {"Authorization": f"Bearer {login.json()['access_token']}"}
            ws0 = (await client.get("/api/v1/services/wechat-cs", headers=hdr)).json()
            sub_id = ws0["subscription"]["id"]
            real_tok = "devtok_pg_reg_real_01"
            async with app.state.db.session_factory() as session:
                session.add(
                    Device(
                        id="dev-pg-reg-01",
                        pool_name="standard",
                        device_type="phone",
                        token_hash=hash_secret(real_tok),
                        capabilities=_real_caps(),
                        status="offline",
                    )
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
                    "bound_device_id": "dev-pg-reg-01",
                    "wechat_account_name": "PG客服主号",
                    "wechat_id": "wxid_cs_pg",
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
                "sub_id": sub_id,
                "ws_url": ws_url,
                "real_tok": real_tok,
            }
    finally:
        server.should_exit = True
        await srv_task
        settings.database_url = orig_db_url
        settings.bootstrap_demo_data = orig_boot
        settings.llm_api_key = orig_llm
        subprocess.run([pg_ctl_bin, "-D", str(pgdata), "stop", "-m", "immediate"], capture_output=True)
        shutil.rmtree(tmpdir, ignore_errors=True)


@pytest.mark.asyncio
async def test_ws_overlapping_notifications_ordered_no_seq_collision_and_old_session_isolation_pg(pg_reg_env):
    sub_id = pg_reg_env["sub_id"]
    db = pg_reg_env["db"]
    ws_hub = pg_reg_env["ws_hub"]
    phone = _SimRelayPhone(pg_reg_env["ws_url"], "dev-pg-reg-01", pg_reg_env["real_tok"], _real_caps())
    await phone.connect()
    try:
        old_sess = ws_hub.get_session("dev-pg-reg-01")
        assert old_sess is not None

        futs = []
        for idx in range(12):
            futs.append(
                await phone.send_event_no_wait(
                    "NOTIFICATION_RECEIVED",
                    {
                        "pkg": "com.tencent.mm",
                        "title": f"客户{idx}",
                        "text": f"客户{idx}: 并发通知消息{idx}",
                        "ts_ms": 1766250000000 + idx,
                        "clone_slot": "primary",
                        "android_user_id": 0,
                        "source_proof": "notification_listener_user_handle",
                        "source_msg_id": f"burst_notif_{idx}",
                    },
                    req_id=f"notif_burst_{idx}",
                )
            )
        ping_ack = await phone._call("device.ping", {}, req_id="ping_mid_burst")
        assert ping_ack["result"]["ok"] is True

        acks = await asyncio.gather(*futs)
        assert all(a["result"]["ok"] is True and a["result"]["queued"] is True for a in acks)

        evs = []
        for _ in range(80):
            await asyncio.sleep(0.05)
            async with db.session_factory() as session:
                evs = list(
                    (
                        await session.execute(
                            select(WeChatCsInboundEvent)
                            .where(
                                WeChatCsInboundEvent.subscription_id == sub_id,
                                WeChatCsInboundEvent.event_type == "notification_hint",
                            )
                            .order_by(WeChatCsInboundEvent.seq.asc())
                        )
                    ).scalars().all()
                )
            if len(evs) == 12:
                break
        assert len(evs) == 12
        seqs = [int(e.seq) for e in evs]
        assert seqs == sorted(set(seqs))

        started = asyncio.Event()
        release = asyncio.Event()

        async def _slow_job() -> None:
            started.set()
            await release.wait()
            await ws_hub.call_rpc("dev-pg-reg-01", "observe.snapshot", {"include_tree": False})

        assert ws_hub.enqueue_session_job("dev-pg-reg-01", old_sess, _slow_job) is True
        await asyncio.wait_for(started.wait(), timeout=5.0)

        new_phone = _SimRelayPhone(pg_reg_env["ws_url"], "dev-pg-reg-01", pg_reg_env["real_tok"], _real_caps())
        await new_phone.connect()
        try:
            release.set()
            await asyncio.sleep(0.15)
            assert new_phone.received_rpcs == []
            with pytest.raises(RpcCallError):
                await ws_hub.send_raw("dev-pg-reg-01", {"jsonrpc": "2.0", "method": "stale.old"}, session=old_sess)
            assert new_phone.received_rpcs == []
        finally:
            await new_phone.close()
    finally:
        await phone.close()


@pytest.mark.asyncio
async def test_operator_account_change_clears_verified_device_and_requires_repairing_pg(pg_reg_env):
    c: httpx.AsyncClient = pg_reg_env["client"]
    hdr = pg_reg_env["hdr"]
    mcp_hdr = pg_reg_env["mcp_hdr"]
    sub_id = pg_reg_env["sub_id"]
    db = pg_reg_env["db"]
    ws_hub = pg_reg_env["ws_hub"]

    await c.put(
        "/api/v1/services/wechat-cs/operator-relay/config",
        headers=hdr,
        json={"subscription_id": sub_id, "enabled": True, "allow_simulated_identity": False},
    )

    phone = _SimRelayPhone(pg_reg_env["ws_url"], "dev-pg-reg-01", pg_reg_env["real_tok"], _real_caps())
    phone.contacts["wxid_wang_mgr"] = ("王经理", "wxid_wang_mgr")
    phone.contacts["wxid_li_mgr"] = ("李经理", "wxid_li_mgr")
    phone.contacts["wxid_cust_a"] = ("林女士", "wxid_cust_a")
    await phone.connect()
    try:
        pair1 = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/pairings",
                headers=mcp_hdr,
                json={"subscription_id": sub_id, "expected_operator_display_name": "王经理"},
            )
        ).json()
        p1_code = pair1["pairing_code"]
        p1_id = pair1["pairing"]["id"]

        ctv1 = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "manager",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_pg",
                    "stable_contact_id": "wxid_wang_mgr",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "王经理",
                    "pairing_code": p1_code,
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_p1_wang",
                },
                req_id="ctv_p1_wang",
            )
        )["result"]
        assert ctv1["ok"] is True
        old_op_ctv_id = ctv1["contact_verification_id"]

        tn1 = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/notices",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "kind": "binding_test_notice",
                    "text": "首次配对测试提醒",
                    "client_request_id": "tn_p1_wang",
                },
            )
        ).json()
        assert tn1["ok"] is True

        conf1 = (
            await c.post(
                f"/api/v1/services/wechat-cs/operator-relay/pairings/{p1_id}/confirm",
                headers=mcp_hdr,
                json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
            )
        ).json()
        assert conf1["ok"] is True
        assert conf1["operator_relay"]["identity_confidence"] == "verified_device"
        assert conf1["operator_relay"]["stable_contact_id_verified"] is True
        assert conf1["operator_relay"]["binding_state"] == "bound"

        stale_pair_pre = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/pairings",
                headers=mcp_hdr,
                json={"subscription_id": sub_id, "expected_operator_display_name": "临时未完成"},
            )
        ).json()["pairing"]["id"]

        bad_self_verify = await c.put(
            "/api/v1/services/wechat-cs/operator-relay/config",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "operator_wechat_id": "wxid_li_mgr",
                "identity_confidence": "verified_device",
            },
        )
        assert bad_self_verify.status_code == 400
        assert "DEVICE_VERIFICATION_REQUIRED" in bad_self_verify.text

        rebind = await c.put(
            "/api/v1/services/wechat-cs/operator-relay/config",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "operator_wechat_id": "wxid_li_mgr",
                "operator_display_name": "李经理",
                "binding_state": "bound",
            },
        )
        assert rebind.status_code == 200
        op_cfg = rebind.json()["operator_relay"]
        assert op_cfg["identity_confidence"] == "unverified"
        assert op_cfg["stable_contact_id_verified"] is False
        assert op_cfg["binding_state"] == "unbound"
        assert ws_hub.get_wechat_contact_verification("dev-pg-reg-01", old_op_ctv_id) is None

        async with db.session_factory() as session:
            stale_row = await session.get(WeChatCsOperatorPairing, stale_pair_pre)
            assert stale_row is not None
            assert stale_row.status == "invalidated"
            sub = await session.get(ServiceSubscription, sub_id)
            assert sub is not None
            with pytest.raises(ValueError, match="OPERATOR_UNBOUND"):
                await issue_relay_handle(session, sub=sub, customer_name="林女士")

        old_conf_replay = await c.post(
            f"/api/v1/services/wechat-cs/operator-relay/pairings/{p1_id}/confirm",
            headers=mcp_hdr,
            json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
        )
        assert old_conf_replay.status_code == 409
        assert "PAIRING_INVALIDATED" in old_conf_replay.text

        notice_blocked = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/notices",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "kind": "handoff_notice",
                "text": "换号后未重新配对不得发送",
                "client_request_id": "notice_after_rebind_blocked",
            },
        )
        assert notice_blocked.status_code in (400, 409)
        assert "OPERATOR_UNBOUND" in notice_blocked.text

        live_old_ctv = (
            await phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": int(rebind.json()["binding_version"]),
                    "verified_wechat_id": "wxid_cs_pg",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_wang_mgr",
                    "role": "operator",
                    "observed_header_title": "王经理",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "live_after_rebind_old",
                    "content_text": "接管 001",
                    "occurred_at": "2026-12-21T01:55:00Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "live_after_rebind_old",
                    "contact_verification_id": old_op_ctv_id,
                },
                req_id="live_after_rebind_old",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert live_old_ctv["ok"] is False
        assert live_old_ctv["error_code"] == "CONTACT_VERIFICATION_INVALID"

        pair2 = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/pairings",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "expected_operator_display_name": "李经理",
                    "expected_operator_wechat_id": "wxid_li_mgr",
                },
            )
        ).json()
        ctv2 = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "manager",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_pg",
                    "stable_contact_id": "wxid_li_mgr",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "李经理",
                    "pairing_code": pair2["pairing_code"],
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_p2_li",
                },
                req_id="ctv_p2_li",
            )
        )["result"]
        assert ctv2["ok"] is True

        tn2 = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/notices",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "kind": "binding_test_notice",
                    "text": "李经理重新配对测试提醒",
                    "client_request_id": "tn_p2_li",
                },
            )
        ).json()
        assert tn2["ok"] is True

        conf2 = (
            await c.post(
                f"/api/v1/services/wechat-cs/operator-relay/pairings/{pair2['pairing']['id']}/confirm",
                headers=mcp_hdr,
                json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
            )
        ).json()
        assert conf2["ok"] is True
        assert conf2["operator_relay"]["operator_wechat_id"] == "wxid_li_mgr"
        assert conf2["operator_relay"]["identity_confidence"] == "verified_device"
        assert conf2["operator_relay"]["stable_contact_id_verified"] is True
        assert conf2["operator_relay"]["binding_state"] == "bound"
    finally:
        await phone.close()


@pytest.mark.asyncio
async def test_operator_history_never_falls_back_to_same_name_audit_logs_pg(pg_reg_env):
    c: httpx.AsyncClient = pg_reg_env["client"]
    hdr = pg_reg_env["hdr"]
    mcp_hdr = pg_reg_env["mcp_hdr"]
    sub_id = pg_reg_env["sub_id"]
    db = pg_reg_env["db"]

    await c.put(
        "/api/v1/services/wechat-cs/operator-relay/config",
        headers=hdr,
        json={"subscription_id": sub_id, "enabled": True, "allow_simulated_identity": False},
    )

    phone = _SimRelayPhone(pg_reg_env["ws_url"], "dev-pg-reg-01", pg_reg_env["real_tok"], _real_caps())
    phone.contacts["wxid_wang_mgr"] = ("王经理", "wxid_wang_mgr")
    phone.contacts["wxid_zw_1"] = ("张伟", "wxid_zw_1")
    phone.contacts["wxid_zw_2"] = ("张伟", "wxid_zw_2")
    await phone.connect()
    try:
        pair = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/pairings",
                headers=mcp_hdr,
                json={"subscription_id": sub_id, "expected_operator_display_name": "王经理"},
            )
        ).json()
        op_ctv = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "manager",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_pg",
                    "stable_contact_id": "wxid_wang_mgr",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "王经理",
                    "pairing_code": pair["pairing_code"],
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_hist_mgr",
                },
                req_id="ctv_hist_mgr",
            )
        )["result"]
        assert op_ctv["ok"] is True

        tn = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/notices",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "kind": "binding_test_notice",
                    "text": "历史隔离测试提醒",
                    "client_request_id": "tn_hist_mgr",
                },
            )
        ).json()
        assert tn["ok"] is True

        conf = (
            await c.post(
                f"/api/v1/services/wechat-cs/operator-relay/pairings/{pair['pairing']['id']}/confirm",
                headers=mcp_hdr,
                json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
            )
        ).json()
        assert conf["ok"] is True
        cur_bv = int(conf["binding_version"])

        ctv_zw1 = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_pg",
                    "stable_contact_id": "wxid_zw_1",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "张伟",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_zw1",
                },
                req_id="ctv_zw1",
            )
        )["result"]
        assert ctv_zw1["ok"] is True

        ctv_zw2 = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_pg",
                    "stable_contact_id": "wxid_zw_2",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "张伟",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_zw2",
                },
                req_id="ctv_zw2",
            )
        )["result"]
        assert ctv_zw2["ok"] is True

        live_zw1 = (
            await phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": cur_bv,
                    "verified_wechat_id": "wxid_cs_pg",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_zw_1",
                    "role": "customer",
                    "observed_header_title": "张伟",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "zw1_live_1",
                    "content_text": "张伟一号订单保密内容",
                    "occurred_at": "2026-12-21T01:56:00Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "zw1_live_1",
                    "contact_verification_id": ctv_zw1["contact_verification_id"],
                },
                req_id="zw1_live_1",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert live_zw1["ok"] is True

        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            assert sub is not None
            session.add(
                WeChatCsEventLog(
                    subscription_id=sub_id,
                    user_id=sub.user_id,
                    device_id="dev-pg-reg-01",
                    actor="official_agent",
                    customer_name="张伟",
                    incoming_text="张伟审计日志旧消息",
                    reply_text="张伟审计日志旧回复",
                    status="replied",
                )
            )
            await issue_relay_handle(session, sub=sub, customer_ref="stable:wxid_zw_1", round_seq_hint=51)
            await issue_relay_handle(session, sub=sub, customer_ref="stable:wxid_zw_2", round_seq_hint=52)
            await session.commit()

        op_live_ctv = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "manager",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_pg",
                    "stable_contact_id": "wxid_wang_mgr",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "王经理",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_hist_mgr_live",
                },
                req_id="ctv_hist_mgr_live",
            )
        )["result"]

        hist2_ack = (
            await phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": cur_bv,
                    "verified_wechat_id": "wxid_cs_pg",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_wang_mgr",
                    "role": "operator",
                    "observed_header_title": "王经理",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "op_hist_zw2",
                    "content_text": "记录 052",
                    "occurred_at": "2026-12-21T01:56:10Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "op_hist_zw2",
                    "contact_verification_id": op_live_ctv["contact_verification_id"],
                },
                req_id="op_hist_zw2",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert hist2_ack["ok"] is True

        cmd2 = None
        for _ in range(80):
            await asyncio.sleep(0.05)
            async with db.session_factory() as session:
                cmd2 = (
                    await session.execute(
                        select(WeChatCsOperatorCommand).where(
                            WeChatCsOperatorCommand.subscription_id == sub_id,
                            WeChatCsOperatorCommand.source_msg_id == "op_hist_zw2",
                        )
                    )
                ).scalar_one_or_none()
            if cmd2 is not None and any("暂无已持久化消息" in r[2] for r in phone.sent_records):
                break
        assert cmd2 is not None
        assert cmd2.meta_json["total_messages"] == 0
        assert "no_persisted_inbound_events" in cmd2.meta_json["gaps"]
        assert "张伟一号订单保密内容" not in cmd2.response_text
        assert "张伟审计日志旧消息" not in cmd2.response_text
        assert "暂无已持久化消息" in cmd2.response_text

        hist1_ack = (
            await phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": cur_bv,
                    "verified_wechat_id": "wxid_cs_pg",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_wang_mgr",
                    "role": "operator",
                    "observed_header_title": "王经理",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "op_hist_zw1",
                    "content_text": "记录 051",
                    "occurred_at": "2026-12-21T01:56:15Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "op_hist_zw1",
                    "contact_verification_id": op_live_ctv["contact_verification_id"],
                },
                req_id="op_hist_zw1",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert hist1_ack["ok"] is True

        cmd1 = None
        for _ in range(80):
            await asyncio.sleep(0.05)
            async with db.session_factory() as session:
                cmd1 = (
                    await session.execute(
                        select(WeChatCsOperatorCommand).where(
                            WeChatCsOperatorCommand.subscription_id == sub_id,
                            WeChatCsOperatorCommand.source_msg_id == "op_hist_zw1",
                        )
                    )
                ).scalar_one_or_none()
            if cmd1 is not None and any("张伟一号订单保密内容" in r[2] for r in phone.sent_records):
                break
        assert cmd1 is not None
        assert cmd1.meta_json["total_messages"] == 1
        assert "张伟一号订单保密内容" in cmd1.response_text
        assert "张伟审计日志旧消息" not in cmd1.response_text
    finally:
        await phone.close()


@pytest.mark.asyncio
async def test_ws_disconnect_cancels_inflight_send_persists_unknown_and_blocks_new_ws_borrow_pg(pg_reg_env):
    c: httpx.AsyncClient = pg_reg_env["client"]
    hdr = pg_reg_env["hdr"]
    mcp_hdr = pg_reg_env["mcp_hdr"]
    sub_id = pg_reg_env["sub_id"]
    db = pg_reg_env["db"]

    await c.put(
        "/api/v1/services/wechat-cs/operator-relay/config",
        headers=hdr,
        json={"subscription_id": sub_id, "enabled": True, "allow_simulated_identity": False},
    )

    phone1 = _SimRelayPhone(pg_reg_env["ws_url"], "dev-pg-reg-01", pg_reg_env["real_tok"], _real_caps())
    phone1.contacts["wxid_wang_mgr"] = ("王经理", "wxid_wang_mgr")
    phone1.contacts["wxid_lin_disc"] = ("林女士", "wxid_lin_disc")
    await phone1.connect()
    phone2 = None
    phone3 = None
    try:
        pair = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/pairings",
                headers=mcp_hdr,
                json={"subscription_id": sub_id, "expected_operator_display_name": "王经理"},
            )
        ).json()
        op_ctv = (
            await phone1.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "manager",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_pg",
                    "stable_contact_id": "wxid_wang_mgr",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "王经理",
                    "pairing_code": pair["pairing_code"],
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_disc_mgr",
                },
                req_id="ctv_disc_mgr",
            )
        )["result"]
        assert op_ctv["ok"] is True

        tn = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/notices",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "kind": "binding_test_notice",
                    "text": "断线收尾测试提醒",
                    "client_request_id": "tn_disc_mgr",
                },
            )
        ).json()
        assert tn["ok"] is True

        conf = (
            await c.post(
                f"/api/v1/services/wechat-cs/operator-relay/pairings/{pair['pairing']['id']}/confirm",
                headers=mcp_hdr,
                json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
            )
        ).json()
        assert conf["ok"] is True
        cur_bv = int(conf["binding_version"])

        cust_ctv = (
            await phone1.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_pg",
                    "stable_contact_id": "wxid_lin_disc",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "林女士",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_disc_cust",
                },
                req_id="ctv_disc_cust",
            )
        )["result"]
        assert cust_ctv["ok"] is True

        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            assert sub is not None
            await issue_relay_handle(session, sub=sub, customer_ref="stable:wxid_lin_disc", round_seq_hint=61)
            await session.commit()

        op_live_ctv = (
            await phone1.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "manager",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_pg",
                    "stable_contact_id": "wxid_wang_mgr",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "王经理",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_disc_mgr_live",
                },
                req_id="ctv_disc_mgr_live",
            )
        )["result"]

        tk_ack = (
            await phone1.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": cur_bv,
                    "verified_wechat_id": "wxid_cs_pg",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_wang_mgr",
                    "role": "operator",
                    "observed_header_title": "王经理",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "op_disc_tk_61",
                    "content_text": "接管 061",
                    "occurred_at": "2026-12-21T01:57:00Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "op_disc_tk_61",
                    "contact_verification_id": op_live_ctv["contact_verification_id"],
                },
                req_id="op_disc_tk_61",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert tk_ack["ok"] is True

        for _ in range(80):
            await asyncio.sleep(0.05)
            if any("已接管客户" in r[2] for r in phone1.sent_records):
                break

        tap_reached = asyncio.Event()
        hold_tap = asyncio.Event()

        async def _pause_on_tap(_frame):
            tap_reached.set()
            await hold_tap.wait()

        phone1.on_tap_send_hook = _pause_on_tap

        rep_ack = (
            await phone1.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": cur_bv,
                    "verified_wechat_id": "wxid_cs_pg",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_wang_mgr",
                    "role": "operator",
                    "observed_header_title": "王经理",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "op_disc_rep_61",
                    "content_text": "回 061 断线未知消息",
                    "occurred_at": "2026-12-21T01:57:05Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "op_disc_rep_61",
                    "contact_verification_id": op_live_ctv["contact_verification_id"],
                },
                req_id="op_disc_rep_61",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert rep_ack["ok"] is True
        await asyncio.wait_for(tap_reached.wait(), timeout=10.0)

        phone2 = _SimRelayPhone(pg_reg_env["ws_url"], "dev-pg-reg-01", pg_reg_env["real_tok"], _real_caps())
        phone2.contacts["wxid_wang_mgr"] = ("王经理", "wxid_wang_mgr")
        phone2.contacts["wxid_lin_disc"] = ("林女士", "wxid_lin_disc")
        await phone2.connect()
        hold_tap.set()

        out_row = None
        cmd_row = None
        for _ in range(80):
            await asyncio.sleep(0.05)
            async with db.session_factory() as session:
                out_row = (
                    await session.execute(
                        select(WeChatCsOutboundMessage)
                        .where(
                            WeChatCsOutboundMessage.subscription_id == sub_id,
                            WeChatCsOutboundMessage.reply_text == "断线未知消息",
                        )
                        .limit(1)
                    )
                ).scalar_one_or_none()
                cmd_row = (
                    await session.execute(
                        select(WeChatCsOperatorCommand)
                        .where(
                            WeChatCsOperatorCommand.subscription_id == sub_id,
                            WeChatCsOperatorCommand.source_msg_id == "op_disc_rep_61",
                        )
                        .limit(1)
                    )
                ).scalar_one_or_none()
            if out_row is not None and out_row.status != "accepted" and cmd_row is not None:
                break
        assert out_row is not None
        assert out_row.status == "unknown"
        assert out_row.error_code == "SEND_RESULT_UNKNOWN"
        assert cmd_row is not None
        assert cmd_row.status == "send_unknown"
        assert phone2.received_rpcs == []

        op_live_ctv2 = (
            await phone2.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "manager",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_pg",
                    "stable_contact_id": "wxid_wang_mgr",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "王经理",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_disc_mgr_live_2",
                },
                req_id="ctv_disc_mgr_live_2",
            )
        )["result"]

        replay_ack = (
            await phone2.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": cur_bv,
                    "verified_wechat_id": "wxid_cs_pg",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_wang_mgr",
                    "role": "operator",
                    "observed_header_title": "王经理",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "op_disc_rep_61",
                    "content_text": "回 061 断线未知消息",
                    "occurred_at": "2026-12-21T01:57:05Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "op_disc_rep_61",
                    "contact_verification_id": op_live_ctv2["contact_verification_id"],
                },
                req_id="op_disc_rep_61_replay",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert replay_ack["ok"] is False
        assert replay_ack["deduplicated"] is True
        assert replay_ack["status"] == "deduplicated"
        assert replay_ack["error_code"] == "SEND_RESULT_UNKNOWN"
        assert phone2.sent_records == []

        http_replay = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": out_row.client_request_id,
                    "customer_ref": "stable:wxid_lin_disc",
                    "reply_text": "断线未知消息",
                },
            )
        ).json()
        assert http_replay["ok"] is False
        assert http_replay["idempotent_replay"] is True
        assert http_replay["outbound"]["status"] == "unknown"
        assert http_replay["outbound"]["retry_allowed"] is False
        assert phone2.sent_records == []

        open_reached = asyncio.Event()
        hold_open = asyncio.Event()

        async def _pause_on_open(frame):
            if (
                not open_reached.is_set()
                and frame.get("method") == "action.exec"
                and ((frame.get("params") or {}).get("action") or {}).get("type") in ("open_app", "set_text")
            ):
                open_reached.set()
                await hold_open.wait()

        phone2.on_rpc_hook = _pause_on_open

        rep2_ack = (
            await phone2.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": cur_bv,
                    "verified_wechat_id": "wxid_cs_pg",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_wang_mgr",
                    "role": "operator",
                    "observed_header_title": "王经理",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "op_disc_rep_61_pretap",
                    "content_text": "回 061 击前断线消息",
                    "occurred_at": "2026-12-21T01:57:10Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "op_disc_rep_61_pretap",
                    "contact_verification_id": op_live_ctv2["contact_verification_id"],
                },
                req_id="op_disc_rep_61_pretap",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert rep2_ack["ok"] is True
        await asyncio.wait_for(open_reached.wait(), timeout=10.0)

        phone3 = _SimRelayPhone(pg_reg_env["ws_url"], "dev-pg-reg-01", pg_reg_env["real_tok"], _real_caps())
        await phone3.connect()
        hold_open.set()

        out_pre = None
        for _ in range(80):
            await asyncio.sleep(0.05)
            async with db.session_factory() as session:
                out_pre = (
                    await session.execute(
                        select(WeChatCsOutboundMessage)
                        .where(
                            WeChatCsOutboundMessage.subscription_id == sub_id,
                            WeChatCsOutboundMessage.reply_text == "击前断线消息",
                        )
                        .limit(1)
                    )
                ).scalar_one_or_none()
            if out_pre is not None and out_pre.status != "accepted":
                break
        assert out_pre is not None
        assert out_pre.status == "failed"
        assert phone3.received_rpcs == []
    finally:
        await phone1.close()
        if phone2 is not None:
            await phone2.close()
        if phone3 is not None:
            await phone3.close()


@pytest.mark.asyncio
async def test_backfill_same_name_identical_text_isolated_by_stable_contact_pg(pg_reg_env):
    sub_id = pg_reg_env["sub_id"]
    db = pg_reg_env["db"]

    phone = _SimRelayPhone(pg_reg_env["ws_url"], "dev-pg-reg-01", pg_reg_env["real_tok"], _real_caps())
    await phone.connect()
    try:
        ctv1 = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_pg",
                    "stable_contact_id": "wxid_bkf_zw_1",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "张伟",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_bkf_zw1",
                },
                req_id="ctv_bkf_zw1",
            )
        )["result"]
        assert ctv1["ok"] is True

        ctv2 = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_pg",
                    "stable_contact_id": "wxid_bkf_zw_2",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "张伟",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_bkf_zw2",
                },
                req_id="ctv_bkf_zw2",
            )
        )["result"]
        assert ctv2["ok"] is True

        bkf1 = (
            await phone.push_event(
                "WECHAT_CHAT_BACKFILL",
                {
                    "clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "is_group": False,
                    "target_customer_name": "张伟",
                    "observed_header_title": "张伟",
                    "verified_wechat_id": "wxid_cs_pg",
                    "source_mode": "real_device_a11y",
                    "source_proof": "a11y_chat_visible",
                    "capture_consent_mode": "a11y_visible",
                    "stable_contact_id": "wxid_bkf_zw_1",
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "messages": [
                        {"direction": "inbound", "content_text": "你好，在吗", "section_time": "昨天 10:00"}
                    ],
                },
                req_id="bkf_zw_1",
            )
        )["result"]
        assert bkf1["ok"] is True
        assert bkf1["ingested_count"] == 1
        assert bkf1["deduplicated_count"] == 0

        bkf2 = (
            await phone.push_event(
                "WECHAT_CHAT_BACKFILL",
                {
                    "clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "is_group": False,
                    "target_customer_name": "张伟",
                    "observed_header_title": "张伟",
                    "verified_wechat_id": "wxid_cs_pg",
                    "source_mode": "real_device_a11y",
                    "source_proof": "a11y_chat_visible",
                    "capture_consent_mode": "a11y_visible",
                    "stable_contact_id": "wxid_bkf_zw_2",
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "messages": [
                        {"direction": "inbound", "content_text": "你好，在吗", "section_time": "昨天 10:00"}
                    ],
                },
                req_id="bkf_zw_2",
            )
        )["result"]
        assert bkf2["ok"] is True
        assert bkf2["ingested_count"] == 1
        assert bkf2["deduplicated_count"] == 0
        assert bkf2["seqs"] != bkf1["seqs"]

        bkf2_dup = (
            await phone.push_event(
                "WECHAT_CHAT_BACKFILL",
                {
                    "clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "is_group": False,
                    "target_customer_name": "张伟",
                    "observed_header_title": "张伟",
                    "verified_wechat_id": "wxid_cs_pg",
                    "source_mode": "real_device_a11y",
                    "source_proof": "a11y_chat_visible",
                    "capture_consent_mode": "a11y_visible",
                    "stable_contact_id": "wxid_bkf_zw_2",
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "messages": [
                        {"direction": "inbound", "content_text": "你好，在吗", "section_time": "昨天 10:00"}
                    ],
                },
                req_id="bkf_zw_2_dup",
            )
        )["result"]
        assert bkf2_dup["ok"] is True
        assert bkf2_dup["ingested_count"] == 0
        assert bkf2_dup["deduplicated_count"] == 1
        assert bkf2_dup["seqs"] == bkf2["seqs"]

        async with db.session_factory() as session:
            evs = list(
                (
                    await session.execute(
                        select(WeChatCsInboundEvent)
                        .where(
                            WeChatCsInboundEvent.subscription_id == sub_id,
                            WeChatCsInboundEvent.event_type == "inbound_message",
                        )
                        .order_by(WeChatCsInboundEvent.seq.asc())
                    )
                ).scalars().all()
            )
            assert len(evs) == 2
            assert {e.customer_id for e in evs} and len({e.customer_id for e in evs}) == 2
            assert {e.meta_json.get("stable_contact_id") for e in evs} == {"wxid_bkf_zw_1", "wxid_bkf_zw_2"}
    finally:
        await phone.close()


class _ReconcileSimPhone(_SimRelayPhone):
    def __init__(self, ws_url: str, device_id: str, token: str, capabilities: list[str]) -> None:
        super().__init__(ws_url, device_id, token, capabilities)
        self.reconcile_mode = "valid_home"
        self.on_snapshot_hook = None

    async def _handle_rpc(self, frame: dict[str, Any]) -> None:
        self.received_rpcs.append(frame)
        rid = frame.get("id")
        method = frame.get("method")
        if method == "action.exec":
            act = (frame.get("params") or {}).get("action") or {}
            if act.get("type") == "open_app":
                await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True}}))
                return
        if method == "observe.snapshot":
            if self.on_snapshot_hook is not None:
                hook_res = self.on_snapshot_hook(frame)
                if asyncio.iscoroutine(hook_res):
                    await hook_res
            if self.reconcile_mode == "empty_tree":
                obs = {
                    "pkg": "com.tencent.mm",
                    "screen_w": 1080,
                    "screen_h": 2400,
                    "active_clone_slot": "primary",
                    "logged_in_wechat_id": "wxid_cs_pg",
                    "nodes": [],
                }
            elif self.reconcile_mode == "wrong_app":
                obs = {
                    "pkg": "com.android.settings",
                    "screen_w": 1080,
                    "screen_h": 2400,
                    "active_clone_slot": "primary",
                    "logged_in_wechat_id": "wxid_cs_pg",
                    "nodes": [
                        {"cls": "android.widget.TextView", "text": "设置", "bounds": [100, 100, 300, 180]},
                    ],
                }
            elif self.reconcile_mode == "wrong_screen":
                obs = {
                    "pkg": "com.tencent.mm",
                    "screen_w": 1080,
                    "screen_h": 2400,
                    "active_clone_slot": "primary",
                    "logged_in_wechat_id": "wxid_cs_pg",
                    "nodes": [
                        {"cls": "android.widget.TextView", "text": "返回", "bounds": [20, 40, 120, 110]},
                        {"cls": "android.widget.TextView", "text": "林女士", "bounds": [300, 40, 700, 110]},
                        {"cls": "android.widget.EditText", "text": "", "hint": "输入消息", "bounds": [120, 880, 760, 960]},
                        {"cls": "android.widget.Button", "text": "发送", "bounds": [800, 880, 960, 960]},
                    ],
                }
            elif self.reconcile_mode == "wrong_slot":
                obs = {
                    "pkg": "com.tencent.mm",
                    "screen_w": 1080,
                    "screen_h": 2400,
                    "active_clone_slot": "clone",
                    "logged_in_wechat_id": "wxid_cs_pg",
                    "nodes": [
                        {"cls": "android.widget.TextView", "text": "微信", "bounds": [50, 920, 200, 980]},
                        {"cls": "android.widget.TextView", "text": "通讯录", "bounds": [300, 920, 450, 980]},
                    ],
                }
            elif self.reconcile_mode == "wrong_account":
                obs = {
                    "pkg": "com.tencent.mm",
                    "screen_w": 1080,
                    "screen_h": 2400,
                    "active_clone_slot": "primary",
                    "logged_in_wechat_id": "wxid_other_acc",
                    "nodes": [
                        {"cls": "android.widget.TextView", "text": "微信", "bounds": [50, 920, 200, 980]},
                        {"cls": "android.widget.TextView", "text": "通讯录", "bounds": [300, 920, 450, 980]},
                    ],
                }
            elif self.reconcile_mode == "missing_account_proof":
                obs = {
                    "pkg": "com.tencent.mm",
                    "screen_w": 1080,
                    "screen_h": 2400,
                    "active_clone_slot": "primary",
                    "nodes": [
                        {"cls": "android.widget.TextView", "text": "微信", "bounds": [50, 920, 200, 980]},
                        {"cls": "android.widget.TextView", "text": "通讯录", "bounds": [300, 920, 450, 980]},
                    ],
                }
            else:
                obs = {
                    "pkg": "com.tencent.mm",
                    "screen_w": 1080,
                    "screen_h": 2400,
                    "active_clone_slot": "primary",
                    "logged_in_wechat_id": "wxid_cs_pg",
                    "nodes": [
                        {"cls": "android.widget.TextView", "text": "搜索", "bounds": [780, 40, 860, 100]},
                        {"cls": "android.widget.TextView", "text": "赵女士 未读 请问发货了吗", "bounds": [80, 220, 920, 300]},
                        {"cls": "android.widget.TextView", "text": "微信", "bounds": [50, 920, 200, 980]},
                        {"cls": "android.widget.TextView", "text": "通讯录", "bounds": [300, 920, 450, 980]},
                    ],
                }
            await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True, "observation": obs}}))
            return
        await super()._handle_rpc(frame)


@pytest.mark.asyncio
async def test_channel_reconcile_rejects_empty_tree_wrong_screen_account_and_version_mismatch_pg(pg_reg_env):
    c: httpx.AsyncClient = pg_reg_env["client"]
    mcp_hdr = pg_reg_env["mcp_hdr"]
    sub_id = pg_reg_env["sub_id"]
    db = pg_reg_env["db"]

    phone = _ReconcileSimPhone(pg_reg_env["ws_url"], "dev-pg-reg-01", pg_reg_env["real_tok"], _real_caps())
    await phone.connect()
    try:
        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            assert sub is not None
            assert sub.needs_unread_reconcile is True

        for mode, expected_err in (
            ("empty_tree", "RECONCILE_EMPTY_UI_TREE"),
            ("wrong_app", "RECONCILE_WRONG_APP"),
            ("wrong_screen", "RECONCILE_WRONG_SCREEN"),
            ("wrong_slot", "CLONE_SLOT_MISMATCH"),
            ("wrong_account", "IN_APP_ACCOUNT_SWITCHED"),
            ("missing_account_proof", "WECHAT_PRIMARY_UNVERIFIED"),
        ):
            phone.reconcile_mode = mode
            resp = await c.post("/api/v1/services/wechat-cs/channel/reconcile", headers=mcp_hdr, json={})
            assert resp.status_code == 409, f"mode={mode} resp={resp.text}"
            assert expected_err in resp.text
            ev_state = (await c.get("/api/v1/services/wechat-cs/channel/events", headers=mcp_hdr)).json()
            assert ev_state["needs_unread_reconcile"] is True

        bumped = False

        async def _bump_version_mid_reconcile(_frame):
            nonlocal bumped
            if bumped:
                return
            bumped = True
            async with db.session_factory() as session:
                s = await session.get(ServiceSubscription, sub_id)
                assert s is not None
                s.binding_version = int(s.binding_version or 1) + 1
                await session.commit()

        phone.reconcile_mode = "valid_home"
        phone.on_snapshot_hook = _bump_version_mid_reconcile
        ver_resp = await c.post("/api/v1/services/wechat-cs/channel/reconcile", headers=mcp_hdr, json={})
        assert ver_resp.status_code == 409
        assert "BINDING_VERSION_MISMATCH" in ver_resp.text
        phone.on_snapshot_hook = None

        ev_after_ver = (await c.get("/api/v1/services/wechat-cs/channel/events", headers=mcp_hdr)).json()
        assert ev_after_ver["needs_unread_reconcile"] is True

        ok_resp = await c.post("/api/v1/services/wechat-cs/channel/reconcile", headers=mcp_hdr, json={})
        assert ok_resp.status_code == 200, ok_resp.text
        body = ok_resp.json()
        assert body["ok"] is True
        assert body["needs_unread_reconcile"] is False
        assert body["wechat_clone_slot"] == "primary"
        assert body["wechat_id"] == "wxid_cs_pg"
        assert any(item["customer_name"] == "赵女士" for item in body["unread_candidates"])

        ev_after_ok = (await c.get("/api/v1/services/wechat-cs/channel/events", headers=mcp_hdr)).json()
        assert ev_after_ok["needs_unread_reconcile"] is False
    finally:
        await phone.close()


@pytest.mark.asyncio
async def test_patrol_clean_ws_ack_after_commit_rechecks_generation_under_lock_pg(pg_reg_env):
    from app.services.wechat_cs_device_assignment import compute_reconcile_epoch

    db, sub_id = pg_reg_env["db"], pg_reg_env["sub_id"]
    phone = _SimRelayPhone(pg_reg_env["ws_url"], "dev-pg-reg-01", pg_reg_env["real_tok"], _real_caps())
    await phone.connect()
    try:
        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id, with_for_update=True)
            assert sub.needs_unread_reconcile
            payload = {
                "subscription_id": sub_id, "binding_version": sub.binding_version,
                "verified_wechat_id": sub.wechat_id, "wechat_clone_slot": "primary",
                "android_user_id": 0, "verified_contacts_clean": True, "top_header_clean": True,
                "reconcile_epoch": compute_reconcile_epoch(sub),
            }
            waiting = await phone.send_event_no_wait(
                "WECHAT_PATROL_HOME_CLEAN", payload, "hold_old", method="event.pushEventWithAck",
            )
            await asyncio.sleep(0.12)
            assert not waiting.done()
            sub.require_unread_reconcile()
            await session.commit()
            current = compute_reconcile_epoch(sub)
            assert current != payload["reconcile_epoch"]
        assert (await asyncio.wait_for(waiting, 4))["result"] == {"ok": False, "applied": False}
        async with db.session_factory() as session:
            assert (await session.get(ServiceSubscription, sub_id)).needs_unread_reconcile
        ack = await phone.push_event("WECHAT_PATROL_HOME_CLEAN", {**payload, "reconcile_epoch": current}, "current")
        assert ack["result"] == {"ok": True, "applied": True}
        async with db.session_factory() as session:
            assert not (await session.get(ServiceSubscription, sub_id)).needs_unread_reconcile
    finally:
        await phone.close()
