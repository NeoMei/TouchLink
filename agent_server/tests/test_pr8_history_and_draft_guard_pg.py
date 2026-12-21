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
    WeChatCsInboundEvent,
    WeChatCsOperatorCommand,
    WeChatCsOperatorMessage,
    WeChatCsOperatorPairing,
    WeChatCsOutboundMessage,
)
from app.main import create_app
from app.services.wechat_operator_relay import (
    build_customer_history_report,
    issue_relay_handle,
    record_device_operator_command_event,
    send_operator_receipt,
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


class _SimDraftAwarePhone:
    def __init__(self, ws_url: str, device_id: str, token: str, capabilities: list[str], wechat_id: str) -> None:
        self.ws_url = ws_url
        self.device_id = device_id
        self.token = token
        self.capabilities = capabilities
        self.wechat_id = wechat_id
        self.ws = None
        self._task: asyncio.Task[None] | None = None
        self._pending_acks: dict[str, asyncio.Future[dict[str, Any]]] = {}
        self.received_rpcs: list[dict[str, Any]] = []
        self.stage = "home"
        self.active_clone_slot = "primary"
        self.active_chat_title = ""
        self.active_verified_stable_id = ""
        self.contacts: dict[str, tuple[str, str]] = {}
        self.chat_drafts: dict[str, str] = {}
        self.chat_input_hints: dict[str, str] = {}
        self.chat_input_flags: dict[str, list[str]] = {}
        self.hide_chat_input = False
        self.send_button_bounds: list[int] | None = None
        self.force_group_obs = False
        self.drop_next_send_tap = False
        self.sent_records: list[tuple[str, str, str]] = []
        self.tap_send_coords: list[tuple[int, int]] = []
        self.on_set_text_hook = None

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
            "logged_in_wechat_id": self.wechat_id,
            "stable_contact_id_verified": bool(self.active_verified_stable_id),
            "verified_stable_contact_id": self.active_verified_stable_id,
            "is_group": self.force_group_obs,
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
                if self.stage == "search":
                    self.stage = "search_results"
                    self._pending_search_query = txt
                else:
                    prev = "" if act.get("clear_first") else self.chat_drafts.get(self.active_chat_title, "")
                    self.chat_drafts[self.active_chat_title] = f"{prev}{txt}"
                    self.chat_input_hints.pop(self.active_chat_title, None)
                    self.chat_input_flags.pop(self.active_chat_title, None)
                    if self.on_set_text_hook is not None:
                        res = self.on_set_text_hook(frame)
                        if asyncio.iscoroutine(res):
                            await res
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
                elif self.stage == "chat":
                    bx1, by1, bx2, by2 = self.send_button_bounds or [800, 880, 960, 960]
                    if bx1 <= x <= bx2 and by1 <= y <= by2:
                        self.tap_send_coords.append((x, y))
                        if self.drop_next_send_tap:
                            self.drop_next_send_tap = False
                            await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "error": {"code": -32000, "message": "send timeout"}}))
                            return
                        sent_body = self.chat_drafts.pop(self.active_chat_title, "")
                        self.sent_records.append((self.active_chat_title, self.active_verified_stable_id, sent_body))
                        obs = self._obs(
                            [
                                {"cls": "android.widget.TextView", "text": "返回", "desc": "返回", "bounds": [20, 40, 120, 110]},
                                {"cls": "android.widget.TextView", "text": self.active_chat_title, "bounds": [300, 40, 700, 110]},
                                {"cls": "android.widget.TextView", "text": sent_body, "bounds": [400, 600, 950, 700]},
                                {"cls": "android.widget.EditText", "text": "", "hint": "输入消息", "bounds": [120, 880, 760, 960]},
                                {"cls": "android.widget.Button", "text": "发送", "bounds": [800, 880, 960, 960]},
                            ]
                        )
                        await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True, "observation": obs}}))
                        return
                    await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": False, "error_code": "SEND_BTN_MISS"}}))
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
                cur_draft = self.chat_drafts.get(self.active_chat_title, "")
                shown_text = cur_draft or self.chat_input_hints.get(self.active_chat_title, "")
                input_flags = list(self.chat_input_flags.get(self.active_chat_title, []))
                nodes = [
                    {"cls": "android.widget.TextView", "text": "返回", "desc": "返回", "bounds": [20, 40, 120, 110]},
                    {"cls": "android.widget.TextView", "text": self.active_chat_title, "bounds": [300, 40, 700, 110]},
                ]
                if not self.hide_chat_input:
                    input_bounds = [120, 760, 760, 860] if self.send_button_bounds else [120, 880, 760, 960]
                    nodes.append(
                        {
                            "cls": "android.widget.EditText",
                            "text": shown_text,
                            "hint": "输入消息",
                            "flags": input_flags,
                            "bounds": input_bounds,
                        }
                    )
                nodes.append({"cls": "android.widget.Button", "text": "发送", "bounds": self.send_button_bounds or [800, 880, 960, 960]})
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
async def pg_isolated_flow_env():
    pytest.importorskip("asyncpg")
    initdb_bin, pg_ctl_bin = _resolve_pg_bin_pair()
    if not initdb_bin or not pg_ctl_bin:
        pytest.skip("PostgreSQL binaries not configured (set TOUCHLINK_TEST_PG_BIN_DIR or add initdb/pg_ctl to PATH)")

    tmpdir = Path(tempfile.mkdtemp(prefix="tl-pg-pr8-flow-"))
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
            login = await client.post("/api/v1/auth/dev-login", json={"username": "pr8_flow_ops", "role": "admin"})
            hdr = {"Authorization": f"Bearer {login.json()['access_token']}"}
            ws0 = (await client.get("/api/v1/services/wechat-cs", headers=hdr)).json()
            sub_id = ws0["subscription"]["id"]
            real_tok = "devtok_pg_pr8_flow_01"
            async with app.state.db.session_factory() as session:
                session.add(
                    Device(
                        id="dev-pg-flow-01",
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
                    "mode": "hybrid",
                    "external_reply_only": False,
                    "auto_reply_enabled": True,
                    "bound_device_id": "dev-pg-flow-01",
                    "wechat_account_name": "PG流程主号",
                    "wechat_id": "wxid_cs_flow",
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
                "device_id": "dev-pg-flow-01",
                "wechat_id": "wxid_cs_flow",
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
async def test_backfill_preserves_existing_customer_state_and_new_customer_flow_pg(pg_isolated_flow_env):
    c: httpx.AsyncClient = pg_isolated_flow_env["client"]
    hdr = pg_isolated_flow_env["hdr"]
    mcp_hdr = pg_isolated_flow_env["mcp_hdr"]
    sub_id = pg_isolated_flow_env["sub_id"]
    db = pg_isolated_flow_env["db"]

    phone = _SimDraftAwarePhone(
        pg_isolated_flow_env["ws_url"],
        pg_isolated_flow_env["device_id"],
        pg_isolated_flow_env["real_tok"],
        _real_caps(),
        pg_isolated_flow_env["wechat_id"],
    )
    phone.contacts["wxid_exist_a"] = ("已有客户甲", "wxid_exist_a")
    phone.contacts["wxid_exist_b"] = ("已有客户乙", "wxid_exist_b")
    await phone.connect()
    try:
        for cname, wxid in (("已有客户甲", "wxid_exist_a"), ("已有客户乙", "wxid_exist_b")):
            ctv = (
                await phone.push_event(
                    "WECHAT_CONTACT_VERIFIED",
                    {
                        "role": "customer",
                        "clone_slot": "primary",
                        "wechat_clone_slot": "primary",
                        "android_user_id": 0,
                        "is_clone": False,
                        "verified_wechat_id": "wxid_cs_flow",
                        "stable_contact_id": wxid,
                        "stable_contact_id_verified": True,
                        "contact_display_name": cname,
                        "source_proof": "a11y_contact_profile",
                        "capture_consent_mode": "a11y_visible",
                        "dedupe_key": f"ctv_{wxid}",
                    },
                    req_id=f"ctv_{wxid}",
                )
            )["result"]
            assert ctv["ok"] is True
            live = (
                await phone.push_event(
                    "WECHAT_CHAT_LIVE",
                    {
                        "subscription_id": sub_id,
                        "binding_version": ctv["binding_version"],
                        "verified_wechat_id": "wxid_cs_flow",
                        "wechat_clone_slot": "primary",
                        "android_user_id": 0,
                        "stable_contact_id_verified": True,
                        "identity_confidence": "verified_device",
                        "stable_contact_id": wxid,
                        "role": "customer",
                        "observed_header_title": cname,
                        "source_proof": "a11y_verified_live_chat",
                        "source_msg_id": f"live_{wxid}_1",
                        "content_text": f"{cname}的最新实时来信",
                        "occurred_at": "2026-12-20T09:00:00Z",
                        "direction": "inbound",
                        "is_group": False,
                        "dedupe_key": f"dk_live_{wxid}_1",
                        "contact_verification_id": ctv["contact_verification_id"],
                    },
                    req_id=f"live_{wxid}_1",
                    method="event.pushEventWithAck",
                )
            )["result"]
            assert live["ok"] is True

        fixed_ts = datetime(2026, 12, 20, 9, 5, 0, tzinfo=timezone.utc)
        async with db.session_factory() as session:
            cust_a = (
                await session.execute(
                    select(WeChatCsCustomer).where(
                        WeChatCsCustomer.subscription_id == sub_id,
                        WeChatCsCustomer.stable_contact_id == "wxid_exist_a",
                    )
                )
            ).scalar_one()
            cust_a.human_takeover = True
            cust_a.takeover_reason = "VIP人工跟进"
            cust_a.takeover_version = 3
            cust_a.assigned_owner = "human:op_vip"
            cust_a.last_incoming_hash = "hash_exist_a"
            cust_a.last_reply_text = "客服已确认VIP方案"
            cust_a.message_count = 7
            cust_a.last_inbound_at = fixed_ts
            cust_a.last_message_at = fixed_ts
            cust_a.updated_at = fixed_ts

            cust_b = (
                await session.execute(
                    select(WeChatCsCustomer).where(
                        WeChatCsCustomer.subscription_id == sub_id,
                        WeChatCsCustomer.stable_contact_id == "wxid_exist_b",
                    )
                )
            ).scalar_one()
            cust_b.last_reply_text = "已发报价单"
            cust_b.message_count = 2
            cust_b.last_inbound_at = fixed_ts
            cust_b.last_message_at = fixed_ts
            cust_b.updated_at = fixed_ts

            sub_row = await session.get(ServiceSubscription, sub_id)
            assert sub_row is not None
            sub_row.needs_unread_reconcile = False
            await session.commit()

            snap_a = {
                "id": cust_a.id,
                "last_inbound_seq": int(cust_a.last_inbound_seq),
                "last_inbound_at": cust_a.last_inbound_at,
                "last_incoming_text": cust_a.last_incoming_text,
                "last_incoming_hash": cust_a.last_incoming_hash,
                "last_reply_text": cust_a.last_reply_text,
                "last_message_at": cust_a.last_message_at,
                "message_count": int(cust_a.message_count),
                "human_takeover": bool(cust_a.human_takeover),
                "takeover_version": int(cust_a.takeover_version),
                "assigned_owner": cust_a.assigned_owner,
                "updated_at": cust_a.updated_at,
            }
            snap_b = {
                "id": cust_b.id,
                "last_inbound_seq": int(cust_b.last_inbound_seq),
                "last_inbound_at": cust_b.last_inbound_at,
                "last_incoming_text": cust_b.last_incoming_text,
                "last_reply_text": cust_b.last_reply_text,
                "last_message_at": cust_b.last_message_at,
                "message_count": int(cust_b.message_count),
                "human_takeover": bool(cust_b.human_takeover),
                "updated_at": cust_b.updated_at,
            }

        bkf_a_payload = {
            "clone_slot": "primary",
            "android_user_id": 0,
            "is_clone": False,
            "is_group": False,
            "target_customer_name": "已有客户甲",
            "observed_header_title": "已有客户甲",
            "verified_wechat_id": "wxid_cs_flow",
            "source_mode": "real_device_a11y",
            "source_proof": "a11y_chat_visible",
            "capture_consent_mode": "a11y_visible",
            "stable_contact_id": "wxid_exist_a",
            "stable_contact_id_verified": True,
            "identity_confidence": "verified_device",
            "messages": [
                {"direction": "inbound", "content_text": "去年问过型号A", "section_time": "2026-01-10 10:00"},
                {"direction": "inbound", "content_text": "去年下单过黑色", "section_time": "2026-01-10 10:05"},
            ],
        }
        bkf_a1 = (await phone.push_event("WECHAT_CHAT_BACKFILL", bkf_a_payload, req_id="bkf_a_1"))["result"]
        assert bkf_a1["ok"] is True
        assert bkf_a1["history_only"] is True
        assert bkf_a1["auto_reply_triggered"] is False
        assert bkf_a1["ingested_count"] == 2
        assert bkf_a1["deduplicated_count"] == 0

        bkf_a2 = (await phone.push_event("WECHAT_CHAT_BACKFILL", bkf_a_payload, req_id="bkf_a_2"))["result"]
        assert bkf_a2["ok"] is True
        assert bkf_a2["ingested_count"] == 0
        assert bkf_a2["deduplicated_count"] == 2
        assert bkf_a2["seqs"] == bkf_a1["seqs"]

        bkf_b = (
            await phone.push_event(
                "WECHAT_CHAT_BACKFILL",
                {
                    **bkf_a_payload,
                    "target_customer_name": "已有客户乙",
                    "observed_header_title": "已有客户乙",
                    "stable_contact_id": "wxid_exist_b",
                    "messages": [{"direction": "inbound", "content_text": "历史旧咨询", "section_time": "2026-02-01 09:00"}],
                },
                req_id="bkf_b_1",
            )
        )["result"]
        assert bkf_b["ok"] is True
        assert bkf_b["ingested_count"] == 1

        bkf_new_payload = {
            "clone_slot": "primary",
            "android_user_id": 0,
            "is_clone": False,
            "is_group": False,
            "target_customer_name": "全新历史客户丙",
            "observed_header_title": "全新历史客户丙",
            "verified_wechat_id": "wxid_cs_flow",
            "source_mode": "real_device_ocr",
            "source_proof": "media_projection_local_ocr",
            "capture_consent_mode": "explicit_one_time_user_consent",
            "messages": [
                {"direction": "inbound", "content_text": "新客历史首条提问", "section_time": "2026-03-01 11:00"},
                {"direction": "outbound", "content_text": "客服历史回答不应入库", "section_time": "2026-03-01 11:01"},
            ],
        }
        bkf_c1 = (await phone.push_event("WECHAT_CHAT_BACKFILL", bkf_new_payload, req_id="bkf_c_1"))["result"]
        assert bkf_c1["ok"] is True
        assert bkf_c1["history_only"] is True
        assert bkf_c1["auto_reply_triggered"] is False
        assert bkf_c1["ingested_count"] == 1
        assert bkf_c1["skipped_outbound_count"] == 1

        bkf_c2 = (await phone.push_event("WECHAT_CHAT_BACKFILL", bkf_new_payload, req_id="bkf_c_2"))["result"]
        assert bkf_c2["ok"] is True
        assert bkf_c2["ingested_count"] == 0
        assert bkf_c2["deduplicated_count"] == 1
        assert bkf_c2["seqs"] == bkf_c1["seqs"]

        assert phone.received_rpcs == []
        assert phone.sent_records == []

        async with db.session_factory() as session:
            after_sub = await session.get(ServiceSubscription, sub_id)
            assert after_sub is not None
            assert after_sub.auto_reply_enabled is True
            assert after_sub.needs_unread_reconcile is False

            after_a = await session.get(WeChatCsCustomer, snap_a["id"])
            assert after_a is not None
            assert int(after_a.last_inbound_seq) == snap_a["last_inbound_seq"]
            assert after_a.last_inbound_at == snap_a["last_inbound_at"]
            assert after_a.last_incoming_text == snap_a["last_incoming_text"]
            assert after_a.last_incoming_hash == snap_a["last_incoming_hash"]
            assert after_a.last_reply_text == snap_a["last_reply_text"]
            assert after_a.last_message_at == snap_a["last_message_at"]
            assert int(after_a.message_count) == snap_a["message_count"]
            assert bool(after_a.human_takeover) == snap_a["human_takeover"]
            assert int(after_a.takeover_version) == snap_a["takeover_version"]
            assert after_a.assigned_owner == snap_a["assigned_owner"]
            assert after_a.updated_at == snap_a["updated_at"]

            after_b = await session.get(WeChatCsCustomer, snap_b["id"])
            assert after_b is not None
            assert int(after_b.last_inbound_seq) == snap_b["last_inbound_seq"]
            assert after_b.last_inbound_at == snap_b["last_inbound_at"]
            assert after_b.last_incoming_text == snap_b["last_incoming_text"]
            assert after_b.last_reply_text == snap_b["last_reply_text"]
            assert after_b.last_message_at == snap_b["last_message_at"]
            assert int(after_b.message_count) == snap_b["message_count"]
            assert bool(after_b.human_takeover) == snap_b["human_takeover"]
            assert after_b.updated_at == snap_b["updated_at"]

            cust_c = (
                await session.execute(
                    select(WeChatCsCustomer).where(
                        WeChatCsCustomer.subscription_id == sub_id,
                        WeChatCsCustomer.customer_name == "全新历史客户丙",
                    )
                )
            ).scalar_one()
            assert cust_c.human_takeover is False
            assert int(cust_c.last_inbound_seq or 0) == 0
            assert cust_c.last_inbound_at is None
            assert (cust_c.last_incoming_text or "") == ""
            assert (cust_c.last_reply_text or "") == ""
            assert cust_c.last_message_at is None
            assert int(cust_c.message_count or 0) == 0

            unread_evs = list(
                (
                    await session.execute(
                        select(WeChatCsInboundEvent).where(
                            WeChatCsInboundEvent.subscription_id == sub_id,
                            WeChatCsInboundEvent.event_type == "unread_detected",
                        )
                    )
                ).scalars().all()
            )
            assert unread_evs == []

            out_rows = list(
                (
                    await session.execute(
                        select(WeChatCsOutboundMessage).where(WeChatCsOutboundMessage.subscription_id == sub_id)
                    )
                ).scalars().all()
            )
            assert out_rows == []

            hist_report_a = await build_customer_history_report(session, sub=after_sub, cust=after_a)
            assert any("去年问过型号A" in m["text"] for m in hist_report_a["messages"])
            assert any("去年下单过黑色" in m["text"] for m in hist_report_a["messages"])

            hist_report_c = await build_customer_history_report(session, sub=after_sub, cust=cust_c)
            assert len(hist_report_c["messages"]) == 1
            assert hist_report_c["messages"][0]["text"] == "新客历史首条提问"

        ws_resp = await c.get("/api/v1/services/wechat-cs", headers=hdr)
        assert ws_resp.status_code == 200
        ws_json = ws_resp.json()
        assert ws_json["subscription"]["auto_reply_enabled"] is True
        assert ws_json["subscription"]["needs_unread_reconcile"] is False
        by_name = {item["customer_name"]: item for item in ws_json["customers"]}
        assert by_name["已有客户甲"]["last_incoming_text"] == "已有客户甲的最新实时来信"
        assert by_name["已有客户甲"]["last_inbound_seq"] == snap_a["last_inbound_seq"]
        assert by_name["已有客户甲"]["human_takeover"] is True
        assert by_name["全新历史客户丙"]["last_inbound_seq"] == 0
        assert by_name["全新历史客户丙"]["last_inbound_at"] is None
        assert by_name["全新历史客户丙"]["last_incoming_text"] == ""
        assert by_name["全新历史客户丙"]["human_takeover"] is False

        ev_resp = await c.get("/api/v1/services/wechat-cs/channel/events?cursor_seq=0", headers=mcp_hdr)
        assert ev_resp.status_code == 200
        ev_items = ev_resp.json()["events"]
        hist_a = [e for e in ev_items if e["customer_name"] == "已有客户甲" and e["meta"].get("is_history")]
        hist_c = [e for e in ev_items if e["customer_name"] == "全新历史客户丙" and e["meta"].get("is_history")]
        assert len(hist_a) == 2
        assert len(hist_c) == 1
        assert all(e["needs_read_confirm"] is False for e in hist_a + hist_c)
        assert all(e["meta"].get("auto_reply_allowed") is False for e in hist_a + hist_c)

        draft_a_res = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "customer_ref": "stable:wxid_exist_a",
                    "reply_text": "草稿不应因历史导入误判失效或绕过接管",
                    "client_request_id": "draft_after_bkf_a",
                    "expected_last_inbound_seq": snap_a["last_inbound_seq"],
                },
            )
        ).json()
        assert draft_a_res["ok"] is False
        assert draft_a_res["error_code"] == "HUMAN_TAKEOVER"

        draft_b_res = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "customer_ref": "stable:wxid_exist_b",
                    "reply_text": "已有客户乙的草稿仍可基于原游标发出",
                    "client_request_id": "draft_after_bkf_b",
                    "expected_last_inbound_seq": snap_b["last_inbound_seq"],
                },
            )
        ).json()
        assert draft_b_res["ok"] is True
        assert draft_b_res["outbound"]["status"] == "ui_displayed"
        assert len(phone.sent_records) == 1
        assert phone.sent_records[0] == ("已有客户乙", "wxid_exist_b", "已有客户乙的草稿仍可基于原游标发出")
    finally:
        await phone.close()


@pytest.mark.asyncio
async def test_operator_receipt_unsent_draft_aborts_conservatively_with_identity_and_expiry_guards_pg(pg_isolated_flow_env):
    c: httpx.AsyncClient = pg_isolated_flow_env["client"]
    hdr = pg_isolated_flow_env["hdr"]
    mcp_hdr = pg_isolated_flow_env["mcp_hdr"]
    sub_id = pg_isolated_flow_env["sub_id"]
    db = pg_isolated_flow_env["db"]
    ws_hub = pg_isolated_flow_env["ws_hub"]

    phone = _SimDraftAwarePhone(
        pg_isolated_flow_env["ws_url"],
        pg_isolated_flow_env["device_id"],
        pg_isolated_flow_env["real_tok"],
        _real_caps(),
        pg_isolated_flow_env["wechat_id"],
    )
    phone.contacts["wxid_mgr_flow"] = ("王经理", "wxid_mgr_flow")
    phone.contacts["wxid_zhao_flow"] = ("赵先生", "wxid_zhao_flow")
    await phone.connect()
    try:
        cfg_resp = await c.put(
            "/api/v1/services/wechat-cs/operator-relay/config",
            headers=hdr,
            json={"subscription_id": sub_id, "enabled": True},
        )
        assert cfg_resp.status_code == 200

        pair_resp = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/pairings",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "expected_operator_display_name": "王经理",
                    "expected_operator_wechat_id": "wxid_mgr_flow",
                    "ttl_sec": 600,
                },
            )
        ).json()
        pairing_id = pair_resp["pairing"]["id"]
        pairing_code = pair_resp["pairing_code"]

        ctv_op = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "operator",
                    "pairing_code": pairing_code,
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_flow",
                    "stable_contact_id": "wxid_mgr_flow",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "王经理",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_mgr_flow_1",
                },
                req_id="ctv_mgr_flow_1",
            )
        )["result"]
        assert ctv_op["ok"] is True

        phone.chat_drafts["王经理"] = "经理手写一半未发送草稿"
        rpc_before = len(phone.received_rpcs)
        blocked_notice = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/notices",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "kind": "binding_test_notice",
                    "text": "TouchLink测试提醒：请核实回执",
                    "client_request_id": "notice_draft_block_1",
                    "deliver_to_device": True,
                },
            )
        ).json()
        assert blocked_notice["ok"] is False
        assert blocked_notice["delivery_status"] == "needs_review"
        assert blocked_notice["error_code"] == "OPERATOR_INPUT_DRAFT_PRESENT"
        assert blocked_notice["needs_review"] is True
        assert phone.chat_drafts["王经理"] == "经理手写一半未发送草稿"
        assert phone.sent_records == []

        new_rpcs = phone.received_rpcs[rpc_before:]
        chat_set_texts = [
            r
            for r in new_rpcs
            if r.get("method") == "action.exec"
            and ((r.get("params") or {}).get("action") or {}).get("type") == "set_text"
            and int(((r.get("params") or {}).get("action") or {}).get("y") or 0) >= 500
        ]
        chat_send_taps = [
            r
            for r in new_rpcs
            if r.get("method") == "action.exec"
            and ((r.get("params") or {}).get("action") or {}).get("type") == "tap"
            and int(((r.get("params") or {}).get("action") or {}).get("y") or 0) >= 850
        ]
        assert chat_set_texts == []
        assert chat_send_taps == []

        bad_confirm = await c.post(
            f"/api/v1/services/wechat-cs/operator-relay/pairings/{pairing_id}/confirm",
            headers=hdr,
            json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
        )
        assert bad_confirm.status_code == 409

        phone.chat_drafts["王经理"] = ""
        rpc_before_replay = len(phone.received_rpcs)
        replay_notice = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/notices",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "kind": "binding_test_notice",
                    "text": "TouchLink测试提醒：请核实回执",
                    "client_request_id": "notice_draft_block_1",
                    "deliver_to_device": True,
                },
            )
        ).json()
        assert replay_notice["ok"] is False
        assert replay_notice["idempotent_replay"] is True
        assert replay_notice["delivery_status"] == "needs_review"
        assert replay_notice["error_code"] == "OPERATOR_INPUT_DRAFT_PRESENT"
        assert phone.received_rpcs[rpc_before_replay:] == []
        assert phone.sent_records == []

        async with db.session_factory() as session:
            p_row = await session.get(WeChatCsOperatorPairing, pairing_id)
            assert p_row is not None
            orig_exp = p_row.expires_at
            p_row.expires_at = datetime.now(timezone.utc) - timedelta(minutes=5)
            await session.commit()

        expired_notice = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/notices",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "kind": "binding_test_notice",
                "text": "过期配对不应发送",
                "client_request_id": "notice_expired_1",
                "deliver_to_device": True,
            },
        )
        assert expired_notice.status_code == 409
        assert "PAIRING_EXPIRED" in expired_notice.json()["detail"]

        async with db.session_factory() as session:
            p_row = await session.get(WeChatCsOperatorPairing, pairing_id)
            assert p_row is not None
            p_row.status = "device_verified"
            p_row.expires_at = orig_exp or (datetime.now(timezone.utc) + timedelta(minutes=10))
            await session.commit()

        clean_notice = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/notices",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "kind": "binding_test_notice",
                    "text": "TouchLink测试提醒：输入框干净可发送",
                    "client_request_id": "notice_clean_ok_1",
                    "deliver_to_device": True,
                },
            )
        ).json()
        assert clean_notice["ok"] is True
        assert clean_notice["delivery_status"] == "ui_displayed"
        assert len(phone.sent_records) == 1

        confirm_ok = await c.post(
            f"/api/v1/services/wechat-cs/operator-relay/pairings/{pairing_id}/confirm",
            headers=hdr,
            json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
        )
        assert confirm_ok.status_code == 200
        assert confirm_ok.json()["operator_relay"]["binding_state"] == "bound"

        ctv_cust = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_flow",
                    "stable_contact_id": "wxid_zhao_flow",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "赵先生",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_zhao_flow_1",
                },
                req_id="ctv_zhao_flow_1",
            )
        )["result"]
        assert ctv_cust["ok"] is True

        async with db.session_factory() as session:
            sub_row = await session.get(ServiceSubscription, sub_id)
            assert sub_row is not None
            await issue_relay_handle(session, sub=sub_row, customer_name="赵先生", round_seq_hint=41)
            await session.commit()

        await phone.push_event(
            "WECHAT_OPERATOR_COMMAND",
            {
                "text": "接管 041",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_flow",
                "stable_contact_id": "wxid_mgr_flow",
                "stable_contact_id_verified": True,
                "contact_display_name": "王经理",
                "source_proof": "a11y_contact_profile",
                "source_msg_id": "op_tk_041",
                "deliver_receipt_to_device": True,
            },
            req_id="op_tk_041",
        )
        for _ in range(100):
            await asyncio.sleep(0.1)
            if any(rec[0] == "王经理" and "已接管客户" in rec[2] for rec in phone.sent_records):
                break
        assert any(rec[0] == "王经理" and "已接管客户" in rec[2] for rec in phone.sent_records)

        sent_before_fwd = len(phone.sent_records)
        phone.stage = "home"
        phone.chat_drafts["王经理"] = "明天下午三点再回赵先生"
        live_zhao = (
            await phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": ctv_cust["binding_version"],
                    "verified_wechat_id": "wxid_cs_flow",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_zhao_flow",
                    "role": "customer",
                    "observed_header_title": "赵先生",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "live_zhao_1",
                    "content_text": "请问今天能发货吗",
                    "occurred_at": "2026-12-20T10:00:00Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "dk_live_zhao_1",
                    "contact_verification_id": ctv_cust["contact_verification_id"],
                },
                req_id="live_zhao_1",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert live_zhao["ok"] is True
        fwd_src_id = f"fwd:{sub_id}:041:{live_zhao['seq']}"

        for _ in range(100):
            await asyncio.sleep(0.1)
            msgs_resp = (await c.get("/api/v1/services/wechat-cs/operator-relay/messages", headers=mcp_hdr)).json()["items"]
            if any(m["source_msg_id"] == fwd_src_id and m["delivery_status"] != "pending_delivery" for m in msgs_resp):
                break
        msgs_resp = (await c.get("/api/v1/services/wechat-cs/operator-relay/messages", headers=mcp_hdr)).json()["items"]
        fwd_msg = next(m for m in msgs_resp if m["source_msg_id"] == fwd_src_id)
        assert fwd_msg["delivery_status"] == "needs_review"
        assert fwd_msg["meta"]["error_code"] == "OPERATOR_INPUT_DRAFT_PRESENT"
        assert fwd_msg["meta"]["needs_review"] is True
        assert fwd_msg["meta"]["draft_detected"] is True
        assert "draft_preview" not in fwd_msg["meta"]
        assert phone.chat_drafts["王经理"] not in str(fwd_msg)
        assert phone.chat_drafts["王经理"] == "明天下午三点再回赵先生"
        assert len(phone.sent_records) == sent_before_fwd

        phone.chat_drafts["王经理"] = ""
        async with db.session_factory() as session:
            sub_now = await session.get(ServiceSubscription, sub_id)
            assert sub_now is not None
        replay_fwd = await send_operator_receipt(
            db,
            ws_hub,
            sub=sub_now,
            operator_id="op_wxid_mgr_flow",
            handle_code="041",
            text="不应误重发",
            deliver_to_device=True,
            receipt_source_msg_id=fwd_src_id,
        )
        assert replay_fwd["idempotent_replay"] is True
        assert replay_fwd["delivery_status"] == "needs_review"
        assert len(phone.sent_records) == sent_before_fwd

        async def _bump_relay_ver_on_set_text(_frame: dict[str, Any]) -> None:
            async with db.session_factory() as session:
                s = await session.get(ServiceSubscription, sub_id)
                assert s is not None
                cfg_now = dict(s.channel_config_json or {})
                rel_now = dict(cfg_now.get("operator_relay") or {})
                rel_now["relay_binding_version"] = int(rel_now.get("relay_binding_version") or 1) + 1
                cfg_now["operator_relay"] = rel_now
                s.channel_config_json = cfg_now
                await session.commit()

        phone.on_set_text_hook = _bump_relay_ver_on_set_text
        phone.stage = "home"
        async with db.session_factory() as session:
            sub_now = await session.get(ServiceSubscription, sub_id)
            assert sub_now is not None
        guard_abort = await send_operator_receipt(
            db,
            ws_hub,
            sub=sub_now,
            operator_id="op_wxid_mgr_flow",
            handle_code="041",
            text="发送前身份版本变更应拦截点击发送",
            deliver_to_device=True,
            receipt_source_msg_id="rcpt_guard_pre_tap_1",
            expected_binding_version=int(sub_now.binding_version or 1),
            expected_relay_binding_version=int((sub_now.channel_config_json or {}).get("operator_relay", {}).get("relay_binding_version") or 1),
            expected_device_id=pg_isolated_flow_env["device_id"],
        )
        assert guard_abort["delivery_status"] == "failed"
        assert guard_abort["error_code"] == "RELAY_BINDING_MISMATCH"
        assert len(phone.sent_records) == sent_before_fwd

        set_rpcs = [
            r
            for r in phone.received_rpcs
            if r.get("method") == "action.exec"
            and ((r.get("params") or {}).get("action") or {}).get("type") == "set_text"
            and int(((r.get("params") or {}).get("action") or {}).get("y") or 0) >= 500
        ]
        assert set_rpcs
        assert all(((r.get("params") or {}).get("action") or {}).get("expected_stable_contact_id") == "wxid_mgr_flow" for r in set_rpcs)
        assert all(((r.get("params") or {}).get("action") or {}).get("require_verified_stable_contact") is True for r in set_rpcs)
    finally:
        await phone.close()


@pytest.mark.asyncio
async def test_customer_outbound_send_preserves_draft_and_verifies_pre_tap_consistency_pg(pg_isolated_flow_env):
    c: httpx.AsyncClient = pg_isolated_flow_env["client"]
    hdr = pg_isolated_flow_env["hdr"]
    mcp_hdr = pg_isolated_flow_env["mcp_hdr"]
    sub_id = pg_isolated_flow_env["sub_id"]
    db = pg_isolated_flow_env["db"]

    phone = _SimDraftAwarePhone(
        pg_isolated_flow_env["ws_url"],
        pg_isolated_flow_env["device_id"],
        pg_isolated_flow_env["real_tok"],
        _real_caps(),
        pg_isolated_flow_env["wechat_id"],
    )
    phone.contacts["wxid_mgr_cust"] = ("王经理", "wxid_mgr_cust")
    phone.contacts["wxid_cust_a"] = ("陈女士", "wxid_cust_a")
    await phone.connect()
    try:
        assert (
            await c.put(
                "/api/v1/services/wechat-cs/operator-relay/config",
                headers=hdr,
                json={"subscription_id": sub_id, "enabled": True},
            )
        ).status_code == 200
        pair_resp = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/pairings",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "expected_operator_display_name": "王经理",
                    "expected_operator_wechat_id": "wxid_mgr_cust",
                    "ttl_sec": 600,
                },
            )
        ).json()
        assert (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "operator",
                    "pairing_code": pair_resp["pairing_code"],
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_flow",
                    "stable_contact_id": "wxid_mgr_cust",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "王经理",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_mgr_cust_1",
                },
                req_id="ctv_mgr_cust_1",
            )
        )["result"]["ok"] is True
        assert (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/notices",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "kind": "binding_test_notice",
                    "text": "TouchLink测试提醒：确认回执通道",
                    "client_request_id": "notice_cust_test_ok_1",
                    "deliver_to_device": True,
                },
            )
        ).json()["delivery_status"] == "ui_displayed"
        assert (
            await c.post(
                f"/api/v1/services/wechat-cs/operator-relay/pairings/{pair_resp['pairing']['id']}/confirm",
                headers=hdr,
                json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
            )
        ).status_code == 200
        assert (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_flow",
                    "stable_contact_id": "wxid_cust_a",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "陈女士",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_cust_a_1",
                },
                req_id="ctv_cust_a_1",
            )
        )["result"]["ok"] is True

        def _chat_set_and_tap_rpcs(start_idx: int) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
            slice_rpcs = phone.received_rpcs[start_idx:]
            sets = [
                r
                for r in slice_rpcs
                if r.get("method") == "action.exec"
                and ((r.get("params") or {}).get("action") or {}).get("type") == "set_text"
                and int(((r.get("params") or {}).get("action") or {}).get("y") or 0) >= 500
            ]
            taps = [
                r
                for r in slice_rpcs
                if r.get("method") == "action.exec"
                and ((r.get("params") or {}).get("action") or {}).get("type") == "tap"
                and int(((r.get("params") or {}).get("action") or {}).get("y") or 0) >= 850
            ]
            return sets, taps

        res_clean = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "customer_ref": "stable:wxid_cust_a",
                    "reply_text": "您好，现货充足",
                    "client_request_id": "cust_clean_1",
                },
            )
        ).json()
        assert res_clean["ok"] is True
        assert res_clean["outbound"]["status"] == "ui_displayed"
        assert res_clean["outbound"]["verification"]["input_target_verified"] is True
        assert res_clean["outbound"]["verification"]["pre_tap_target_verified"] is True
        assert res_clean["outbound"]["verification"]["pre_tap_text_verified"] is True

        phone.chat_input_hints["陈女士"] = "输入消息"
        rpc_idx = len(phone.received_rpcs)
        sent_before = len(phone.sent_records)
        res_hint_text_draft = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "customer_ref": "stable:wxid_cust_a",
                    "reply_text": "不应把无标志同字输入误判为占位",
                    "client_request_id": "cust_hint_text_draft_1",
                },
            )
        ).json()
        assert res_hint_text_draft["ok"] is False
        assert res_hint_text_draft["error_code"] == "CUSTOMER_INPUT_DRAFT_PRESENT"
        assert _chat_set_and_tap_rpcs(rpc_idx) == ([], [])
        assert len(phone.sent_records) == sent_before

        phone.chat_input_hints.pop("陈女士", None)
        phone.chat_input_flags["陈女士"] = ["showing_hint"]
        res_empty_showing_hint = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "customer_ref": "stable:wxid_cust_a",
                    "reply_text": "支持当天顺丰发出",
                    "client_request_id": "cust_hint_empty_flag_1",
                },
            )
        ).json()
        assert res_empty_showing_hint["ok"] is True
        assert res_empty_showing_hint["outbound"]["status"] == "ui_displayed"

        phone.chat_input_hints["陈女士"] = "可按住 转文字"
        phone.chat_input_flags["陈女士"] = ["showing_hint"]
        res_hint_flag = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "customer_ref": "stable:wxid_cust_a",
                    "reply_text": "请确认收货地址",
                    "client_request_id": "cust_hint_flag_1",
                },
            )
        ).json()
        assert res_hint_flag["ok"] is True
        assert res_hint_flag["outbound"]["status"] == "ui_displayed"

        phone.chat_input_hints["陈女士"] = "输入消息"
        phone.chat_input_flags["陈女士"] = ["showing_hint"]
        res_same_as_hint = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "customer_ref": "stable:wxid_cust_a",
                    "reply_text": "输入消息",
                    "client_request_id": "cust_same_as_hint_1",
                },
            )
        ).json()
        assert res_same_as_hint["ok"] is True
        assert res_same_as_hint["outbound"]["status"] == "ui_displayed"
        assert res_same_as_hint["outbound"]["verification"]["pre_tap_text_verified"] is True
        assert phone.sent_records[-1][2] == "输入消息"

        phone.hide_chat_input = True
        rpc_idx = len(phone.received_rpcs)
        sent_before = len(phone.sent_records)
        res_no_input = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "customer_ref": "stable:wxid_cust_a",
                    "reply_text": "无输入框不应盲点",
                    "client_request_id": "cust_no_input_1",
                },
            )
        ).json()
        assert res_no_input["ok"] is False
        assert res_no_input["error_code"] == "CHAT_INPUT_TARGET_UNCONFIRMED"
        assert "未安全确认" in res_no_input["error_detail"]
        assert _chat_set_and_tap_rpcs(rpc_idx) == ([], [])
        assert len(phone.sent_records) == sent_before
        phone.hide_chat_input = False

        def _switch_target_before_tap(_frame: dict[str, Any]) -> None:
            phone.active_chat_title = "误切客户"

        phone.on_set_text_hook = _switch_target_before_tap
        rpc_idx = len(phone.received_rpcs)
        sent_before = len(phone.sent_records)
        res_target_mismatch = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "customer_ref": "stable:wxid_cust_a",
                    "reply_text": "切窗后不应盲点发送",
                    "client_request_id": "cust_target_mismatch_1",
                },
            )
        ).json()
        phone.on_set_text_hook = None
        phone.active_chat_title = ""
        phone.chat_drafts["陈女士"] = ""
        assert res_target_mismatch["ok"] is False
        assert res_target_mismatch["error_code"] == "PRE_SEND_TARGET_MISMATCH"
        assert "目标客户聊天窗口" in res_target_mismatch["error_detail"]
        assert _chat_set_and_tap_rpcs(rpc_idx)[1] == []
        assert len(phone.sent_records) == sent_before

        reply_239 = "测" * 239
        phone.on_set_text_hook = lambda _f: phone.chat_drafts.__setitem__("陈女士", reply_239 + " ")
        rpc_idx = len(phone.received_rpcs)
        sent_before = len(phone.sent_records)
        res_trunc_ws = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "customer_ref": "stable:wxid_cust_a",
                    "reply_text": reply_239,
                    "client_request_id": "cust_trunc_ws_240",
                },
            )
        ).json()
        phone.on_set_text_hook = None
        phone.chat_drafts["陈女士"] = ""
        assert res_trunc_ws["ok"] is False
        assert res_trunc_ws["error_code"] == "PRE_SEND_INPUT_TEXT_MISMATCH"
        assert res_trunc_ws["outbound"]["verification"]["pre_tap_text_verified"] is False
        assert _chat_set_and_tap_rpcs(rpc_idx)[1] == []
        assert len(phone.sent_records) == sent_before

        for cid, raw_draft in (("cust_ws_draft_1", " \n "), ("cust_hint_ws_draft_1", "输入消息 ")):
            phone.chat_drafts["陈女士"] = raw_draft
            rpc_idx = len(phone.received_rpcs)
            sent_before = len(phone.sent_records)
            res_ws_draft = (
                await c.post(
                    "/api/v1/services/wechat-cs/channel/messages/send",
                    headers=mcp_hdr,
                    json={
                        "subscription_id": sub_id,
                        "customer_ref": "stable:wxid_cust_a",
                        "reply_text": "不应覆盖空白或带空白草稿",
                        "client_request_id": cid,
                    },
                )
            ).json()
            assert res_ws_draft["ok"] is False
            assert res_ws_draft["error_code"] == "CUSTOMER_INPUT_DRAFT_PRESENT"
            assert phone.chat_drafts["陈女士"] == raw_draft
            assert _chat_set_and_tap_rpcs(rpc_idx) == ([], [])
            assert len(phone.sent_records) == sent_before
        phone.chat_drafts["陈女士"] = ""

        secret_draft = "手工草稿_仅内部核对报价9800"
        phone.chat_drafts["陈女士"] = secret_draft
        rpc_idx = len(phone.received_rpcs)
        sent_before = len(phone.sent_records)
        res_draft = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "customer_ref": "stable:wxid_cust_a",
                    "reply_text": "模型自动回复不应覆盖草稿",
                    "client_request_id": "cust_draft_block_1",
                },
            )
        ).json()
        assert res_draft["ok"] is False
        assert res_draft["outbound"]["status"] == "failed"
        assert res_draft["error_code"] == "CUSTOMER_INPUT_DRAFT_PRESENT"
        assert "草稿" in res_draft["error_detail"]
        assert res_draft["outbound"]["verification"]["draft_detected"] is True
        assert secret_draft not in str(res_draft)
        assert phone.chat_drafts["陈女士"] == secret_draft
        assert _chat_set_and_tap_rpcs(rpc_idx) == ([], [])
        assert len(phone.sent_records) == sent_before

        logs_res = (await c.get(f"/api/v1/services/wechat-cs/logs?subscription_id={sub_id}", headers=hdr)).json()
        assert secret_draft not in str(logs_res)

        phone.chat_drafts["陈女士"] = ""
        rpc_replay_idx = len(phone.received_rpcs)
        res_draft_replay = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "customer_ref": "stable:wxid_cust_a",
                    "reply_text": "模型自动回复不应覆盖草稿",
                    "client_request_id": "cust_draft_block_1",
                },
            )
        ).json()
        assert res_draft_replay["ok"] is False
        assert res_draft_replay["idempotent_replay"] is True
        assert res_draft_replay["error_code"] == "CUSTOMER_INPUT_DRAFT_PRESENT"
        assert phone.received_rpcs[rpc_replay_idx:] == []
        assert len(phone.sent_records) == sent_before

        async with db.session_factory() as session:
            sub_row = await session.get(ServiceSubscription, sub_id)
            assert sub_row is not None
            await issue_relay_handle(session, sub=sub_row, customer_name="陈女士", round_seq_hint=52)
            await session.commit()

        ws_hub = pg_isolated_flow_env["ws_hub"]
        async def _wait_op_cmd(src_id: str) -> WeChatCsOperatorCommand:
            for _ in range(100):
                await asyncio.sleep(0.05)
                async with db.session_factory() as s:
                    row = (
                        await s.execute(
                            select(WeChatCsOperatorCommand)
                            .where(
                                WeChatCsOperatorCommand.subscription_id == sub_id,
                                WeChatCsOperatorCommand.source_msg_id == src_id,
                            )
                            .limit(1)
                        )
                    ).scalar_one_or_none()
                    if row is not None:
                        return row
            raise AssertionError(f"timeout waiting for operator command {src_id}")

        await phone.push_event(
            "WECHAT_OPERATOR_COMMAND",
            {
                "text": "接管 052",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_flow",
                "stable_contact_id": "wxid_mgr_cust",
                "stable_contact_id_verified": True,
                "contact_display_name": "王经理",
                "source_proof": "a11y_contact_profile",
                "source_msg_id": "op_tk_052",
                "deliver_receipt_to_device": False,
            },
            req_id="op_tk_052",
        )
        tk_cmd = await _wait_op_cmd("op_tk_052")
        assert tk_cmd.status == "executed"

        phone.chat_drafts["陈女士"] = secret_draft
        rpc_idx = len(phone.received_rpcs)
        sent_before = len(phone.sent_records)
        await phone.push_event(
            "WECHAT_OPERATOR_COMMAND",
            {
                "text": "回 052 经理确认可以加急处理",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_flow",
                "stable_contact_id": "wxid_mgr_cust",
                "stable_contact_id_verified": True,
                "contact_display_name": "王经理",
                "source_proof": "a11y_contact_profile",
                "source_msg_id": "op_reply_052_blk",
                "deliver_receipt_to_device": False,
            },
            req_id="op_reply_052_blk",
        )
        relay_blk_cmd = await _wait_op_cmd("op_reply_052_blk")
        assert relay_blk_cmd.status == "failed"
        assert relay_blk_cmd.error_code == "CUSTOMER_INPUT_DRAFT_PRESENT"
        assert "草稿" in relay_blk_cmd.response_text
        assert secret_draft not in relay_blk_cmd.response_text
        assert phone.chat_drafts["陈女士"] == secret_draft
        assert _chat_set_and_tap_rpcs(rpc_idx) == ([], [])
        assert len(phone.sent_records) == sent_before

        phone.chat_drafts["陈女士"] = ""
        rpc_idx = len(phone.received_rpcs)
        relay_dup = await record_device_operator_command_event(
            db,
            ws_hub,
            device_id=pg_isolated_flow_env["device_id"],
            payload={
                "text": "回 052 经理确认可以加急处理",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_flow",
                "stable_contact_id": "wxid_mgr_cust",
                "stable_contact_id_verified": True,
                "contact_display_name": "王经理",
                "source_proof": "a11y_contact_profile",
                "source_msg_id": "op_reply_052_blk",
                "deliver_receipt_to_device": False,
            },
        )
        assert relay_dup["ok"] is False
        assert relay_dup["deduplicated"] is True
        assert relay_dup["error_code"] == "CUSTOMER_INPUT_DRAFT_PRESENT"
        assert phone.received_rpcs[rpc_idx:] == []

        altered_secret = "临点前被人为改写的敏感尾句"
        def _mutate_before_tap(_frame: dict[str, Any]) -> None:
            phone.chat_drafts["陈女士"] = altered_secret

        phone.on_set_text_hook = _mutate_before_tap
        rpc_idx = len(phone.received_rpcs)
        sent_before = len(phone.sent_records)
        await phone.push_event(
            "WECHAT_OPERATOR_COMMAND",
            {
                "text": "回 052 经理二次确认今天发出",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_flow",
                "stable_contact_id": "wxid_mgr_cust",
                "stable_contact_id_verified": True,
                "contact_display_name": "王经理",
                "source_proof": "a11y_contact_profile",
                "source_msg_id": "op_reply_052_altered",
                "deliver_receipt_to_device": False,
            },
            req_id="op_reply_052_altered",
        )
        relay_altered_cmd = await _wait_op_cmd("op_reply_052_altered")
        phone.on_set_text_hook = None
        assert relay_altered_cmd.status == "failed"
        assert relay_altered_cmd.error_code == "PRE_SEND_INPUT_TEXT_MISMATCH"
        assert "不一致" in relay_altered_cmd.response_text
        assert altered_secret not in relay_altered_cmd.response_text
        assert _chat_set_and_tap_rpcs(rpc_idx)[1] == []
        assert len(phone.sent_records) == sent_before

        phone.chat_drafts["陈女士"] = ""
        await phone.push_event(
            "WECHAT_OPERATOR_COMMAND",
            {
                "text": "回 052 经理确认今天发出",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_flow",
                "stable_contact_id": "wxid_mgr_cust",
                "stable_contact_id_verified": True,
                "contact_display_name": "王经理",
                "source_proof": "a11y_contact_profile",
                "source_msg_id": "op_reply_052_ok",
                "deliver_receipt_to_device": False,
            },
            req_id="op_reply_052_ok",
        )
        relay_ok_cmd = await _wait_op_cmd("op_reply_052_ok")
        assert relay_ok_cmd.status == "ui_displayed"
        assert phone.sent_records[-1] == ("陈女士", "wxid_cust_a", "经理确认今天发出")
    finally:
        await phone.close()


@pytest.mark.asyncio
async def test_operator_receipt_pre_tap_readback_shifted_send_pairing_and_history_pg(pg_isolated_flow_env):
    from app.services.wechat_cs_channel import _utf16_unit_len

    c: httpx.AsyncClient = pg_isolated_flow_env["client"]
    hdr = pg_isolated_flow_env["hdr"]
    sub_id = pg_isolated_flow_env["sub_id"]
    db = pg_isolated_flow_env["db"]
    ws_hub = pg_isolated_flow_env["ws_hub"]

    phone = _SimDraftAwarePhone(
        pg_isolated_flow_env["ws_url"],
        pg_isolated_flow_env["device_id"],
        pg_isolated_flow_env["real_tok"],
        _real_caps(),
        pg_isolated_flow_env["wechat_id"],
    )
    phone.contacts["wxid_mgr_pre_tap"] = ("王经理", "wxid_mgr_pre_tap")
    phone.contacts["wxid_cust_pre_tap"] = ("周女士", "wxid_cust_pre_tap")
    await phone.connect()
    try:
        assert (
            await c.put(
                "/api/v1/services/wechat-cs/operator-relay/config",
                headers=hdr,
                json={"subscription_id": sub_id, "enabled": True},
            )
        ).status_code == 200
        pair_resp = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/pairings",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "expected_operator_display_name": "王经理",
                    "expected_operator_wechat_id": "wxid_mgr_pre_tap",
                    "ttl_sec": 600,
                },
            )
        ).json()
        pairing_id = pair_resp["pairing"]["id"]
        assert (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "operator",
                    "pairing_code": pair_resp["pairing_code"],
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_flow",
                    "stable_contact_id": "wxid_mgr_pre_tap",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "王经理",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_mgr_pre_tap_1",
                },
                req_id="ctv_mgr_pre_tap_1",
            )
        )["result"]["ok"] is True

        phone.chat_drafts["王经理"] = "   "
        rpc_idx = len(phone.received_rpcs)
        ws_draft_notice = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/notices",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "kind": "binding_test_notice",
                    "text": "TouchLink测试提醒：空格草稿拦截",
                    "client_request_id": "tn_ws_draft_1",
                    "deliver_to_device": True,
                },
            )
        ).json()
        assert ws_draft_notice["ok"] is False
        assert ws_draft_notice["delivery_status"] == "needs_review"
        assert ws_draft_notice["error_code"] == "OPERATOR_INPUT_DRAFT_PRESENT"
        assert phone.chat_drafts["王经理"] == "   "
        assert phone.sent_records == []
        assert [
            r
            for r in phone.received_rpcs[rpc_idx:]
            if r.get("method") == "action.exec"
            and ((r.get("params") or {}).get("action") or {}).get("type") == "set_text"
            and int(((r.get("params") or {}).get("action") or {}).get("y") or 0) >= 500
        ] == []
        phone.chat_drafts["王经理"] = ""

        phone.hide_chat_input = True
        no_input_notice = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/notices",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "kind": "binding_test_notice",
                    "text": "TouchLink测试提醒：无输入框拦截",
                    "client_request_id": "tn_no_input_1",
                    "deliver_to_device": True,
                },
            )
        ).json()
        assert no_input_notice["ok"] is False
        assert no_input_notice["delivery_status"] == "failed"
        assert no_input_notice["error_code"] == "CHAT_INPUT_TARGET_UNCONFIRMED"
        assert phone.sent_records == []
        phone.hide_chat_input = False

        too_long_notice = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/notices",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "kind": "binding_test_notice",
                    "text": "超长试收提醒" + ("测" * 240),
                    "client_request_id": "tn_too_long_1",
                    "deliver_to_device": True,
                },
            )
        ).json()
        assert too_long_notice["ok"] is False
        assert too_long_notice["delivery_status"] == "failed"
        assert too_long_notice["error_code"] == "OP_RECEIPT_TOO_LONG_UNVERIFIABLE"
        assert phone.sent_records == []

        phone.on_set_text_hook = lambda _f: phone.chat_drafts.__setitem__("王经理", "被截断或改写文本")
        mismatch_notice = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/notices",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "kind": "binding_test_notice",
                    "text": "TouchLink测试提醒：读回不一致停发",
                    "client_request_id": "tn_mismatch_1",
                    "deliver_to_device": True,
                },
            )
        ).json()
        phone.on_set_text_hook = None
        phone.chat_drafts["王经理"] = ""
        assert mismatch_notice["ok"] is False
        assert mismatch_notice["delivery_status"] == "failed"
        assert mismatch_notice["error_code"] == "PRE_SEND_INPUT_TEXT_MISMATCH"
        assert phone.sent_records == []

        phone.on_set_text_hook = lambda _f: setattr(phone, "active_chat_title", "误切群聊")
        switch_notice = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/notices",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "kind": "binding_test_notice",
                    "text": "TouchLink测试提醒：切窗拦截",
                    "client_request_id": "tn_switch_1",
                    "deliver_to_device": True,
                },
            )
        ).json()
        phone.on_set_text_hook = None
        phone.active_chat_title = ""
        phone.chat_drafts["王经理"] = ""
        assert switch_notice["ok"] is False
        assert switch_notice["delivery_status"] == "failed"
        assert switch_notice["error_code"] == "PRE_SEND_TARGET_MISMATCH"
        assert phone.sent_records == []

        bad_conf = await c.post(
            f"/api/v1/services/wechat-cs/operator-relay/pairings/{pairing_id}/confirm",
            headers=hdr,
            json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
        )
        assert bad_conf.status_code == 409

        phone.on_set_text_hook = lambda _f: setattr(phone, "send_button_bounds", [800, 770, 960, 850])
        shifted_notice = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/notices",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "kind": "binding_test_notice",
                    "text": "TouchLink测试提醒：发送按钮上移仍应精准命中",
                    "client_request_id": "tn_shifted_ok_1",
                    "deliver_to_device": True,
                },
            )
        ).json()
        phone.on_set_text_hook = None
        phone.send_button_bounds = None
        assert shifted_notice["ok"] is True
        assert shifted_notice["delivery_status"] == "ui_displayed"
        assert phone.tap_send_coords[-1] == (880, 810)
        assert phone.sent_records[-1] == ("王经理", "wxid_mgr_pre_tap", "TouchLink测试提醒：发送按钮上移仍应精准命中")

        assert (
            await c.post(
                f"/api/v1/services/wechat-cs/operator-relay/pairings/{pairing_id}/confirm",
                headers=hdr,
                json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
            )
        ).status_code == 200

        assert (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_flow",
                    "stable_contact_id": "wxid_cust_pre_tap",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "周女士",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "ctv_cust_pre_tap_1",
                },
                req_id="ctv_cust_pre_tap_1",
            )
        )["result"]["ok"] is True

        async with db.session_factory() as session:
            sub_now = await session.get(ServiceSubscription, sub_id)
            assert sub_now is not None
            h_row = await issue_relay_handle(
                session,
                sub=sub_now,
                customer_ref="stable:wxid_cust_pre_tap",
                round_seq_hint=66,
            )
            long_hist = ("历史详情核对👨‍👩‍👧‍👦👍🏽" * 18) + "手机号13911112222尾段校验"
            session.add(
                WeChatCsInboundEvent(
                    subscription_id=sub_id,
                    user_id=sub_now.user_id,
                    tenant_id=sub_now.tenant_id,
                    seq=801,
                    event_type="inbound_message",
                    customer_id=h_row.customer_id,
                    customer_name="周女士",
                    content_text=long_hist,
                    source_msg_id="hist_zhou_801",
                    dedupe_key="hist_zhou_dk_801",
                    direction="inbound",
                )
            )
            await session.commit()

        async def _wait_cmd(src_id: str) -> WeChatCsOperatorCommand:
            for _ in range(100):
                await asyncio.sleep(0.05)
                async with db.session_factory() as s:
                    row = (
                        await s.execute(
                            select(WeChatCsOperatorCommand).where(
                                WeChatCsOperatorCommand.subscription_id == sub_id,
                                WeChatCsOperatorCommand.source_msg_id == src_id,
                            ).limit(1)
                        )
                    ).scalar_one_or_none()
                    if row is not None:
                        return row
            raise AssertionError(f"timeout waiting for {src_id}")

        phone.chat_drafts["王经理"] = "  "
        sent_before_hist_draft = len(phone.sent_records)
        await phone.push_event(
            "WECHAT_OPERATOR_COMMAND",
            {
                "text": "记录 066",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_flow",
                "stable_contact_id": "wxid_mgr_pre_tap",
                "stable_contact_id_verified": True,
                "contact_display_name": "王经理",
                "source_proof": "a11y_contact_profile",
                "source_msg_id": "op_hist_066_draft",
                "deliver_receipt_to_device": True,
            },
            req_id="op_hist_066_draft",
        )
        await _wait_cmd("op_hist_066_draft")
        for _ in range(120):
            await asyncio.sleep(0.05)
            async with db.session_factory() as s:
                rcpt_row = (
                    await s.execute(
                        select(WeChatCsOperatorMessage).where(
                            WeChatCsOperatorMessage.subscription_id == sub_id,
                            WeChatCsOperatorMessage.direction == "outbound",
                            WeChatCsOperatorMessage.handle_code == "066",
                        ).order_by(WeChatCsOperatorMessage.created_at.desc()).limit(1)
                    )
                ).scalar_one_or_none()
                if rcpt_row is not None and rcpt_row.delivery_status != "pending_delivery":
                    break
        assert rcpt_row is not None
        assert rcpt_row.delivery_status == "needs_review"
        assert rcpt_row.meta_json.get("error_code") == "OPERATOR_INPUT_DRAFT_PRESENT"
        assert phone.chat_drafts["王经理"] == "  "
        assert len(phone.sent_records) == sent_before_hist_draft

        phone.chat_drafts["王经理"] = ""
        sent_before_hist_ok = len(phone.sent_records)
        await phone.push_event(
            "WECHAT_OPERATOR_COMMAND",
            {
                "text": "记录 066",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_flow",
                "stable_contact_id": "wxid_mgr_pre_tap",
                "stable_contact_id_verified": True,
                "contact_display_name": "王经理",
                "source_proof": "a11y_contact_profile",
                "source_msg_id": "op_hist_066_p1",
                "deliver_receipt_to_device": True,
            },
            req_id="op_hist_066_p1",
        )
        for _ in range(120):
            await asyncio.sleep(0.05)
            if len(phone.sent_records) > sent_before_hist_ok:
                break
        assert len(phone.sent_records) == sent_before_hist_ok + 1
        p1_sent = phone.sent_records[-1][2]
        assert _utf16_unit_len(p1_sent) < 240
        assert "第 1/" in p1_sent
        assert "记录 066 2" in p1_sent

        phone.drop_next_send_tap = True
        async with db.session_factory() as session:
            sub_now = await session.get(ServiceSubscription, sub_id)
            assert sub_now is not None
        sent_before_unk = len(phone.sent_records)
        unk_rcpt = await send_operator_receipt(
            db,
            ws_hub,
            sub=sub_now,
            operator_id="op_wxid_mgr_pre_tap",
            handle_code="066",
            text="未知状态测试回执",
            deliver_to_device=True,
            receipt_source_msg_id="rcpt_unk_no_retry_1",
            expected_binding_version=int(sub_now.binding_version or 1),
            expected_device_id=pg_isolated_flow_env["device_id"],
        )
        assert unk_rcpt["delivery_status"] == "unknown"
        assert unk_rcpt["error_code"] == "OP_RECEIPT_SEND_UNKNOWN"
        assert len(phone.sent_records) == sent_before_unk

        replay_unk = await send_operator_receipt(
            db,
            ws_hub,
            sub=sub_now,
            operator_id="op_wxid_mgr_pre_tap",
            handle_code="066",
            text="未知状态测试回执",
            deliver_to_device=True,
            receipt_source_msg_id="rcpt_unk_no_retry_1",
            expected_binding_version=int(sub_now.binding_version or 1),
            expected_device_id=pg_isolated_flow_env["device_id"],
        )
        assert replay_unk["idempotent_replay"] is True
        assert replay_unk["delivery_status"] == "unknown"
        assert len(phone.sent_records) == sent_before_unk
    finally:
        await phone.close()
