from __future__ import annotations

import asyncio
from datetime import timedelta
import json
import os
import shutil
import socket
import subprocess
import tempfile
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
    WeChatCsEventLog,
    WeChatCsInboundEvent,
    WeChatCsOperatorMessage,
    WeChatCsRelaySession,
    utcnow,
)
from app.main import create_app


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
    ]


class _CancelSimPhone:
    def __init__(self, ws_url: str, device_id: str, token: str, *, logged_in_wechat_id: str = "wxid_cs_cancel") -> None:
        self.ws_url = ws_url
        self.device_id = device_id
        self.token = token
        self.logged_in_wechat_id = logged_in_wechat_id
        self.ws = None
        self._task: asyncio.Task[None] | None = None
        self._pending_acks: dict[str, asyncio.Future[dict[str, Any]]] = {}
        self.stage = "home"
        self.active_chat_title = ""
        self.active_verified_stable_id = ""
        self.contacts: dict[str, tuple[str, str]] = {}
        self._pending_search_query = ""
        self.chat_inputs: dict[tuple[str, str], str] = {}
        self.rpc_count = 0
        self.send_tap_count = 0
        self.sent_records: list[tuple[str, str, str]] = []
        self.send_tap_started: asyncio.Event | None = None
        self.allow_send_tap_finish: asyncio.Event | None = None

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
                "model": "SimPhoneCancel",
                "android_api": 36,
                "capabilities": _real_caps(),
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
        assert self.ws is not None
        await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "method": method, "params": params}))
        return await asyncio.wait_for(fut, timeout=15.0)

    async def push_event(
        self,
        event_type: str,
        payload: dict[str, Any],
        req_id: str,
        method: str = "event.push",
    ) -> dict[str, Any]:
        return await self._call(method, {"type": event_type, "payload": payload}, req_id=req_id)

    def _obs(self, nodes: list[dict[str, Any]]) -> dict[str, Any]:
        return {
            "pkg": "com.tencent.mm",
            "activity": ".ui.LauncherUI",
            "screen_w": 1080,
            "screen_h": 2400,
            "node_count": len(nodes),
            "active_clone_slot": "primary",
            "logged_in_wechat_id": self.logged_in_wechat_id,
            "stable_contact_id_verified": bool(self.active_verified_stable_id),
            "verified_stable_contact_id": self.active_verified_stable_id,
            "nodes": nodes,
        }

    async def _handle_rpc(self, frame: dict[str, Any]) -> None:
        assert self.ws is not None
        self.rpc_count += 1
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
                    self.send_tap_count += 1
                    if self.send_tap_started is not None:
                        self.send_tap_started.set()
                    if self.allow_send_tap_finish is not None:
                        await self.allow_send_tap_finish.wait()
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
                    await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": rid, "result": {"ok": True, "observation": self._obs(obs_nodes)}}))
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
                q = self._pending_search_query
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
async def pg_cancel_env():
    pytest.importorskip("asyncpg")
    initdb_bin, pg_ctl_bin = _resolve_pg_bin_pair()
    if not initdb_bin or not pg_ctl_bin:
        pytest.skip("PostgreSQL binaries not configured")

    tmpdir = Path(tempfile.mkdtemp(prefix="tl-pg-cancel-"))
    pgdata = tmpdir / "pgdata"
    pwfile = tmpdir / "pw.txt"
    pwfile.write_text("tl_test_pw\n", encoding="utf-8")
    pg_port = _free_port()

    subprocess.run(
        [initdb_bin, "-D", str(pgdata), "-U", "touchlink", f"--pwfile={pwfile}", "-A", "scram-sha-256", "-E", "UTF8"],
        check=True,
        capture_output=True,
    )
    subprocess.run(
        [pg_ctl_bin, "-D", str(pgdata), "-o", f"-p {pg_port} -k {tmpdir}", "-l", str(tmpdir / "pg.log"), "start"],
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
            login = await client.post("/api/v1/auth/dev-login", json={"username": "cancel_pg_ops", "role": "admin"})
            hdr = {"Authorization": f"Bearer {login.json()['access_token']}"}
            user_id = login.json()["user"]["id"]
            tenant_id = login.json()["user"]["tenant_id"]
            ws0 = (await client.get("/api/v1/services/wechat-cs", headers=hdr)).json()
            sub_id = ws0["subscription"]["id"]
            tok_old = "devtok_cancel_old_01"
            tok_new = "devtok_cancel_new_02"
            async with app.state.db.session_factory() as session:
                session.add_all(
                    [
                        Device(
                            id="dev-cnl-old-01",
                            owner_user_id=user_id,
                            tenant_id=tenant_id,
                            device_type="phone",
                            token_hash=hash_secret(tok_old),
                            model_name="OldPhone",
                            status="idle",
                            capabilities=_real_caps(),
                        ),
                        Device(
                            id="dev-cnl-new-02",
                            owner_user_id=user_id,
                            tenant_id=tenant_id,
                            device_type="phone",
                            token_hash=hash_secret(tok_new),
                            model_name="NewPhone",
                            status="idle",
                            capabilities=_real_caps(),
                        ),
                    ]
                )
                sub_row = await session.get(ServiceSubscription, sub_id)
                assert sub_row is not None
                sub_row.status = "active"
                sub_row.expires_at = utcnow() + timedelta(days=30)
                sub_row.mode = "hybrid"
                sub_row.external_reply_only = True
                sub_row.bound_device_id = "dev-cnl-old-01"
                sub_row.wechat_account_name = "撤销测试客服主号"
                sub_row.wechat_id = "wxid_cs_cancel"
                sub_row.wechat_clone_slot = "primary"
                await session.commit()

            rot = await client.post(
                f"/api/v1/services/wechat-cs/mcp-token/rotate?subscription_id={sub_id}",
                headers=hdr,
            )
            mcp_hdr = {"Authorization": f"Bearer {rot.json()['mcp_token']}"}
            yield {
                "app": app,
                "db": app.state.db,
                "client": client,
                "hdr": hdr,
                "mcp_hdr": mcp_hdr,
                "sub_id": sub_id,
                "user_id": user_id,
                "ws_url": ws_url,
                "tok_old": tok_old,
                "tok_new": tok_new,
            }
    finally:
        server.should_exit = True
        await srv_task
        settings.database_url = orig_db_url
        settings.bootstrap_demo_data = orig_boot
        settings.llm_api_key = orig_llm
        subprocess.run([pg_ctl_bin, "-D", str(pgdata), "-m", "immediate", "stop"], check=False, capture_output=True)
        shutil.rmtree(tmpdir, ignore_errors=True)


async def _bind_operator_and_verify_login(
    c: httpx.AsyncClient,
    mcp_hdr: dict[str, str],
    sub_id: str,
    phone: _CancelSimPhone,
    *,
    operator_wxid: str,
    operator_name: str = "王经理",
    dedupe_suffix: str,
) -> tuple[int, int, str]:
    phone.contacts[operator_wxid] = (operator_name, operator_wxid)
    login_ev = (
        await phone.push_event(
            "WECHAT_ACCOUNT_VERIFIED",
            {
                "wechat_id": "wxid_cs_cancel",
                "wechat_account_name": "撤销测试客服主号",
                "clone_slot": "primary",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "source_proof": "a11y_self_profile",
            },
            req_id=f"login_{dedupe_suffix}",
        )
    )["result"]
    assert login_ev["ok"] is True

    pair = (
        await c.post(
            "/api/v1/services/wechat-cs/operator-relay/pairings",
            headers=mcp_hdr,
            json={"subscription_id": sub_id, "expected_operator_display_name": operator_name},
        )
    ).json()
    p_id = pair["pairing"]["id"]
    p_code = pair["pairing_code"]

    op_ctv = (
        await phone.push_event(
            "WECHAT_CONTACT_VERIFIED",
            {
                "role": "operator",
                "clone_slot": "primary",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_cancel",
                "stable_contact_id": operator_wxid,
                "stable_contact_id_verified": True,
                "contact_display_name": operator_name,
                "pairing_code": p_code,
                "source_proof": "a11y_contact_profile",
                "capture_consent_mode": "a11y_visible",
                "dedupe_key": f"ctv_op_{dedupe_suffix}",
            },
            req_id=f"ctv_op_{dedupe_suffix}",
        )
    )["result"]
    assert op_ctv["ok"] is True

    tn = await c.post(
        "/api/v1/services/wechat-cs/operator-relay/notices",
        headers=mcp_hdr,
        json={
            "subscription_id": sub_id,
            "kind": "binding_test_notice",
            "text": f"配对通知_{dedupe_suffix}",
            "client_request_id": f"tn_{dedupe_suffix}",
        },
    )
    assert tn.status_code == 200
    assert tn.json()["delivery_status"] == "ui_displayed"
    conf = await c.post(
        f"/api/v1/services/wechat-cs/operator-relay/pairings/{p_id}/confirm",
        headers=mcp_hdr,
        json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
    )
    assert conf.status_code == 200
    cfg_body = conf.json()
    op_live_ctv = (
        await phone.push_event(
            "WECHAT_CONTACT_VERIFIED",
            {
                "role": "operator",
                "clone_slot": "primary",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_cancel",
                "stable_contact_id": operator_wxid,
                "stable_contact_id_verified": True,
                "contact_display_name": operator_name,
                "source_proof": "a11y_contact_profile",
                "capture_consent_mode": "a11y_visible",
                "dedupe_key": f"ctv_op_live_{dedupe_suffix}",
            },
            req_id=f"ctv_op_live_{dedupe_suffix}",
        )
    )["result"]
    assert op_live_ctv["ok"] is True
    return int(cfg_body["binding_version"]), int(cfg_body["relay_binding_version"]), str(op_live_ctv["contact_verification_id"])


async def _verify_customer(
    phone: _CancelSimPhone,
    *,
    name: str,
    stable_id: str,
    dedupe: str,
) -> dict[str, Any]:
    phone.contacts[stable_id] = (name, stable_id)
    res = (
        await phone.push_event(
            "WECHAT_CONTACT_VERIFIED",
            {
                "role": "customer",
                "clone_slot": "primary",
                "wechat_clone_slot": "primary",
                "android_user_id": 0,
                "is_clone": False,
                "verified_wechat_id": "wxid_cs_cancel",
                "stable_contact_id": stable_id,
                "stable_contact_id_verified": True,
                "contact_display_name": name,
                "source_proof": "a11y_contact_profile",
                "capture_consent_mode": "a11y_visible",
                "dedupe_key": dedupe,
            },
            req_id=dedupe,
        )
    )["result"]
    assert res["ok"] is True
    return res


@pytest.mark.asyncio
async def test_cancel_pending_same_name_guards_versions_notices_idempotency_and_concurrency_pg(pg_cancel_env):
    c: httpx.AsyncClient = pg_cancel_env["client"]
    hdr = pg_cancel_env["hdr"]
    mcp_hdr = pg_cancel_env["mcp_hdr"]
    sub_id = pg_cancel_env["sub_id"]
    db = pg_cancel_env["db"]

    await c.put(
        "/api/v1/services/wechat-cs/operator-relay/config",
        headers=hdr,
        json={"subscription_id": sub_id, "enabled": True, "allow_simulated_identity": False},
    )

    phone1 = _CancelSimPhone(pg_cancel_env["ws_url"], "dev-cnl-old-01", pg_cancel_env["tok_old"])
    await phone1.connect()
    try:
        bv1, rbv1, op_ctv_id_1 = await _bind_operator_and_verify_login(
            c,
            mcp_hdr,
            sub_id,
            phone1,
            operator_wxid="wxid_mgr_v1",
            dedupe_suffix="v1",
        )
        await _verify_customer(phone1, name="张伟", stable_id="wxid_zw_alpha", dedupe="ctv_zw_a_v1")
        await _verify_customer(phone1, name="张伟", stable_id="wxid_zw_beta", dedupe="ctv_zw_b_v1")
        await _verify_customer(phone1, name="李敏", stable_id="wxid_lm_solo", dedupe="ctv_lm_v1")
        await _verify_customer(phone1, name="赵六", stable_id="wxid_zl_solo", dedupe="ctv_zl_v1")

        # 1. Auth & strict schema checks (missing fields or non-stable customer_ref rejected, no defaulting)
        unauth = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/cancel-pending",
            json={
                "subscription_id": sub_id,
                "handle_code": "001",
                "client_request_id": "req_unauth",
                "customer_ref": "stable:wxid_zw_alpha",
                "expected_device_id": "dev-cnl-old-01",
                "expected_binding_version": bv1,
                "expected_relay_binding_version": rbv1,
                "expected_takeover_version": 1,
            },
        )
        assert unauth.status_code == 401

        r_a = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_zw_alpha",
                "client_request_id": "issue_zw_alpha_1",
                "pause_customer": True,
                "expected_binding_version": bv1,
                "expected_device_id": "dev-cnl-old-01",
                "expected_relay_binding_version": rbv1,
            },
        )
        assert r_a.status_code == 201, r_a.text
        ha = r_a.json()["handle"]

        r_b = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_zw_beta",
                "client_request_id": "issue_zw_beta_1",
                "pause_customer": True,
                "expected_binding_version": bv1,
                "expected_device_id": "dev-cnl-old-01",
                "expected_relay_binding_version": rbv1,
            },
        )
        assert r_b.status_code == 201, r_b.text
        hb = r_b.json()["handle"]

        # Missing required field -> 422
        missing_field = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/cancel-pending",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "handle_code": ha["handle_code"],
                "client_request_id": "issue_zw_alpha_1",
                "customer_ref": "stable:wxid_zw_alpha",
                "expected_device_id": "dev-cnl-old-01",
                "expected_binding_version": bv1,
                "expected_relay_binding_version": rbv1,
            },
        )
        assert missing_field.status_code == 422

        # Bool version rejected by StrictInt -> 422
        bool_ver = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/cancel-pending",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "handle_code": ha["handle_code"],
                "client_request_id": "issue_zw_alpha_1",
                "customer_ref": "stable:wxid_zw_alpha",
                "expected_device_id": "dev-cnl-old-01",
                "expected_binding_version": True,
                "expected_relay_binding_version": rbv1,
                "expected_takeover_version": ha["takeover_version"],
            },
        )
        assert bool_ver.status_code == 422

        # Nickname instead of stable: -> 409, no mutation
        nick_ref = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/cancel-pending",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "handle_code": ha["handle_code"],
                "client_request_id": "issue_zw_alpha_1",
                "customer_ref": "张伟",
                "expected_device_id": "dev-cnl-old-01",
                "expected_binding_version": bv1,
                "expected_relay_binding_version": rbv1,
                "expected_takeover_version": ha["takeover_version"],
            },
        )
        assert nick_ref.status_code == 409

        # Cross-wired same-name customer_ref -> 409, neither released
        cross_cust = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/cancel-pending",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "handle_code": ha["handle_code"],
                "client_request_id": "issue_zw_alpha_1",
                "customer_ref": "stable:wxid_zw_beta",
                "expected_device_id": "dev-cnl-old-01",
                "expected_binding_version": bv1,
                "expected_relay_binding_version": rbv1,
                "expected_takeover_version": ha["takeover_version"],
            },
        )
        assert cross_cust.status_code == 409

        # Stale device / binding_version / relay_binding_version / takeover_version / client_request_id -> 409
        base_cancel_a = {
            "subscription_id": sub_id,
            "handle_code": ha["handle_code"],
            "client_request_id": "issue_zw_alpha_1",
            "customer_ref": "stable:wxid_zw_alpha",
            "expected_device_id": "dev-cnl-old-01",
            "expected_binding_version": bv1,
            "expected_relay_binding_version": rbv1,
            "expected_takeover_version": ha["takeover_version"],
        }
        for bad_patch in (
            {"expected_device_id": "dev-wrong"},
            {"expected_binding_version": bv1 + 99},
            {"expected_relay_binding_version": rbv1 + 99},
            {"expected_takeover_version": ha["takeover_version"] + 99},
            {"client_request_id": "wrong_req_id"},
            {"handle_code": "999"},
        ):
            r_bad = await c.post(
                "/api/v1/services/wechat-cs/operator-relay/handles/cancel-pending",
                headers=mcp_hdr,
                json={**base_cancel_a, **bad_patch},
            )
            assert r_bad.status_code == 409, (bad_patch, r_bad.text)

        # 2. Valid cancel of alpha ONLY -> alpha released, beta stays paused, no phone RPC triggered
        rpc_before = phone1.rpc_count
        cancel_a = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/cancel-pending",
            headers=mcp_hdr,
            json=base_cancel_a,
        )
        assert cancel_a.status_code == 200, cancel_a.text
        cb = cancel_a.json()
        assert cb["ok"] is True
        assert cb["cancelled"] is True
        assert cb["already_cancelled"] is False
        assert cb["handle"]["status"] == "cancelled_pending"
        assert phone1.rpc_count == rpc_before

        async with db.session_factory() as session:
            ca = await session.get(WeChatCsCustomer, ha["customer_id"])
            cbeta = await session.get(WeChatCsCustomer, hb["customer_id"])
            assert ca is not None and cbeta is not None
            assert ca.human_takeover is False
            assert int(ca.takeover_version or 0) == int(ha["takeover_version"]) + 1
            assert cbeta.human_takeover is True
            assert int(cbeta.takeover_version or 0) == int(hb["takeover_version"])
            evs = list(
                (
                    await session.execute(
                        select(WeChatCsInboundEvent).where(
                            WeChatCsInboundEvent.subscription_id == sub_id,
                            WeChatCsInboundEvent.customer_id == ca.id,
                        ).order_by(WeChatCsInboundEvent.seq.asc())
                    )
                ).scalars().all()
            )
            assert any(
                e.event_type == "takeover_changed"
                and (e.meta_json or {}).get("human_takeover") is False
                and (e.meta_json or {}).get("cancelled_pending_handle") is True
                and (e.meta_json or {}).get("relay_handle_code") == ha["handle_code"]
                for e in evs
            )
            assert any(
                e.event_type == "operator_relay_status"
                and (e.meta_json or {}).get("action") == "cancel_pending"
                and (e.meta_json or {}).get("handle_code") == ha["handle_code"]
                for e in evs
            )
            logs_before_retry = len(
                (
                    await session.execute(
                        select(WeChatCsEventLog).where(
                            WeChatCsEventLog.subscription_id == sub_id,
                            WeChatCsEventLog.customer_name == ca.customer_name,
                        )
                    )
                ).scalars().all()
            )
            evs_count_before_retry = len(evs)

        # 3. Safe idempotent retry -> already_cancelled=True, zero duplicate events/logs
        retry_a = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/cancel-pending",
            headers=mcp_hdr,
            json=base_cancel_a,
        )
        assert retry_a.status_code == 200, retry_a.text
        rb = retry_a.json()
        assert rb == {
            **rb,
            "ok": True,
            "cancelled": False,
            "already_cancelled": True,
        }
        async with db.session_factory() as session:
            ca = await session.get(WeChatCsCustomer, ha["customer_id"])
            assert ca is not None and ca.human_takeover is False
            assert int(ca.takeover_version or 0) == int(ha["takeover_version"]) + 1
            evs_after = len(
                (
                    await session.execute(
                        select(WeChatCsInboundEvent).where(
                            WeChatCsInboundEvent.subscription_id == sub_id,
                            WeChatCsInboundEvent.customer_id == ca.id,
                        )
                    )
                ).scalars().all()
            )
            logs_after = len(
                (
                    await session.execute(
                        select(WeChatCsEventLog).where(
                            WeChatCsEventLog.subscription_id == sub_id,
                            WeChatCsEventLog.customer_name == ca.customer_name,
                        )
                    )
                ).scalars().all()
            )
            assert evs_after == evs_count_before_retry
            assert logs_after == logs_before_retry

        # 3b. After valid cancel, alpha can send outbound normally while same-name beta remains blocked in takeover
        send_alpha_ok = await c.post(
            "/api/v1/services/wechat-cs/channel/messages/send",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "client_request_id": "send_after_cancel_alpha_1",
                "customer_ref": "stable:wxid_zw_alpha",
                "reply_text": "您好，已为您恢复自动接待。",
                "expected_binding_version": bv1,
                "expected_takeover_version": int(ha["takeover_version"]) + 1,
            },
        )
        assert send_alpha_ok.status_code == 200, send_alpha_ok.text
        assert send_alpha_ok.json()["ok"] is True

        send_beta_blocked = await c.post(
            "/api/v1/services/wechat-cs/channel/messages/send",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "client_request_id": "send_after_cancel_beta_1",
                "customer_ref": "stable:wxid_zw_beta",
                "reply_text": "不应发给同名暂停中的beta",
                "expected_binding_version": bv1,
            },
        )
        assert send_beta_blocked.status_code == 200
        assert send_beta_blocked.json()["ok"] is False
        assert send_beta_blocked.json()["error_code"] == "HUMAN_TAKEOVER"

        # 4. Cancelled handle code cannot be re-issued via client_request_id, notified, or taken over
        reissue_cancelled = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_zw_alpha",
                "client_request_id": "issue_zw_alpha_1",
                "pause_customer": True,
            },
        )
        assert reissue_cancelled.status_code == 409

        notice_after_cancel = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/notices",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "kind": "handoff_notice",
                "handle_code": ha["handle_code"],
                "text": "已撤销短号不应提醒",
                "client_request_id": "notice_cancelled_a_1",
                "deliver_to_device": False,
            },
        )
        assert notice_after_cancel.status_code == 409

        op_tk_cancelled = (
            await phone1.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": bv1,
                    "verified_wechat_id": "wxid_cs_cancel",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_mgr_v1",
                    "role": "operator",
                    "observed_header_title": "王经理",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "op_tk_cancelled_a",
                    "content_text": f"接管 {ha['handle_code']}",
                    "occurred_at": "2026-12-21T03:00:00Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "op_tk_cancelled_a",
                    "contact_verification_id": op_ctv_id_1,
                },
                req_id="op_tk_cancelled_a",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert op_tk_cancelled["ok"] is False
        assert op_tk_cancelled["error_code"] == "STALE_HANDLE"

        # 5. Non-pausing issue cannot cancel existing manual takeover; pause_customer=True over existing takeover cannot cancel it either
        r_false_idle = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_lm_solo",
                "client_request_id": "issue_lm_false_idle",
                "pause_customer": False,
            },
        )
        assert r_false_idle.status_code == 201
        h_false_idle = r_false_idle.json()["handle"]
        cancel_false_idle = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/cancel-pending",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "handle_code": h_false_idle["handle_code"],
                "client_request_id": "issue_lm_false_idle",
                "customer_ref": "stable:wxid_lm_solo",
                "expected_device_id": "dev-cnl-old-01",
                "expected_binding_version": bv1,
                "expected_relay_binding_version": rbv1,
                "expected_takeover_version": h_false_idle["takeover_version"],
            },
        )
        assert cancel_false_idle.status_code == 409

        # Manually put 李敏 into human takeover, then issue(pause_customer=False) AND issue(pause_customer=True) -> neither can be cancelled via cancel-pending
        manual_tk = await c.post(
            "/api/v1/services/wechat-cs/channel/customers/stable:wxid_lm_solo/takeover",
            headers=mcp_hdr,
            json={"subscription_id": sub_id, "reason": "控制台正式人工接管"},
        )
        assert manual_tk.status_code == 200
        r_false_on_tk = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_lm_solo",
                "client_request_id": "issue_lm_false_on_tk",
                "pause_customer": False,
            },
        )
        assert r_false_on_tk.status_code == 201
        h_false_on_tk = r_false_on_tk.json()["handle"]
        cancel_false_on_tk = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/cancel-pending",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "handle_code": h_false_on_tk["handle_code"],
                "client_request_id": "issue_lm_false_on_tk",
                "customer_ref": "stable:wxid_lm_solo",
                "expected_device_id": "dev-cnl-old-01",
                "expected_binding_version": bv1,
                "expected_relay_binding_version": rbv1,
                "expected_takeover_version": h_false_on_tk["takeover_version"],
            },
        )
        assert cancel_false_on_tk.status_code == 409

        r_true_on_tk = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_lm_solo",
                "client_request_id": "issue_lm_true_on_tk",
                "pause_customer": True,
            },
        )
        assert r_true_on_tk.status_code == 201
        h_true_on_tk = r_true_on_tk.json()["handle"]
        cancel_true_on_tk = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/cancel-pending",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "handle_code": h_true_on_tk["handle_code"],
                "client_request_id": "issue_lm_true_on_tk",
                "customer_ref": "stable:wxid_lm_solo",
                "expected_device_id": "dev-cnl-old-01",
                "expected_binding_version": bv1,
                "expected_relay_binding_version": rbv1,
                "expected_takeover_version": h_true_on_tk["takeover_version"],
            },
        )
        assert cancel_true_on_tk.status_code == 409
        async with db.session_factory() as session:
            lm = await session.get(WeChatCsCustomer, h_true_on_tk["customer_id"])
            assert lm is not None and lm.human_takeover is True

        # 6. Notice already sent OR operator already accepted -> conservative 409, no release
        r_zl_notice = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_zl_solo",
                "client_request_id": "issue_zl_notice_1",
                "pause_customer": True,
            },
        )
        assert r_zl_notice.status_code == 201
        h_zl_n = r_zl_notice.json()["handle"]
        notice_ok = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/notices",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "kind": "handoff_notice",
                "handle_code": h_zl_n["handle_code"],
                "text": "请经理注意接管",
                "client_request_id": "notice_zl_1",
                "deliver_to_device": False,
            },
        )
        assert notice_ok.status_code == 200
        cancel_after_notice = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/cancel-pending",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "handle_code": h_zl_n["handle_code"],
                "client_request_id": "issue_zl_notice_1",
                "customer_ref": "stable:wxid_zl_solo",
                "expected_device_id": "dev-cnl-old-01",
                "expected_binding_version": bv1,
                "expected_relay_binding_version": rbv1,
                "expected_takeover_version": h_zl_n["takeover_version"],
            },
        )
        assert cancel_after_notice.status_code == 409
        assert "NOTICE_ALREADY_SENT" in cancel_after_notice.text

        # Test operator formal takeover ("接管") on beta -> cancel-pending returns 409
        tk_beta = (
            await phone1.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": bv1,
                    "verified_wechat_id": "wxid_cs_cancel",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_mgr_v1",
                    "role": "operator",
                    "observed_header_title": "王经理",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "op_tk_beta_1",
                    "content_text": f"接管 {hb['handle_code']}",
                    "occurred_at": "2026-12-21T03:02:00Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "op_tk_beta_1",
                    "contact_verification_id": op_ctv_id_1,
                },
                req_id="op_tk_beta_1",
                method="event.pushEventWithAck",
            )
        )["result"]
        assert tk_beta["ok"] is True
        cancel_accepted_beta = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/cancel-pending",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "handle_code": hb["handle_code"],
                "client_request_id": "issue_zw_beta_1",
                "customer_ref": "stable:wxid_zw_beta",
                "expected_device_id": "dev-cnl-old-01",
                "expected_binding_version": bv1,
                "expected_relay_binding_version": rbv1,
                "expected_takeover_version": hb["takeover_version"],
            },
        )
        assert cancel_accepted_beta.status_code == 409

        # 7. Concurrent identical retries on a fresh pending handle -> 1 cancelled=True, 4 already_cancelled=True
        r_a2 = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_zw_alpha",
                "client_request_id": "issue_zw_alpha_2",
                "pause_customer": True,
            },
        )
        assert r_a2.status_code == 201
        ha2 = r_a2.json()["handle"]
        assert ha2["handle_code"] != ha["handle_code"]
        payload_a2 = {
            "subscription_id": sub_id,
            "handle_code": ha2["handle_code"],
            "client_request_id": "issue_zw_alpha_2",
            "customer_ref": "stable:wxid_zw_alpha",
            "expected_device_id": "dev-cnl-old-01",
            "expected_binding_version": bv1,
            "expected_relay_binding_version": rbv1,
            "expected_takeover_version": ha2["takeover_version"],
        }
        conc_cancels = await asyncio.gather(
            *[
                c.post(
                    "/api/v1/services/wechat-cs/operator-relay/handles/cancel-pending",
                    headers=mcp_hdr,
                    json=payload_a2,
                )
                for _ in range(5)
            ]
        )
        assert all(r.status_code == 200 for r in conc_cancels)
        assert sum(1 for r in conc_cancels if r.json()["cancelled"] is True) == 1
        assert sum(1 for r in conc_cancels if r.json()["already_cancelled"] is True) == 4

        # After concurrent cancel, subsequent re-takeover invalidates retry idempotency (409)
        # Issue round 3 on alpha and race cancel-pending vs operator "接管"
        r_a3 = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_zw_alpha",
                "client_request_id": "issue_zw_alpha_3",
                "pause_customer": True,
            },
        )
        assert r_a3.status_code == 201
        ha3 = r_a3.json()["handle"]
        res_race_cancel, res_race_tk = await asyncio.gather(
            c.post(
                "/api/v1/services/wechat-cs/operator-relay/handles/cancel-pending",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "handle_code": ha3["handle_code"],
                    "client_request_id": "issue_zw_alpha_3",
                    "customer_ref": "stable:wxid_zw_alpha",
                    "expected_device_id": "dev-cnl-old-01",
                    "expected_binding_version": bv1,
                    "expected_relay_binding_version": rbv1,
                    "expected_takeover_version": ha3["takeover_version"],
                },
            ),
            phone1.push_event(
                "WECHAT_CHAT_LIVE",
                {
                    "subscription_id": sub_id,
                    "binding_version": bv1,
                    "verified_wechat_id": "wxid_cs_cancel",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "stable_contact_id_verified": True,
                    "identity_confidence": "verified_device",
                    "stable_contact_id": "wxid_mgr_v1",
                    "role": "operator",
                    "observed_header_title": "王经理",
                    "source_proof": "a11y_verified_live_chat",
                    "source_msg_id": "op_tk_race_3",
                    "content_text": f"接管 {ha3['handle_code']}",
                    "occurred_at": "2026-12-21T03:04:00Z",
                    "direction": "inbound",
                    "is_group": False,
                    "dedupe_key": "op_tk_race_3",
                    "contact_verification_id": op_ctv_id_1,
                },
                req_id="op_tk_race_3",
                method="event.pushEventWithAck",
            ),
        )
        race_tk_res = res_race_tk["result"]
        async with db.session_factory() as session:
            ca = await session.get(WeChatCsCustomer, ha["customer_id"])
            h3_row = await session.get(WeChatCsRelaySession, ha3["id"])
            assert ca is not None and h3_row is not None
            if res_race_cancel.status_code == 200:
                assert race_tk_res["ok"] is False
                assert ca.human_takeover is False
                assert h3_row.status == "cancelled_pending"
            else:
                assert res_race_cancel.status_code == 409
                assert race_tk_res["ok"] is True
                assert ca.human_takeover is True
                assert h3_row.status == "active_takeover"

        # 8. Multiple pending handles / newer round blocks older round cancel, and rebind blocks cancel
        if h3_row.status == "active_takeover":
            await c.post(
                "/api/v1/services/wechat-cs/channel/customers/stable:wxid_zw_alpha/release",
                headers=mcp_hdr,
                json={"subscription_id": sub_id},
            )
        r_m1 = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_zw_alpha",
                "client_request_id": "issue_multi_1",
                "pause_customer": True,
            },
        )
        assert r_m1.status_code == 201
        hm1 = r_m1.json()["handle"]
        r_m2 = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_zw_alpha",
                "client_request_id": "issue_multi_2",
                "pause_customer": False,
            },
        )
        assert r_m2.status_code == 201
        cancel_older_of_two = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/cancel-pending",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "handle_code": hm1["handle_code"],
                "client_request_id": "issue_multi_1",
                "customer_ref": "stable:wxid_zw_alpha",
                "expected_device_id": "dev-cnl-old-01",
                "expected_binding_version": bv1,
                "expected_relay_binding_version": rbv1,
                "expected_takeover_version": hm1["takeover_version"],
            },
        )
        assert cancel_older_of_two.status_code == 409
        assert "NEWER_PENDING_HANDLE_EXISTS" in cancel_older_of_two.text

        # 8b. Concurrent cancel-pending vs manual console customer takeover update (PUT /customers/{id})
        await c.post(
            "/api/v1/services/wechat-cs/channel/customers/stable:wxid_zw_alpha/release",
            headers=mcp_hdr,
            json={"subscription_id": sub_id},
        )
        r_m3 = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_zw_alpha",
                "client_request_id": "issue_manual_race_1",
                "pause_customer": True,
            },
        )
        assert r_m3.status_code == 201
        hm3 = r_m3.json()["handle"]
        r_race_cnl, r_race_put = await asyncio.gather(
            c.post(
                "/api/v1/services/wechat-cs/operator-relay/handles/cancel-pending",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "handle_code": hm3["handle_code"],
                    "client_request_id": "issue_manual_race_1",
                    "customer_ref": "stable:wxid_zw_alpha",
                    "expected_device_id": "dev-cnl-old-01",
                    "expected_binding_version": bv1,
                    "expected_relay_binding_version": rbv1,
                    "expected_takeover_version": hm3["takeover_version"],
                },
            ),
            c.put(
                f"/api/v1/services/wechat-cs/customers/{hm3['customer_id']}",
                headers=hdr,
                json={"human_takeover": True, "takeover_reason": "控制台人工确认接管"},
            ),
        )
        assert r_race_put.status_code == 200
        async with db.session_factory() as session:
            ca = await session.get(WeChatCsCustomer, hm3["customer_id"])
            assert ca is not None
            assert ca.human_takeover is True
            # Retrying cancel-pending after manual update MUST fail with 409 (zero side effects)
            post_put_cancel = await c.post(
                "/api/v1/services/wechat-cs/operator-relay/handles/cancel-pending",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "handle_code": hm3["handle_code"],
                    "client_request_id": "issue_manual_race_1",
                    "customer_ref": "stable:wxid_zw_alpha",
                    "expected_device_id": "dev-cnl-old-01",
                    "expected_binding_version": bv1,
                    "expected_relay_binding_version": rbv1,
                    "expected_takeover_version": hm3["takeover_version"],
                },
            )
            assert post_put_cancel.status_code == 409
    finally:
        await phone1.close()

    # 9. Device rebind invalidates old pending handles and blocks stale cancel-pending
    await c.put(
        "/api/v1/services/wechat-cs/config",
        headers=hdr,
        json={"subscription_id": sub_id, "bound_device_id": "dev-cnl-new-02"},
    )
    cancel_rebound = await c.post(
        "/api/v1/services/wechat-cs/operator-relay/handles/cancel-pending",
        headers=mcp_hdr,
        json={
            "subscription_id": sub_id,
            "handle_code": hm1["handle_code"],
            "client_request_id": "issue_multi_1",
            "customer_ref": "stable:wxid_zw_alpha",
            "expected_device_id": "dev-cnl-old-01",
            "expected_binding_version": bv1,
            "expected_relay_binding_version": rbv1,
            "expected_takeover_version": hm1["takeover_version"],
        },
    )
    assert cancel_rebound.status_code == 409


@pytest.mark.asyncio
async def test_inflight_notice_reservation_blocks_cancel_and_padded_handle_pg(pg_cancel_env):
    from app.services.wechat_operator_relay import _locked_subscription_session

    c: httpx.AsyncClient = pg_cancel_env["client"]
    hdr = pg_cancel_env["hdr"]
    mcp_hdr = pg_cancel_env["mcp_hdr"]
    sub_id = pg_cancel_env["sub_id"]
    db = pg_cancel_env["db"]

    await c.put(
        "/api/v1/services/wechat-cs/operator-relay/config",
        headers=hdr,
        json={"subscription_id": sub_id, "enabled": True, "allow_simulated_identity": False},
    )

    phone = _CancelSimPhone(pg_cancel_env["ws_url"], "dev-cnl-old-01", pg_cancel_env["tok_old"])
    await phone.connect()
    try:
        bv, rbv, _ = await _bind_operator_and_verify_login(
            c,
            mcp_hdr,
            sub_id,
            phone,
            operator_wxid="wxid_mgr_reserve",
            dedupe_suffix="reserve_v1",
        )
        await _verify_customer(phone, name="王五", stable_id="wxid_ww_reserve", dedupe="ctv_ww_reserve")
        await _verify_customer(phone, name="周七", stable_id="wxid_zq_reserve", dedupe="ctv_zq_reserve")
        await _verify_customer(phone, name="孙八", stable_id="wxid_sb_reserve", dedupe="ctv_sb_reserve")
        await _verify_customer(phone, name="钱九", stable_id="wxid_qj_reserve", dedupe="ctv_qj_reserve")
        await _verify_customer(phone, name="吴十", stable_id="wxid_ws_reserve", dedupe="ctv_ws_reserve")

        # 1. In-flight notice send RPC hung -> DB already holds single pending_delivery row, cancel-pending gets 409
        issue_r1 = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_ww_reserve",
                "client_request_id": "issue_ww_reserve_1",
                "pause_customer": True,
                "expected_binding_version": bv,
                "expected_device_id": "dev-cnl-old-01",
                "expected_relay_binding_version": rbv,
            },
        )
        assert issue_r1.status_code == 201, issue_r1.text
        h1 = issue_r1.json()["handle"]
        hc1 = h1["handle_code"]

        phone.send_tap_count = 0
        phone.sent_records.clear()
        phone.send_tap_started = asyncio.Event()
        phone.allow_send_tap_finish = asyncio.Event()

        notice_task = asyncio.create_task(
            c.post(
                "/api/v1/services/wechat-cs/operator-relay/notices",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "kind": "handoff_notice",
                    "handle_code": hc1,
                    "text": f"客户王五待接管 {hc1}",
                    "client_request_id": "notice_inflight_1",
                    "deliver_to_device": True,
                },
            )
        )
        await asyncio.wait_for(phone.send_tap_started.wait(), timeout=15.0)

        # Verify reserved pending_delivery row exists while send RPC is hung
        async with db.session_factory() as session:
            inflight_rows = (
                await session.execute(
                    select(WeChatCsOperatorMessage).where(
                        WeChatCsOperatorMessage.subscription_id == sub_id,
                        WeChatCsOperatorMessage.direction == "outbound",
                        WeChatCsOperatorMessage.source_msg_id == "notice_inflight_1",
                    )
                )
            ).scalars().all()
            assert len(inflight_rows) == 1
            reserved_id = inflight_rows[0].id
            assert inflight_rows[0].handle_code == hc1
            assert inflight_rows[0].delivery_status == "pending_delivery"

        # Cancel-pending during hung RPC MUST return 409 and leave customer paused
        cancel_during_hang = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/cancel-pending",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "handle_code": hc1,
                "client_request_id": "issue_ww_reserve_1",
                "customer_ref": "stable:wxid_ww_reserve",
                "expected_device_id": "dev-cnl-old-01",
                "expected_binding_version": bv,
                "expected_relay_binding_version": rbv,
                "expected_takeover_version": h1["takeover_version"],
            },
        )
        assert cancel_during_hang.status_code == 409, cancel_during_hang.text
        assert "NOTICE_ALREADY_SENT" in cancel_during_hang.text
        async with db.session_factory() as session:
            cust1 = await session.get(WeChatCsCustomer, h1["customer_id"])
            sess1 = await session.get(WeChatCsRelaySession, h1["id"])
            assert cust1 is not None and cust1.human_takeover is True
            assert sess1 is not None and sess1.status == "pending_takeover"

        # Release hung RPC -> notice completes cleanly, updates same unique row to ui_displayed
        phone.allow_send_tap_finish.set()
        notice_resp = await notice_task
        assert notice_resp.status_code == 200, notice_resp.text
        n_body = notice_resp.json()
        assert n_body["ok"] is True
        assert n_body["id"] == reserved_id
        assert n_body["delivery_status"] == "ui_displayed"
        assert n_body["handle_code"] == hc1
        assert phone.send_tap_count == 1
        assert len(phone.sent_records) == 1

        async with db.session_factory() as session:
            final_rows = (
                await session.execute(
                    select(WeChatCsOperatorMessage).where(
                        WeChatCsOperatorMessage.subscription_id == sub_id,
                        WeChatCsOperatorMessage.direction == "outbound",
                        WeChatCsOperatorMessage.source_msg_id == "notice_inflight_1",
                    )
                )
            ).scalars().all()
            assert len(final_rows) == 1
            assert final_rows[0].id == reserved_id
            assert final_rows[0].delivery_status == "ui_displayed"

        # Idempotent retry does not trigger another device send
        rpc_before_replay = phone.rpc_count
        replay_resp = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/notices",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "kind": "handoff_notice",
                "handle_code": hc1,
                "text": f"客户王五待接管 {hc1}",
                "client_request_id": "notice_inflight_1",
                "deliver_to_device": True,
            },
        )
        assert replay_resp.status_code == 200
        assert replay_resp.json()["idempotent_replay"] is True
        assert replay_resp.json()["delivery_status"] == "ui_displayed"
        assert phone.rpc_count == rpc_before_replay

        # 2. Existing pending_delivery row in DB (e.g. after server restart) prevents duplicate dispatch on retry
        async with db.session_factory() as session:
            pending_row = WeChatCsOperatorMessage(
                subscription_id=sub_id,
                user_id=pg_cancel_env["user_id"],
                direction="outbound",
                operator_id="",
                handle_code=hc1,
                source_msg_id="notice_pending_restart_1",
                message_digest="digest_restart",
                content_text="重启恢复幂等",
                delivery_status="pending_delivery",
                meta_json={"error_code": "", "deliver_to_device": True},
            )
            session.add(pending_row)
            await session.commit()

        rpc_before_pending_retry = phone.rpc_count
        pending_retry = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/notices",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "kind": "handoff_notice",
                "handle_code": hc1,
                "text": "重启恢复幂等",
                "client_request_id": "notice_pending_restart_1",
                "deliver_to_device": True,
            },
        )
        assert pending_retry.status_code == 200
        assert pending_retry.json()["idempotent_replay"] is True
        assert pending_retry.json()["delivery_status"] == "pending_delivery"
        assert phone.rpc_count == rpc_before_pending_retry

        # 3. Cancellation winning lock BEFORE notices -> notices blocked with 409, zero RPCs, zero rows
        phone.send_tap_started = None
        phone.allow_send_tap_finish = None
        issue_r2 = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_zq_reserve",
                "client_request_id": "issue_zq_reserve_2",
                "pause_customer": True,
                "expected_binding_version": bv,
                "expected_device_id": "dev-cnl-old-01",
                "expected_relay_binding_version": rbv,
            },
        )
        assert issue_r2.status_code == 201
        h2 = issue_r2.json()["handle"]
        hc2 = h2["handle_code"]
        rpc_before_cancel_win = phone.rpc_count

        lock_entered = asyncio.Event()
        release_lock = asyncio.Event()

        async def _hold_sub_lock():
            async with _locked_subscription_session(db, sub_id) as (session, _sub):
                lock_entered.set()
                await release_lock.wait()

        holder_task = asyncio.create_task(_hold_sub_lock())
        await asyncio.wait_for(lock_entered.wait(), timeout=5.0)
        waiting_notice = asyncio.create_task(
            c.post(
                "/api/v1/services/wechat-cs/operator-relay/notices",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "kind": "handoff_notice",
                    "handle_code": hc2,
                    "text": f"应被撤销拦截 {hc2}",
                    "client_request_id": "notice_blocked_by_cancel_1",
                    "deliver_to_device": True,
                },
            )
        )
        await asyncio.sleep(0.2)
        cancel_first = asyncio.create_task(
            c.post(
                "/api/v1/services/wechat-cs/operator-relay/handles/cancel-pending",
                headers=mcp_hdr,
                json={
                    "subscription_id": sub_id,
                    "handle_code": hc2,
                    "client_request_id": "issue_zq_reserve_2",
                    "customer_ref": "stable:wxid_zq_reserve",
                    "expected_device_id": "dev-cnl-old-01",
                    "expected_binding_version": bv,
                    "expected_relay_binding_version": rbv,
                    "expected_takeover_version": h2["takeover_version"],
                },
            )
        )
        await asyncio.sleep(0.1)
        release_lock.set()
        await holder_task
        res_cnl, res_ntc = await asyncio.gather(cancel_first, waiting_notice)
        if res_cnl.status_code == 200:
            assert res_ntc.status_code == 409
            assert "HANDLE_CANCELLED_PENDING" in res_ntc.text
            assert phone.rpc_count == rpc_before_cancel_win
            async with db.session_factory() as session:
                blocked_rows = (
                    await session.execute(
                        select(WeChatCsOperatorMessage).where(
                            WeChatCsOperatorMessage.subscription_id == sub_id,
                            WeChatCsOperatorMessage.source_msg_id == "notice_blocked_by_cancel_1",
                        )
                    )
                ).scalars().all()
                assert blocked_rows == []
        else:
            assert res_cnl.status_code == 409
            assert res_ntc.status_code == 200

        # Deterministic post-cancel /notices check -> always 409, zero RPCs, zero rows
        issue_r3 = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_sb_reserve",
                "client_request_id": "issue_sb_reserve_3",
                "pause_customer": True,
                "expected_binding_version": bv,
                "expected_device_id": "dev-cnl-old-01",
                "expected_relay_binding_version": rbv,
            },
        )
        assert issue_r3.status_code == 201
        h3 = issue_r3.json()["handle"]
        hc3 = h3["handle_code"]
        c3 = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/cancel-pending",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "handle_code": hc3,
                "client_request_id": "issue_sb_reserve_3",
                "customer_ref": "stable:wxid_sb_reserve",
                "expected_device_id": "dev-cnl-old-01",
                "expected_binding_version": bv,
                "expected_relay_binding_version": rbv,
                "expected_takeover_version": h3["takeover_version"],
            },
        )
        assert c3.status_code == 200
        rpc_before_det = phone.rpc_count
        n3 = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/notices",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "kind": "handoff_notice",
                "handle_code": f"  {hc3}  ",
                "text": "已撤销不得送出",
                "client_request_id": "notice_after_cancel_det_3",
                "deliver_to_device": True,
            },
        )
        assert n3.status_code == 409
        assert "HANDLE_CANCELLED_PENDING" in n3.text
        assert phone.rpc_count == rpc_before_det
        async with db.session_factory() as session:
            det_rows = (
                await session.execute(
                    select(WeChatCsOperatorMessage).where(
                        WeChatCsOperatorMessage.subscription_id == sub_id,
                        WeChatCsOperatorMessage.source_msg_id == "notice_after_cancel_det_3",
                    )
                )
            ).scalars().all()
            assert det_rows == []

        # 4. Padded handle_code normalized on /notices + legacy padded DB row matched by cancel-pending
        issue_r4 = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_qj_reserve",
                "client_request_id": "issue_qj_pad_4",
                "pause_customer": True,
                "expected_binding_version": bv,
                "expected_device_id": "dev-cnl-old-01",
                "expected_relay_binding_version": rbv,
            },
        )
        assert issue_r4.status_code == 201
        h4 = issue_r4.json()["handle"]
        hc4 = h4["handle_code"]
        n4 = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/notices",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "kind": "handoff_notice",
                "handle_code": f"  {hc4}  ",
                "text": f"带空格短号测试 {hc4}",
                "client_request_id": "notice_padded_hc4",
                "deliver_to_device": True,
            },
        )
        assert n4.status_code == 200
        assert n4.json()["handle_code"] == hc4
        async with db.session_factory() as session:
            r4_db = (
                await session.execute(
                    select(WeChatCsOperatorMessage).where(
                        WeChatCsOperatorMessage.subscription_id == sub_id,
                        WeChatCsOperatorMessage.source_msg_id == "notice_padded_hc4",
                    )
                )
            ).scalar_one()
            assert r4_db.handle_code == hc4
        c4 = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/cancel-pending",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "handle_code": hc4,
                "client_request_id": "issue_qj_pad_4",
                "customer_ref": "stable:wxid_qj_reserve",
                "expected_device_id": "dev-cnl-old-01",
                "expected_binding_version": bv,
                "expected_relay_binding_version": rbv,
                "expected_takeover_version": h4["takeover_version"],
            },
        )
        assert c4.status_code == 409
        assert "NOTICE_ALREADY_SENT" in c4.text

        # Legacy whitespace-padded WeChatCsOperatorMessage in DB also blocks cancel-pending
        issue_r5 = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/issue",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "customer_ref": "stable:wxid_ws_reserve",
                "client_request_id": "issue_ws_legacy_pad_5",
                "pause_customer": True,
                "expected_binding_version": bv,
                "expected_device_id": "dev-cnl-old-01",
                "expected_relay_binding_version": rbv,
            },
        )
        assert issue_r5.status_code == 201
        h5 = issue_r5.json()["handle"]
        hc5 = h5["handle_code"]
        async with db.session_factory() as session:
            session.add(
                WeChatCsOperatorMessage(
                    subscription_id=sub_id,
                    user_id=pg_cancel_env["user_id"],
                    direction="outbound",
                    operator_id="",
                    handle_code=f"  {hc5}  ",
                    source_msg_id="legacy_padded_msg_5",
                    message_digest="digest_legacy_5",
                    content_text="旧版带空格通知",
                    delivery_status="ui_displayed",
                    meta_json={"error_code": "", "deliver_to_device": True},
                )
            )
            await session.commit()
        c5 = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/handles/cancel-pending",
            headers=mcp_hdr,
            json={
                "subscription_id": sub_id,
                "handle_code": hc5,
                "client_request_id": "issue_ws_legacy_pad_5",
                "customer_ref": "stable:wxid_ws_reserve",
                "expected_device_id": "dev-cnl-old-01",
                "expected_binding_version": bv,
                "expected_relay_binding_version": rbv,
                "expected_takeover_version": h5["takeover_version"],
            },
        )
        assert c5.status_code == 409
        assert "NOTICE_ALREADY_SENT" in c5.text
    finally:
        await phone.close()
