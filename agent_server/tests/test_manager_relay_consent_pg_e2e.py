from __future__ import annotations

import asyncio
from datetime import timedelta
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
from app.db.models import Device, ServiceSubscription, WeChatCsOperatorPairing, WeChatCsRelaySession, utcnow
from app.main import create_app
from app.services.wechat_operator_relay import issue_relay_handle, send_operator_receipt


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


class _PgConsentSimPhone:
    def __init__(self, ws_url: str, device_id: str, token: str, capabilities: list[str]) -> None:
        self.ws_url = ws_url
        self.device_id = device_id
        self.token = token
        self.capabilities = capabilities
        self.ws = None
        self._task: asyncio.Task[None] | None = None
        self._pending_acks: dict[str, asyncio.Future[dict[str, Any]]] = {}
        self.stage = "home"
        self.logged_in_wechat_id = "wxid_cs_mgr"
        self.active_clone_slot = "primary"
        self.active_chat_title = ""
        self.active_verified_stable_id = ""
        self.contacts: dict[str, tuple[str, str]] = {}
        self.last_typed = ""
        self.chat_inputs: dict[tuple[str, str], str] = {}
        self.sent_records: list[tuple[str, str, str]] = []
        self.fail_next_send_tap = False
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

    async def _call(self, method: str, params: dict[str, Any]) -> dict[str, Any]:
        req_id = f"req_{len(self._pending_acks) + 1}_{method}"
        fut: asyncio.Future[dict[str, Any]] = asyncio.get_running_loop().create_future()
        self._pending_acks[req_id] = fut
        await self.ws.send(json.dumps({"jsonrpc": "2.0", "id": req_id, "method": method, "params": params}))
        return await asyncio.wait_for(fut, timeout=5.0)

    async def push_event(self, event_type: str, payload: dict[str, Any], *, req_id: str, method: str = "event.push") -> dict[str, Any]:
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
        return await asyncio.wait_for(fut, timeout=5.0)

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
                elif self.stage == "chat" and x >= 750 and y >= 850:
                    if self.fail_next_send_tap:
                        self.fail_next_send_tap = False
                        await self.ws.send(
                            json.dumps(
                                {
                                    "jsonrpc": "2.0",
                                    "id": rid,
                                    "result": {"ok": False, "error_code": "SIMULATED_TAP_FAILURE"},
                                }
                            )
                        )
                        return
                    chat_key = (self.active_chat_title, self.active_verified_stable_id)
                    sent_text = self.chat_inputs.pop(chat_key, "") or self.last_typed
                    self.sent_records.append((self.active_chat_title, self.active_verified_stable_id, sent_text))
                    obs = self._obs(
                        [
                            {"cls": "android.widget.TextView", "text": "返回", "desc": "返回", "bounds": [20, 40, 120, 110]},
                            {"cls": "android.widget.TextView", "text": self.active_chat_title, "bounds": [300, 40, 700, 110]},
                            {"cls": "android.widget.TextView", "text": sent_text, "bounds": [400, 600, 950, 700]},
                            {"cls": "android.widget.EditText", "text": "", "hint": "输入消息", "bounds": [120, 880, 760, 960]},
                            {"cls": "android.widget.Button", "text": "发送", "bounds": [800, 880, 960, 960]},
                        ]
                    )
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
        rpc_tasks: set[asyncio.Task[None]] = set()
        try:
            async for raw in self.ws:
                frame = json.loads(raw)
                fid = frame.get("id")
                method = frame.get("method")
                if fid and fid in self._pending_acks and method is None:
                    fut = self._pending_acks.pop(fid)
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
async def pg_mgr_env():
    pytest.importorskip("asyncpg")
    initdb_bin, pg_ctl_bin = _resolve_pg_bin_pair()
    if not initdb_bin or not pg_ctl_bin:
        pytest.skip("PostgreSQL binaries not configured")

    tmpdir = Path(tempfile.mkdtemp(prefix="tl-pg-mgr-"))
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
            login = await client.post("/api/v1/auth/dev-login", json={"username": "mgr_pg_owner", "role": "admin"})
            hdr = {"Authorization": f"Bearer {login.json()['access_token']}"}
            ws0 = (await client.get("/api/v1/services/wechat-cs", headers=hdr)).json()
            sub_id = ws0["subscription"]["id"]
            real_tok = "devtok_pg_mgr_01"
            async with app.state.db.session_factory() as session:
                session.add(
                    Device(
                        id="dev-pg-mgr-01",
                        pool_name="standard",
                        device_type="phone",
                        model_name="OnePlus PJD110",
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
                    "bound_device_id": "dev-pg-mgr-01",
                    "wechat_account_name": "PG经理授权客服",
                    "wechat_id": "wxid_cs_mgr",
                    "wechat_clone_slot": "primary",
                },
            )
            yield {
                "app": app,
                "db": app.state.db,
                "ws_hub": app.state.ws_hub,
                "client": client,
                "hdr": hdr,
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
async def test_manager_relay_isolation_preserves_superbots_grant_and_invalidates_stale_pg(pg_mgr_env):
    c: httpx.AsyncClient = pg_mgr_env["client"]
    hdr = pg_mgr_env["hdr"]
    sub_id = pg_mgr_env["sub_id"]
    db = pg_mgr_env["db"]
    ws_hub = pg_mgr_env["ws_hub"]

    dev_res = await c.post("/api/v1/services/wechat-cs/superbots/device", json={})
    assert dev_res.status_code == 200
    device_code = dev_res.json()["device_code"]
    user_code = dev_res.json()["user_code"]

    approve = await c.post(
        "/api/v1/services/wechat-cs/superbots/consent/approve",
        headers=hdr,
        json={"user_code": user_code, "subscription_id": sub_id},
    )
    assert approve.status_code == 200

    poll = await c.post("/api/v1/services/wechat-cs/superbots/poll", json={"device_code": device_code})
    assert poll.status_code == 200
    sb_token = poll.json()["channel_token"]
    assert sb_token.startswith("tl_sb_")
    sb_hdr = {"Authorization": f"Bearer {sb_token}"}

    st_before = await c.get(f"/api/v1/services/wechat-cs/channel/status?subscription_id={sub_id}", headers=sb_hdr)
    assert st_before.status_code == 200
    initial_bv = int(st_before.json()["binding_snapshot"]["binding_version"])
    initial_rv = int(st_before.json()["binding_snapshot"]["relay_binding_version"])
    assert initial_rv == 1

    sb_put_cfg = await c.put(
        "/api/v1/services/wechat-cs/operator-relay/config",
        headers=sb_hdr,
        json={"subscription_id": sub_id, "enabled": True},
    )
    assert sb_put_cfg.status_code == 403

    phone = _PgConsentSimPhone(pg_mgr_env["ws_url"], "dev-pg-mgr-01", pg_mgr_env["real_tok"], _real_caps())
    phone.contacts["wxid_wang_mgr"] = ("王经理", "wxid_wang_mgr")
    phone.contacts["wxid_cust_lin"] = ("林女士", "wxid_cust_lin")
    await phone.connect()
    try:
        cust_ctv = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "customer",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_mgr",
                    "stable_contact_id": "wxid_cust_lin",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "林女士",
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "cust_mgr_iso_1",
                },
                req_id="cust_mgr_iso_1",
            )
        )["result"]
        assert cust_ctv["ok"] is True
        cust_ctv_id = cust_ctv["contact_verification_id"]

        en_res = await c.put(
            "/api/v1/services/wechat-cs/operator-relay/config",
            headers=hdr,
            json={"subscription_id": sub_id, "enabled": True, "allow_simulated_identity": False},
        )
        assert en_res.status_code == 200
        assert en_res.json()["binding_version"] == initial_bv
        assert en_res.json()["relay_binding_version"] == initial_rv + 1
        assert ws_hub.get_wechat_contact_verification("dev-pg-mgr-01", cust_ctv_id) is not None

        st_after_enable = await c.get(f"/api/v1/services/wechat-cs/channel/status?subscription_id={sub_id}", headers=sb_hdr)
        assert st_after_enable.status_code == 200
        assert st_after_enable.json()["binding_snapshot"]["binding_version"] == initial_bv
        assert st_after_enable.json()["binding_snapshot"]["relay_binding_version"] == initial_rv + 1

        pair_expired = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/pairings",
                headers=hdr,
                json={"subscription_id": sub_id, "expected_operator_display_name": "王经理"},
            )
        ).json()
        p_exp_id = pair_expired["pairing"]["id"]
        exp_ctv = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "manager",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_mgr",
                    "stable_contact_id": "wxid_wang_mgr",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "王经理",
                    "pairing_code": pair_expired["pairing_code"],
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "mgr_exp_1",
                },
                req_id="mgr_exp_1",
            )
        )["result"]
        assert exp_ctv["ok"] is True
        tn_exp = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/notices",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "kind": "binding_test_notice",
                "text": "过期边界测试提醒",
                "client_request_id": "tn_exp_1",
            },
        )
        assert tn_exp.status_code == 200
        assert tn_exp.json()["ok"] is True
        async with db.session_factory() as session:
            row_exp = await session.get(WeChatCsOperatorPairing, p_exp_id)
            assert row_exp is not None
            row_exp.expires_at = utcnow() - timedelta(minutes=2)
            await session.commit()
        conf_expired = await c.post(
            f"/api/v1/services/wechat-cs/operator-relay/pairings/{p_exp_id}/confirm",
            headers=hdr,
            json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
        )
        assert conf_expired.status_code == 409
        assert "PAIRING_EXPIRED" in conf_expired.text

        pair_fail = (
            await c.post(
                "/api/v1/services/wechat-cs/operator-relay/pairings",
                headers=hdr,
                json={"subscription_id": sub_id, "expected_operator_display_name": "王经理"},
            )
        ).json()
        p_fail_id = pair_fail["pairing"]["id"]
        fail_ctv = (
            await phone.push_event(
                "WECHAT_CONTACT_VERIFIED",
                {
                    "role": "manager",
                    "clone_slot": "primary",
                    "wechat_clone_slot": "primary",
                    "android_user_id": 0,
                    "is_clone": False,
                    "verified_wechat_id": "wxid_cs_mgr",
                    "stable_contact_id": "wxid_wang_mgr",
                    "stable_contact_id_verified": True,
                    "contact_display_name": "王经理",
                    "pairing_code": pair_fail["pairing_code"],
                    "source_proof": "a11y_contact_profile",
                    "capture_consent_mode": "a11y_visible",
                    "dedupe_key": "mgr_fail_1",
                },
                req_id="mgr_fail_1",
            )
        )["result"]
        assert fail_ctv["ok"] is True

        sent_before_fail = len(phone.sent_records)
        phone.fail_next_send_tap = True
        tn_fail = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/notices",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "kind": "binding_test_notice",
                "text": "失败提醒测试",
                "client_request_id": "tn_fail_1",
            },
        )
        assert tn_fail.status_code == 200
        assert tn_fail.json()["delivery_status"] == "failed"
        assert phone.chat_inputs.get(("王经理", "wxid_wang_mgr")) == "失败提醒测试"
        assert len(phone.sent_records) == sent_before_fail

        conf_after_fail = await c.post(
            f"/api/v1/services/wechat-cs/operator-relay/pairings/{p_fail_id}/confirm",
            headers=hdr,
            json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
        )
        assert conf_after_fail.status_code == 409
        assert "TEST_NOTICE_FAILED" in conf_after_fail.text

        tn_retry_blocked = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/notices",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "kind": "binding_test_notice",
                "text": "重发成功测试提醒",
                "client_request_id": "tn_ok_2",
            },
        )
        assert tn_retry_blocked.status_code == 200
        tn_retry_body = tn_retry_blocked.json()
        assert tn_retry_body["ok"] is False
        assert tn_retry_body["delivery_status"] == "needs_review"
        assert tn_retry_body["error_code"] == "OPERATOR_INPUT_DRAFT_PRESENT"
        assert tn_retry_body["needs_review"] is True
        assert phone.chat_inputs.get(("王经理", "wxid_wang_mgr")) == "失败提醒测试"
        assert len(phone.sent_records) == sent_before_fail

        conf_during_draft = await c.post(
            f"/api/v1/services/wechat-cs/operator-relay/pairings/{p_fail_id}/confirm",
            headers=hdr,
            json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
        )
        assert conf_during_draft.status_code == 409
        assert "TEST_NOTICE_FAILED" in conf_during_draft.text
        async with db.session_factory() as session:
            row_fail_pending = await session.get(WeChatCsOperatorPairing, p_fail_id)
            assert row_fail_pending is not None
            assert row_fail_pending.status == "device_verified"
            assert row_fail_pending.test_notice_status == "needs_review"

        phone.chat_inputs.pop(("王经理", "wxid_wang_mgr"), None)

        tn_ok = await c.post(
            "/api/v1/services/wechat-cs/operator-relay/notices",
            headers=hdr,
            json={
                "subscription_id": sub_id,
                "kind": "binding_test_notice",
                "text": "重发成功测试提醒",
                "client_request_id": "tn_ok_3",
            },
        )
        assert tn_ok.status_code == 200
        tn_ok_body = tn_ok.json()
        assert tn_ok_body["ok"] is True
        assert tn_ok_body["delivery_status"] == "ui_displayed"
        assert tn_ok_body["text"] == "重发成功测试提醒"
        assert len(phone.sent_records) == sent_before_fail + 1
        assert phone.sent_records[-1] == ("王经理", "wxid_wang_mgr", "重发成功测试提醒")
        assert phone.chat_inputs.get(("王经理", "wxid_wang_mgr"), "") == ""

        conf_no_receipt = await c.post(
            f"/api/v1/services/wechat-cs/operator-relay/pairings/{p_fail_id}/confirm",
            headers=hdr,
            json={"subscription_id": sub_id, "admin_confirmed_receipt": False},
        )
        assert conf_no_receipt.status_code == 409
        assert "TEST_NOTICE_NOT_CONFIRMED" in conf_no_receipt.text

        conf_ok = await c.post(
            f"/api/v1/services/wechat-cs/operator-relay/pairings/{p_fail_id}/confirm",
            headers=hdr,
            json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
        )
        assert conf_ok.status_code == 200
        conf_body = conf_ok.json()
        assert conf_body["binding_version"] == initial_bv
        assert conf_body["relay_binding_version"] == initial_rv + 2
        assert conf_body["operator_relay"]["binding_state"] == "bound"
        assert conf_body["operator_relay"]["operator_display_name"] == "王经理"

        st_after_confirm = await c.get(f"/api/v1/services/wechat-cs/channel/status?subscription_id={sub_id}", headers=sb_hdr)
        assert st_after_confirm.status_code == 200
        assert st_after_confirm.json()["binding_snapshot"]["binding_version"] == initial_bv
        assert st_after_confirm.json()["binding_snapshot"]["relay_binding_version"] == initial_rv + 2

        sb_meta = await c.get(f"/api/v1/services/wechat-cs/superbots/status?subscription_id={sub_id}", headers=hdr)
        assert sb_meta.status_code == 200
        assert sb_meta.json()["authorized"] is True
        assert sb_meta.json()["grant"]["binding_version"] == initial_bv

        assert ws_hub.get_wechat_contact_verification("dev-pg-mgr-01", cust_ctv_id) is not None

        async with db.session_factory() as session:
            sub = await session.get(ServiceSubscription, sub_id)
            assert sub is not None
            h_row = await issue_relay_handle(session, sub=sub, customer_ref="stable:wxid_cust_lin", round_seq_hint=11)
            await session.commit()
            h_id = h_row.id

        async def _pause_mid_flight(_frame: dict[str, Any]) -> None:
            await c.put(
                "/api/v1/services/wechat-cs/operator-relay/config",
                headers=hdr,
                json={"subscription_id": sub_id, "enabled": False},
            )

        phone.on_set_text_hook = _pause_mid_flight
        sent_before_pause = len(phone.sent_records)
        async with db.session_factory() as session:
            sub_now = await session.get(ServiceSubscription, sub_id)
            assert sub_now is not None
            inflight_rcpt = await send_operator_receipt(
                db,
                ws_hub,
                sub=sub_now,
                operator_id=conf_body["operator_relay"]["operator_id"],
                handle_code="011",
                text="在途经理通知应在发送前失效",
                deliver_to_device=True,
                receipt_source_msg_id="inflight_pause_guard_1",
                expected_binding_version=initial_bv,
                expected_relay_binding_version=conf_body["relay_binding_version"],
                expected_device_id="dev-pg-mgr-01",
            )
        phone.on_set_text_hook = None
        assert inflight_rcpt["delivery_status"] == "failed"
        assert inflight_rcpt["error_code"] in ("OPERATOR_RELAY_DISABLED", "RELAY_BINDING_MISMATCH")
        assert len(phone.sent_records) == sent_before_pause

        async with db.session_factory() as session:
            h_after = await session.get(WeChatCsRelaySession, h_id)
            assert h_after is not None
            assert h_after.status == "invalidated_binding"

        re_en = await c.put(
            "/api/v1/services/wechat-cs/operator-relay/config",
            headers=hdr,
            json={"subscription_id": sub_id, "enabled": True},
        )
        assert re_en.status_code == 200
        assert re_en.json()["binding_version"] == initial_bv
        assert re_en.json()["relay_binding_version"] == conf_body["relay_binding_version"] + 2

        old_pair_replay = await c.post(
            f"/api/v1/services/wechat-cs/operator-relay/pairings/{p_fail_id}/confirm",
            headers=hdr,
            json={"subscription_id": sub_id, "admin_confirmed_receipt": True},
        )
        assert old_pair_replay.status_code == 409
        assert "PAIRING_INVALIDATED" in old_pair_replay.text

        st_still_ok = await c.get(f"/api/v1/services/wechat-cs/channel/status?subscription_id={sub_id}", headers=sb_hdr)
        assert st_still_ok.status_code == 200
        assert st_still_ok.json()["binding_snapshot"]["binding_version"] == initial_bv

        switch_res = await c.put(
            "/api/v1/services/wechat-cs/config",
            headers=hdr,
            json={"subscription_id": sub_id, "wechat_id": "wxid_cs_mgr_switched"},
        )
        assert switch_res.status_code == 200
        assert switch_res.json()["subscription"]["binding_version"] == initial_bv + 1

        st_after_switch = await c.get(f"/api/v1/services/wechat-cs/channel/status?subscription_id={sub_id}", headers=sb_hdr)
        assert st_after_switch.status_code in (401, 403)

        sb_after_switch = await c.get(f"/api/v1/services/wechat-cs/superbots/status?subscription_id={sub_id}", headers=hdr)
        assert sb_after_switch.status_code == 200
        assert sb_after_switch.json()["authorized"] is False
    finally:
        await phone.close()
