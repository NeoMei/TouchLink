from __future__ import annotations

import asyncio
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
    WeChatCsOperatorMessage,
    WeChatCsOperatorPairing,
    WeChatCsRelaySession,
    utcnow,
)
from app.main import create_app
from app.services.wechat_cs_channel import record_device_notification_event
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


def _node(
    text: str = "",
    desc: str = "",
    cls: str = "android.widget.TextView",
    bounds: list[int] | None = None,
    hint: str = "",
) -> dict[str, Any]:
    return {
        "cls": cls,
        "res": "",
        "text": text,
        "desc": desc,
        "hint": hint,
        "bounds": bounds or [100, 100, 400, 180],
        "flags": [],
    }


class _ReviewSimWsPhone:
    def __init__(self, ws_url: str, device_id: str, token: str, capabilities: list[str]) -> None:
        self.ws_url = ws_url
        self.device_id = device_id
        self.token = token
        self.capabilities = capabilities
        self.ws = None
        self._task: asyncio.Task[None] | None = None
        self._pending_acks: dict[str, asyncio.Future[dict[str, Any]]] = {}
        self.stage = "home"
        self.search_queries: list[str] = []
        self.sent_records: list[tuple[str, str, str]] = []
        self.last_typed = ""
        self.chat_inputs: dict[tuple[str, str], str] = {}
        self.active_chat_title = ""
        self.active_verified_stable_id = ""
        self.contacts: dict[str, tuple[str, str]] = {}
        self.logged_in_wechat_id = "wxid_cs_rev"
        self.active_clone_slot = "primary"
        self.home_unread_rows: list[str] = []
        self._pending_search_query = ""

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

    async def push_event(
        self,
        event_type: str,
        payload: dict[str, Any],
        req_id: str,
        *,
        method: str = "event.push",
    ) -> dict[str, Any]:
        return await self._call(method, {"type": event_type, "payload": payload}, req_id=req_id)

    async def _call(self, method: str, params: dict[str, Any], req_id: str | None = None) -> dict[str, Any]:
        rid = req_id or f"req_{len(self._pending_acks) + 1}_{method}"
        fut: asyncio.Future[dict[str, Any]] = asyncio.get_running_loop().create_future()
        self._pending_acks[rid] = fut
        await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "method": method, "params": params}))
        return await asyncio.wait_for(fut, timeout=15.0)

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
        rid = frame.get("id")
        method = frame.get("method")
        if method == "action.exec":
            act = ((frame.get("params") or {}).get("action") or {})
            atype = act.get("type")
            if atype == "open_app":
                self.stage = "home"
                await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True}}))
            elif atype == "set_text":
                txt = str(act.get("text") or "")
                self.last_typed = txt
                if self.stage == "search":
                    self.search_queries.append(txt)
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
                    q = self._pending_search_query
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
                        _node(text="返回", desc="返回", bounds=[20, 40, 120, 110]),
                        _node(text=self.active_chat_title, bounds=[300, 40, 700, 110]),
                    ]
                    if sent_text:
                        obs_nodes.append(_node(text=sent_text, bounds=[400, 600, 950, 700]))
                    obs_nodes.extend(
                        [
                            _node(text="", hint="输入消息", cls="android.widget.EditText", bounds=[120, 880, 760, 960]),
                            _node(text="发送", cls="android.widget.Button", bounds=[800, 880, 960, 960]),
                        ]
                    )
                    obs = self._obs(obs_nodes)
                    await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True, "observation": obs}}))
                else:
                    await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True}}))
        elif method == "observe.snapshot":
            if self.stage == "home":
                nodes = [
                    _node(desc="搜索", bounds=[860, 40, 960, 110]),
                    _node(text="微信", bounds=[50, 920, 200, 980]),
                    _node(text="通讯录", bounds=[300, 920, 450, 980]),
                ]
                for idx, row_txt in enumerate(self.home_unread_rows):
                    y1 = 220 + idx * 120
                    nodes.append(_node(text=row_txt, bounds=[80, y1, 920, y1 + 80]))
            elif self.stage == "search":
                nodes = [_node(hint="搜索", cls="android.widget.EditText", bounds=[120, 60, 850, 130])]
            elif self.stage == "search_results":
                q = self._pending_search_query
                if q in self.contacts:
                    cname, wxid = self.contacts[q]
                    nodes = [
                        _node(text="联系人", bounds=[60, 180, 300, 230]),
                        _node(text=cname, bounds=[140, 250, 760, 300]),
                        _node(text=f"微信号：{wxid}", bounds=[140, 305, 760, 345]),
                    ]
                else:
                    nodes = [_node(text="联系人", bounds=[60, 180, 300, 230])]
            else:
                cur_input = self.chat_inputs.get((self.active_chat_title, self.active_verified_stable_id), "")
                nodes = [
                    _node(text="返回", desc="返回", bounds=[20, 40, 120, 110]),
                    _node(text=self.active_chat_title, bounds=[300, 40, 700, 110]),
                    _node(text=cur_input, hint="输入消息", cls="android.widget.EditText", bounds=[120, 880, 760, 960]),
                    _node(text="发送", cls="android.widget.Button", bounds=[800, 880, 960, 960]),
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
async def pg_rev_env():
    pytest.importorskip("asyncpg")
    initdb_bin, pg_ctl_bin = _resolve_pg_bin_pair()
    if not initdb_bin or not pg_ctl_bin:
        pytest.skip("PostgreSQL binaries not configured")

    tmpdir = Path(tempfile.mkdtemp(prefix="tl-pg-pr8rev-"))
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
            login = await client.post("/api/v1/auth/dev-login", json={"username": "pr8_rev_ops", "role": "admin"})
            hdr = {"Authorization": f"Bearer {login.json()['access_token']}"}
            ws0 = (await client.get("/api/v1/services/wechat-cs", headers=hdr)).json()
            sub_id = ws0["subscription"]["id"]
            real_tok = "devtok_pg_pr8_rev_01"
            async with app.state.db.session_factory() as session:
                session.add(
                    Device(
                        id="dev-pg-rev-01",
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
                    "bound_device_id": "dev-pg-rev-01",
                    "wechat_account_name": "PR8评审客服",
                    "wechat_id": "wxid_cs_rev",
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


async def _bind_and_confirm_operator(
    c: httpx.AsyncClient,
    mcp_hdr: dict[str, str],
    phone: _ReviewSimWsPhone,
    sub_id: str,
    *,
    op_name: str = "王经理",
    op_wxid: str = "wxid_wang_mgr",
) -> tuple[str, int]:
    phone.contacts[op_wxid] = (op_name, op_wxid)
    pair_resp = await c.post(
        "/api/v1/services/wechat-cs/operator-relay/pairings",
        headers=mcp_hdr,
        json={
            "subscription_id": sub_id,
            "expected_operator_display_name": op_name,
            "expected_operator_wechat_id": op_wxid,
        },
    )
    if pair_resp.status_code == 409:
        raise AssertionError(pair_resp.text)
    p_data = pair_resp.json()
    code = p_data["pairing_code"]
    pairing_id = p_data["pairing"]["id"]
    mgr_ctv = (
        await phone.push_event(
            "WECHAT_CONTACT_VERIFIED",
            {
                "role": "manager",
                "clone_slot": "primary",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_rev",
                "stable_contact_id": op_wxid,
                "stable_contact_id_verified": True,
                "contact_display_name": op_name,
                "pairing_code": code,
                "source_proof": "a11y_contact_profile",
                "identity_confidence": "verified_device",
                "verification_id": f"ctv_mgr_{code}",
                "dedupe_key": f"ctv_mgr_{code}",
            },
            req_id=f"ctv_mgr_{code}",
        )
    )["result"]
    assert mgr_ctv["ok"] is True

    notice = (
        await c.post(
            "/api/v1/services/wechat-cs/operator-relay/notices",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "kind": "binding_test_notice",
                "text": "PR8评审测试提醒，无客户数据",
                "client_request_id": f"notice_{code}",
            },
        )
    ).json()
    assert notice["ok"] is True

    conf = (
        await c.post(
            f"/api/v1/services/wechat-cs/operator-relay/pairings/{pairing_id}/confirm",
            headers=mcp_hdr,
            json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
        )
    ).json()
    assert conf["ok"] is True
    mgr_ctv_after = (
        await phone.push_event(
            "WECHAT_CONTACT_VERIFIED",
            {
                "role": "manager",
                "clone_slot": "primary",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_rev",
                "stable_contact_id": op_wxid,
                "stable_contact_id_verified": True,
                "contact_display_name": op_name,
                "source_proof": "a11y_contact_profile",
                "identity_confidence": "verified_device",
                "verification_id": f"ctv_mgr_post_{code}",
                "dedupe_key": f"ctv_mgr_post_{code}",
            },
            req_id=f"ctv_mgr_post_{code}",
        )
    )["result"]
    assert mgr_ctv_after["ok"] is True
    return mgr_ctv_after["contact_verification_id"], int(conf["binding_version"])


@pytest.mark.asyncio
async def test_review1_pairing_divert_disabled_vs_enabled_and_operator_isolation_pg(pg_rev_env):
    c: httpx.AsyncClient = pg_rev_env["client"]
    hdr = pg_rev_env["hdr"]
    mcp_hdr = pg_rev_env["mcp_hdr"]
    sub_id = pg_rev_env["sub_id"]
    db = pg_rev_env["db"]
    ws_hub = pg_rev_env["ws_hub"]

    phone = _ReviewSimWsPhone(pg_rev_env["ws_url"], "dev-pg-rev-01", pg_rev_env["real_tok"], _real_caps())
    await phone.connect()
    try:
        # 1. Relay disabled: ordinary customer message containing "绑定 ABC123" MUST NOT be diverted as pairing code
        await phone.push_event(
            "NOTIFICATION_RECEIVED",
            {
                "pkg": "com.tencent.mm",
                "title": "张三",
                "text": "绑定 ABC123",
                "full_text": "绑定 ABC123",
                "clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "is_group": False,
                "source_msg_id": "notif_cust_disabled_1",
            },
            req_id="notif_cust_disabled_1",
        )
        await asyncio.sleep(0.15)
        evs1 = (await c.get("/api/v1/services/wechat-cs/channel/events?cursor_seq=0", headers=mcp_hdr)).json()["events"]
        assert any(
            e["event_type"] == "notification_hint" and e["customer_name"] == "张三" and e["raw_summary"] == "绑定 ABC123"
            for e in evs1
        )
        woke_disabled = await record_device_notification_event(
            db,
            device_id="dev-pg-rev-01",
            pkg="com.tencent.mm",
            title="张三",
            text="绑定 ABC123",
            ts_ms=1766300001000,
            payload={"clone_slot": "primary", "android_user_id": 0, "source_msg_id": "notif_cust_disabled_2"},
            ws_hub=ws_hub,
        )
        assert woke_disabled == [sub_id]

        # 2. Relay enabled: verify valid pairing is checked before diverting
        en_resp = await c.put(
            "/api/v1/services/wechat-cs/operator-relay/config",
            headers=hdr,
            json={"subscription_id": sub_id, "enabled": True},
        )
        assert en_resp.status_code == 200

        # No pending pairing -> "绑定 ABC123" from customer MUST enter notification_hint normally
        woke_no_pair = await record_device_notification_event(
            db,
            device_id="dev-pg-rev-01",
            pkg="com.tencent.mm",
            title="李四",
            text="绑定 ABC123",
            ts_ms=1766300002000,
            payload={"clone_slot": "primary", "android_user_id": 0, "source_msg_id": "notif_cust_nopair"},
            ws_hub=ws_hub,
        )
        assert woke_no_pair == [sub_id]

        # Issue pairing, expire it -> expired code MUST NOT divert customer message
        p_exp_res = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/pairings",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "expected_operator_display_name": "王经理",
                    "expected_operator_wechat_id": "wxid_wang_mgr",
                },
            )
        ).json()
        exp_code = p_exp_res["pairing_code"]
        exp_id = p_exp_res["pairing"]["id"]
        async with db.session_factory() as session:
            p_row = await session.get(WeChatCsOperatorPairing, exp_id)
            assert p_row is not None
            p_row.expires_at = utcnow().replace(year=2020)
            await session.commit()

        woke_exp = await record_device_notification_event(
            db,
            device_id="dev-pg-rev-01",
            pkg="com.tencent.mm",
            title="王五",
            text=f"绑定 {exp_code}",
            ts_ms=1766300003000,
            payload={"clone_slot": "primary", "android_user_id": 0, "source_msg_id": "notif_cust_exppair"},
            ws_hub=ws_hub,
        )
        assert woke_exp == [sub_id]

        # Valid active pending pairing -> MUST divert and isolate away from customer queue
        p_ok_res = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/pairings",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "expected_operator_display_name": "王经理",
                    "expected_operator_wechat_id": "wxid_wang_mgr",
                },
            )
        ).json()
        ok_code = p_ok_res["pairing_code"]
        ok_pair_id = p_ok_res["pairing"]["id"]

        woke_valid_pair = await record_device_notification_event(
            db,
            device_id="dev-pg-rev-01",
            pkg="com.tencent.mm",
            title="王经理",
            text=f"绑定 {ok_code}",
            ts_ms=1766300004000,
            payload={"clone_slot": "primary", "android_user_id": 0, "source_msg_id": "notif_valid_pair"},
            ws_hub=ws_hub,
        )
        assert woke_valid_pair == []

        # 3. Complete binding & confirmation, then close relay (enabled=False):
        #    known manager private chat MUST remain isolated, while customer "绑定 ABC123" MUST NOT be diverted
        phone.contacts["wxid_wang_mgr"] = ("王经理", "wxid_wang_mgr")
        mgr_ctv = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "manager",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_rev",
                    "stable_contact_id": "wxid_wang_mgr",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "王经理",
                    "pairing_code": ok_code,
                    "source_proof": "a11y_contact_profile",
                    "identity_confidence": "verified_device",
                    "verification_id": "ctv_mgr_rev1",
                    "dedupe_key": "ctv_mgr_rev1",
                },
                req_id="ctv_mgr_rev1",
            )
        )["result"]
        assert mgr_ctv["ok"] is True
        notice = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/notices",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "kind": "binding_test_notice",
                    "text": "PR8评审1绑定测试提醒，无客户数据",
                    "client_request_id": "tn_rev1_1",
                },
            )
        ).json()
        assert notice["ok"] is True
        conf = (
            await c.post(
                f"/api/v1/services/wechat-cs/operator-relay/pairings/{ok_pair_id}/confirm",
                headers=mcp_hdr,
                json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
            )
        ).json()
        assert conf["ok"] is True

        off_resp = await c.put(
            "/api/v1/services/wechat-cs/operator-relay/config",
            headers=hdr,
            json={"subscription_id": sub_id, "enabled": False},
        )
        assert off_resp.status_code == 200

        woke_mgr_while_off = await record_device_notification_event(
            db,
            device_id="dev-pg-rev-01",
            pkg="com.tencent.mm",
            title="王经理",
            text="在吗，帮我看下客户",
            ts_ms=1766300005000,
            payload={"clone_slot": "primary", "android_user_id": 0, "source_msg_id": "notif_mgr_off_1"},
            ws_hub=ws_hub,
        )
        assert woke_mgr_while_off == []

        woke_cust_while_off = await record_device_notification_event(
            db,
            device_id="dev-pg-rev-01",
            pkg="com.tencent.mm",
            title="赵六",
            text="绑定 ABC123",
            ts_ms=1766300006000,
            payload={"clone_slot": "primary", "android_user_id": 0, "source_msg_id": "notif_cust_off_1"},
            ws_hub=ws_hub,
        )
        assert woke_cust_while_off == [sub_id]

        async with db.session_factory() as session:
            mgr_cust = (
                await session.execute(
                    select(WeChatCsCustomer).where(
                        WeChatCsCustomer.subscription_id == sub_id,
                        WeChatCsCustomer.customer_name == "王经理",
                    )
                )
            ).scalar_one_or_none()
            assert mgr_cust is None
            mgr_evs = list(
                (
                    await session.execute(
                        select(WeChatCsInboundEvent).where(
                            WeChatCsInboundEvent.subscription_id == sub_id,
                            WeChatCsInboundEvent.customer_name == "王经理",
                        )
                    )
                ).scalars().all()
            )
            assert mgr_evs == []
            all_hints = list(
                (
                    await session.execute(
                        select(WeChatCsInboundEvent).where(
                            WeChatCsInboundEvent.subscription_id == sub_id,
                            WeChatCsInboundEvent.event_type == "notification_hint",
                        )
                    )
                ).scalars().all()
            )
            hint_names = {ev.customer_name for ev in all_hints}
            assert {"张三", "李四", "王五", "赵六"}.issubset(hint_names)
    finally:
        await phone.close()


@pytest.mark.asyncio
async def test_review2_unread_reconcile_operator_isolation_and_same_name_review_pg(pg_rev_env):
    c: httpx.AsyncClient = pg_rev_env["client"]
    hdr = pg_rev_env["hdr"]
    mcp_hdr = pg_rev_env["mcp_hdr"]
    sub_id = pg_rev_env["sub_id"]
    db = pg_rev_env["db"]

    phone = _ReviewSimWsPhone(pg_rev_env["ws_url"], "dev-pg-rev-01", pg_rev_env["real_tok"], _real_caps())
    await phone.connect()
    try:
        await c.put(
            "/api/v1/services/wechat-cs/operator-relay/config",
            headers=hdr,
            json={"subscription_id": sub_id, "enabled": True},
        )
        await _bind_and_confirm_operator(c, mcp_hdr, phone, sub_id, op_name="王经理", op_wxid="wxid_wang_mgr")

        # 1. Pure manager unread row on home screen MUST NOT enter unread_detected or WeChatCsCustomer
        phone.stage = "home"
        phone.home_unread_rows = [
            "王经理 未读 2条消息",
            "陈女士 未读 请问今天能发货吗",
        ]
        rec1 = await c.post("/api/v1/services/wechat-cs/channel/reconcile", headers=mcp_hdr, json={})
        assert rec1.status_code == 200, rec1.text
        body1 = rec1.json()
        assert body1["needs_unread_reconcile"] is False
        cand_names1 = [item["customer_name"] for item in body1["unread_candidates"]]
        assert cand_names1 == ["陈女士"]

        async with db.session_factory() as session:
            sub1 = await session.get(ServiceSubscription, sub_id)
            assert sub1 is not None
            assert sub1.needs_unread_reconcile is False
            mgr_cust = (
                await session.execute(
                    select(WeChatCsCustomer).where(
                        WeChatCsCustomer.subscription_id == sub_id,
                        WeChatCsCustomer.customer_name == "王经理",
                    )
                )
            ).scalar_one_or_none()
            assert mgr_cust is None
            unread_evs1 = list(
                (
                    await session.execute(
                        select(WeChatCsInboundEvent).where(
                            WeChatCsInboundEvent.subscription_id == sub_id,
                            WeChatCsInboundEvent.event_type == "unread_detected",
                        )
                    )
                ).scalars().all()
            )
            assert [ev.customer_name for ev in unread_evs1] == ["陈女士"]

        # 2. Customer shares the exact same display name as the manager ("王经理") ->
        #    reconcile MUST conservatively skip that unread row and mark needs_unread_reconcile=True
        dup_ctv = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_rev",
                    "stable_contact_id": "wxid_cust_wang_dup",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "王经理",
                    "source_proof": "a11y_contact_profile",
                    "identity_confidence": "verified_device",
                    "verification_id": "ctv_dup_wang",
                    "dedupe_key": "ctv_dup_wang",
                },
                req_id="ctv_dup_wang",
            )
        )["result"]
        assert dup_ctv["ok"] is True

        async with db.session_factory() as session:
            dup_cust_before = (
                await session.execute(
                    select(WeChatCsCustomer).where(
                        WeChatCsCustomer.subscription_id == sub_id,
                        WeChatCsCustomer.stable_contact_id == "wxid_cust_wang_dup",
                    )
                )
            ).scalar_one()
            seq_before = int(dup_cust_before.last_inbound_seq or 0)
            text_before = dup_cust_before.last_incoming_text

        phone.stage = "home"
        phone.home_unread_rows = [
            "王经理 未读 同名消息不应误入客户表",
            "周先生 未读 咨询退换货",
        ]
        rec2 = await c.post("/api/v1/services/wechat-cs/channel/reconcile", headers=mcp_hdr, json={})
        assert rec2.status_code == 200, rec2.text
        body2 = rec2.json()
        assert body2["needs_unread_reconcile"] is True
        assert [item["customer_name"] for item in body2["unread_candidates"]] == ["周先生"]

        ev_state = (await c.get("/api/v1/services/wechat-cs/channel/events?cursor_seq=0", headers=mcp_hdr)).json()
        assert ev_state["needs_unread_reconcile"] is True
        assert ev_state["reconcile_warning"]
        resync_evs = [
            e
            for e in ev_state["events"]
            if e["event_type"] == "resync_required" and (e["meta"] or {}).get("reason") == "operator_customer_name_collision"
        ]
        assert len(resync_evs) == 1
        assert resync_evs[0]["needs_read_confirm"] is True
        assert resync_evs[0]["meta"]["needs_review"] is True

        async with db.session_factory() as session:
            sub2 = await session.get(ServiceSubscription, sub_id)
            assert sub2 is not None
            assert sub2.needs_unread_reconcile is True
            dup_cust_after = (
                await session.execute(
                    select(WeChatCsCustomer).where(
                        WeChatCsCustomer.subscription_id == sub_id,
                        WeChatCsCustomer.stable_contact_id == "wxid_cust_wang_dup",
                    )
                )
            ).scalar_one()
            assert int(dup_cust_after.last_inbound_seq or 0) == seq_before
            assert dup_cust_after.last_incoming_text == text_before
            unread_wang = list(
                (
                    await session.execute(
                        select(WeChatCsInboundEvent).where(
                            WeChatCsInboundEvent.subscription_id == sub_id,
                            WeChatCsInboundEvent.event_type == "unread_detected",
                            WeChatCsInboundEvent.customer_name == "王经理",
                        )
                    )
                ).scalars().all()
            )
            assert unread_wang == []
            review_logs = list(
                (
                    await session.execute(
                        select(WeChatCsEventLog).where(
                            WeChatCsEventLog.subscription_id == sub_id,
                            WeChatCsEventLog.action_taken == "unread_reconcile_review",
                            WeChatCsEventLog.status == "needs_review",
                        )
                    )
                ).scalars().all()
            )
            assert len(review_logs) == 1

        phone.stage = "home"
        phone.home_unread_rows = [
            "吴女士 未读 售后进度怎么样",
        ]
        rec3 = await c.post("/api/v1/services/wechat-cs/channel/reconcile", headers=mcp_hdr, json={})
        assert rec3.status_code == 200, rec3.text
        body3 = rec3.json()
        assert body3["needs_unread_reconcile"] is False
        assert [item["customer_name"] for item in body3["unread_candidates"]] == ["吴女士"]

        ev_state3 = (await c.get("/api/v1/services/wechat-cs/channel/events?cursor_seq=0", headers=mcp_hdr)).json()
        assert ev_state3["needs_unread_reconcile"] is False

        async with db.session_factory() as session:
            sub3 = await session.get(ServiceSubscription, sub_id)
            assert sub3 is not None
            assert sub3.needs_unread_reconcile is False
    finally:
        await phone.close()


@pytest.mark.asyncio
async def test_review3_takeover_live_collect_only_single_owner_no_dup_and_release_pg(pg_rev_env):
    c: httpx.AsyncClient = pg_rev_env["client"]
    hdr = pg_rev_env["hdr"]
    mcp_hdr = pg_rev_env["mcp_hdr"]
    sub_id = pg_rev_env["sub_id"]
    db = pg_rev_env["db"]

    phone = _ReviewSimWsPhone(pg_rev_env["ws_url"], "dev-pg-rev-01", pg_rev_env["real_tok"], _real_caps())
    await phone.connect()
    try:
        await c.put(
            "/api/v1/services/wechat-cs/operator-relay/config",
            headers=hdr,
            json={"subscription_id": sub_id, "enabled": True},
        )
        op_ctv_id, cur_bv = await _bind_and_confirm_operator(c, mcp_hdr, phone, sub_id, op_name="王经理", op_wxid="wxid_wang_mgr")

        phone.contacts["wxid_cust_lin"] = ("林女士", "wxid_cust_lin")
        phone.contacts["wxid_cust_zhao"] = ("赵先生", "wxid_cust_zhao")
        phone.contacts["wxid_cust_other"] = ("孙先生", "wxid_cust_other")

        lin_ctv = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_rev",
                    "stable_contact_id": "wxid_cust_lin",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "林女士",
                    "source_proof": "a11y_contact_profile",
                    "identity_confidence": "verified_device",
                    "verification_id": "ctv_lin_rev3",
                    "dedupe_key": "ctv_lin_rev3",
                },
                req_id="ctv_lin_rev3",
            )
        )["result"]
        zhao_ctv = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_rev",
                    "stable_contact_id": "wxid_cust_zhao",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "赵先生",
                    "source_proof": "a11y_contact_profile",
                    "identity_confidence": "verified_device",
                    "verification_id": "ctv_zhao_rev3",
                    "dedupe_key": "ctv_zhao_rev3",
                },
                req_id="ctv_zhao_rev3",
            )
        )["result"]
        other_ctv = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_rev",
                    "stable_contact_id": "wxid_cust_other",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "孙先生",
                    "source_proof": "a11y_contact_profile",
                    "identity_confidence": "verified_device",
                    "verification_id": "ctv_other_rev3",
                    "dedupe_key": "ctv_other_rev3",
                },
                req_id="ctv_other_rev3",
            )
        )["result"]
        assert lin_ctv["ok"] and zhao_ctv["ok"] and other_ctv["ok"]

        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            assert sub is not None
            await issue_relay_handle(session, sub=sub, customer_ref="stable:wxid_cust_lin", round_seq_hint=41)
            await issue_relay_handle(session, sub=sub, customer_ref="stable:wxid_cust_other", round_seq_hint=42)
            await session.commit()

        tk_ack = (
            await phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": cur_bv,
                    "verified_wechat_id": "wxid_cs_rev",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_wang_mgr",
                    "role": "operator",
                    "observed_header_title": "王经理",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "op_tk_041",
                    "content_text": "接管 041",
                    "occurred_at": "2026-12-21T02:00:00Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "op_tk_041",
                    "contact_verification_id": op_ctv_id,
                },
                req_id="op_tk_041",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert tk_ack["ok"] is True
        assert tk_ack["command_kind"] == "takeover"

        sent_before_m1 = len(phone.sent_records)

        # 1. Live inbound during takeover -> reliably persisted, marked collect_only & auto_reply_allowed=False, no draft/reply
        m1_payload = {
            "subscription_id": sub_id,
            "binding_version": cur_bv,
            "verified_wechat_id": "wxid_cs_rev",
            "wechat_clone_slot": "primary",
            "android_user_id": 0,
            "stable_contact_id_verified": True,
            "identity_confidence": "verified_device",
            "stable_contact_id": "wxid_cust_lin",
            "role": "customer",
            "observed_header_title": "林女士",
            "source_proof": "a11y_verified_live_chat",
            "source_msg_id": "live_lin_tk_1",
            "content_text": "请问现在能改收货地址吗？",
            "occurred_at": "2026-12-21T02:00:10Z",
            "direction": "inbound",
            "is_group": False,
            "dedupe_key": "dk_lin_tk_1",
            "contact_verification_id": lin_ctv["contact_verification_id"],
        }
        m1_ack = (await phone.push_event("WECHAT_CHAT_LIVE", m1_payload, req_id="live_lin_tk_1", method="event.pushEventWithAck"))["result"]
        assert m1_ack["ok"] is True
        assert m1_ack["accepted"] is True
        assert m1_ack["deduplicated"] is False
        assert m1_ack["collect_only"] is True
        assert m1_ack["auto_reply_allowed"] is False
        assert m1_ack["draft_allowed"] is False
        assert m1_ack["human_takeover"] is True
        m1_meta = m1_ack["event"]["meta"]
        assert m1_meta["collect_only"] is True
        assert m1_meta["auto_reply_allowed"] is False
        assert m1_meta["draft_allowed"] is False
        assert m1_meta["reply_allowed"] is False
        assert m1_meta["human_takeover"] is True

        for _ in range(100):
            await asyncio.sleep(0.05)
            if any(r[0] == "王经理" and "请问现在能改收货地址吗？" in r[2] for r in phone.sent_records[sent_before_m1:]):
                break
        fwd_m1 = [r for r in phone.sent_records[sent_before_m1:] if r[0] == "王经理" and "请问现在能改收货地址吗？" in r[2]]
        assert len(fwd_m1) == 1
        assert "[041]" in fwd_m1[0][2]

        # Outbound draft/reply by AI/external agent during takeover MUST be blocked
        blocked_send = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "send_during_tk_blocked",
                    "customer_ref": "stable:wxid_cust_lin",
                    "reply_text": "接管期间不允许AI草稿或回复",
                },
            )
        ).json()
        assert blocked_send["ok"] is False
        assert blocked_send["error_code"] == "HUMAN_TAKEOVER"
        assert blocked_send["outbound"]["status"] == "cancelled_takeover"
        assert not any(r[0] == "林女士" for r in phone.sent_records)

        # 2. Retry / duplicate & concurrent live push MUST NOT duplicate DB row or duplicate forward
        m1_retry = dict(m1_payload)
        m1_retry["dedupe_key"] = "dk_lin_tk_1_retry"
        m1_dup_ack = (await phone.push_event("WECHAT_CHAT_LIVE", m1_retry, req_id="live_lin_tk_1_dup", method="event.pushEventWithAck"))["result"]
        assert m1_dup_ack["ok"] is True
        assert m1_dup_ack["deduplicated"] is True
        assert m1_dup_ack["collect_only"] is True
        assert m1_dup_ack["auto_reply_allowed"] is False

        m2_payload = {
            **m1_payload,
            "source_msg_id": "live_lin_tk_2",
            "content_text": "新地址在上海市静安区",
            "occurred_at": "2026-12-21T02:00:20Z",
            "dedupe_key": "dk_lin_tk_2",
        }
        m2_payload_b = {
            **m2_payload,
            "dedupe_key": "dk_lin_tk_2_race",
        }
        res_a, res_b = await asyncio.gather(
            phone.push_event("WECHAT_CHAT_LIVE", m2_payload, req_id="live_lin_tk_2a", method="event.pushEventWithAck"),
            phone.push_event("WECHAT_CHAT_LIVE", m2_payload_b, req_id="live_lin_tk_2b", method="event.pushEventWithAck"),
        )
        acks_m2 = [res_a["result"], res_b["result"]]
        assert sorted(bool(x["deduplicated"]) for x in acks_m2) == [False, True]
        for _ in range(100):
            await asyncio.sleep(0.05)
            if any(r[0] == "王经理" and "新地址在上海市静安区" in r[2] for r in phone.sent_records):
                break
        await asyncio.sleep(0.15)
        fwd_m1_all = [r for r in phone.sent_records if r[0] == "王经理" and "请问现在能改收货地址吗？" in r[2]]
        fwd_m2_all = [r for r in phone.sent_records if r[0] == "王经理" and "新地址在上海市静安区" in r[2]]
        assert len(fwd_m1_all) == 1
        assert len(fwd_m2_all) == 1

        # Single-owner check: if a takeover belongs to a different owner (not matching active handle/operator),
        # live message is still collect_only=True/auto_reply_allowed=False, and MUST NOT forward to wrong manager
        async with db.session_factory() as session:
            other_cust = (
                await session.execute(
                    select(WeChatCsCustomer).where(
                        WeChatCsCustomer.subscription_id == sub_id,
                        WeChatCsCustomer.stable_contact_id == "wxid_cust_other",
                    )
                )
            ).scalar_one()
            other_cust.human_takeover = True
            other_cust.assigned_owner = "human:op_other_manager"
            other_cust.takeover_version = int(other_cust.takeover_version or 0) + 1
            h42 = (
                await session.execute(
                    select(WeChatCsRelaySession).where(
                        WeChatCsRelaySession.subscription_id == sub_id,
                        WeChatCsRelaySession.handle_code == "042",
                    )
                )
            ).scalar_one()
            h42.status = "active_takeover"
            h42.takeover_version = other_cust.takeover_version
            await session.commit()

        other_ack = (
            await phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": cur_bv,
                    "verified_wechat_id": "wxid_cs_rev",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_cust_other",
                    "role": "customer",
                    "observed_header_title": "孙先生",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "live_other_tk_1",
                    "content_text": "非当前负责人不得错转发",
                    "occurred_at": "2026-12-21T02:00:25Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "dk_other_tk_1",
                    "contact_verification_id": other_ctv["contact_verification_id"],
                },
                req_id="live_other_tk_1",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert other_ack["ok"] is True
        assert other_ack["collect_only"] is True
        assert other_ack["auto_reply_allowed"] is False
        await asyncio.sleep(0.15)
        assert not any("非当前负责人不得错转发" in r[2] for r in phone.sent_records)

        # 3. Other customer ("赵先生") NOT in takeover is unaffected
        zhao_ack = (
            await phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": cur_bv,
                    "verified_wechat_id": "wxid_cs_rev",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_cust_zhao",
                    "role": "customer",
                    "observed_header_title": "赵先生",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "live_zhao_1",
                    "content_text": "请问有黑色XL吗？",
                    "occurred_at": "2026-12-21T02:00:30Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "dk_zhao_1",
                    "contact_verification_id": zhao_ctv["contact_verification_id"],
                },
                req_id="live_zhao_1",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert zhao_ack["ok"] is True
        assert zhao_ack["collect_only"] is False
        assert zhao_ack["auto_reply_allowed"] is True
        assert zhao_ack["draft_allowed"] is True
        assert zhao_ack["human_takeover"] is False
        await asyncio.sleep(0.1)
        assert not any("请问有黑色XL吗？" in r[2] for r in phone.sent_records)

        zhao_send = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "send_zhao_normal",
                    "customer_ref": "stable:wxid_cust_zhao",
                    "reply_text": "黑色XL有现货，可以直接拍下。",
                },
            )
        ).json()
        assert zhao_send["ok"] is True
        assert zhao_send["outbound"]["status"] == "ui_displayed"

        # 4. Release Customer A ("交还 041") -> subsequent live messages behave normally
        rel_ack = (
            await phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": cur_bv,
                    "verified_wechat_id": "wxid_cs_rev",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_wang_mgr",
                    "role": "operator",
                    "observed_header_title": "王经理",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "op_rel_041",
                    "content_text": "交还 041",
                    "occurred_at": "2026-12-21T02:01:00Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "op_rel_041",
                    "contact_verification_id": op_ctv_id,
                },
                req_id="op_rel_041",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert rel_ack["ok"] is True
        assert rel_ack["command_kind"] == "release"

        sent_after_rel = len(phone.sent_records)
        m3_ack = (
            await phone.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    **m1_payload,
                    "source_msg_id": "live_lin_after_rel",
                    "content_text": "好的谢谢，另外发票怎么开？",
                    "occurred_at": "2026-12-21T02:01:10Z",
                    "dedupe_key": "dk_lin_after_rel",
                },
                req_id="live_lin_after_rel",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert m3_ack["ok"] is True
        assert m3_ack["collect_only"] is False
        assert m3_ack["auto_reply_allowed"] is True
        assert m3_ack["draft_allowed"] is True
        assert m3_ack["human_takeover"] is False
        await asyncio.sleep(0.15)
        assert not any("另外发票怎么开" in r[2] for r in phone.sent_records[sent_after_rel:])

        lin_send_after = (
            await c.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "send_lin_after_release",
                    "customer_ref": "stable:wxid_cust_lin",
                    "reply_text": "订单完成后可在订单详情申请电子发票。",
                },
            )
        ).json()
        assert lin_send_after["ok"] is True
        assert lin_send_after["outbound"]["status"] == "ui_displayed"

        async with db.session_factory() as session:
            lin_events = list(
                (
                    await session.execute(
                        select(WeChatCsInboundEvent).where(
                            WeChatCsInboundEvent.subscription_id == sub_id,
                            WeChatCsInboundEvent.event_type == "inbound_message",
                            WeChatCsInboundEvent.customer_name == "林女士",
                        ).order_by(WeChatCsInboundEvent.seq.asc())
                    )
                ).scalars().all()
            )
            assert [ev.content_text for ev in lin_events] == [
                "请问现在能改收货地址吗？",
                "新地址在上海市静安区",
                "好的谢谢，另外发票怎么开？",
            ]
            fwd_msgs = list(
                (
                    await session.execute(
                        select(WeChatCsOperatorMessage).where(
                            WeChatCsOperatorMessage.subscription_id == sub_id,
                            WeChatCsOperatorMessage.direction == "outbound",
                            WeChatCsOperatorMessage.handle_code == "041",
                            WeChatCsOperatorMessage.source_msg_id.like("fwd:%"),
                        )
                    )
                ).scalars().all()
            )
            assert len(fwd_msgs) == 2
    finally:
        await phone.close()
