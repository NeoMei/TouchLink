"""Isolated PG + loopback HTTP/WS tests for opt-in TaskHost (B26/B30-B34)."""
from __future__ import annotations

import asyncio
from datetime import timedelta
import hashlib
import hmac
import importlib
import json
import os
from pathlib import Path
import threading
import time
from types import SimpleNamespace
from uuid import uuid4

import asyncpg
import httpx
import pytest
import uvicorn
import websockets
from sqlalchemy import select, update

import test_dispatch as d
from app.config import settings
from app.core.security import hash_secret
from app.db.models import Device, WeChatCsChannelGrant, WeChatCsCustomer, WeChatCsOutboundMessage, utcnow
from app.main import create_app
from app.services.dispatch import digest
from app.services.task_actions import TaskOrder
from app.services.task_host import LOOKUP_METHOD, PERFORM_METHOD, ROOT, TaskHost, capability_for
from app.services.task_sources import _DOMAIN
from test_task_followup import configure as configure_followup
from test_wechat_device_assignment import _free_port, isolated_pg_url

DELIVERIES = ROOT + "/task-deliveries"
TASK_SECRET = "s" * 40
ISSUER_SECRET = "i" * 40
ALL_ACTIONS = (
    "wechat.followup",
    "wechat.group_notice",
    "wechat.moments",
    "xiaohongshu.dm",
    "xiaohongshu.comment",
    "xiaohongshu.note",
)


def write_sources(path: Path, payload: dict, *, issuer: str = ISSUER_SECRET, mode: int = 0o600) -> None:
    raw = json.dumps(payload, separators=(",", ":"), default=str).encode("utf-8")
    sig = hmac.new(issuer.encode("utf-8"), _DOMAIN + raw, hashlib.sha256).hexdigest().encode("utf-8")
    tmp = path.with_suffix(".tmp")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, mode)
    with os.fdopen(fd, "wb") as f:
        f.write(sig + b"\n" + raw)
    os.chmod(tmp, mode)
    os.replace(tmp, path)


async def send(client: httpx.AsyncClient, token: str, payload_or_op, *, secret: str = TASK_SECRET):
    if isinstance(payload_or_op, str):
        method, route, body = "GET", f"{DELIVERIES}/{payload_or_op}", b""
    else:
        method, route, body = "POST", DELIVERIES, json.dumps(payload_or_op).encode("utf-8")
    ts = str(int(time.time()))
    cred = hash_secret(token)
    signed = "\n".join((f"{method} {route}", ts, cred, hashlib.sha256(body).hexdigest()))
    sig = hmac.new(secret.encode("utf-8"), signed.encode("utf-8"), hashlib.sha256).hexdigest()
    return await client.request(
        method,
        route,
        headers={
            "Authorization": f"Bearer {token}",
            "X-SB-Timestamp": ts,
            "X-SB-Signature": sig,
        },
        content=body,
    )


def _start_app(app):
    port = _free_port()
    runner = uvicorn.Server(uvicorn.Config(app, host="127.0.0.1", port=port, log_level="warning"))
    thread = threading.Thread(target=runner.run, daemon=True)
    thread.start()
    for _ in range(200):
        if runner.started:
            break
        time.sleep(0.05)
    assert runner.started
    return port, runner, thread


class PhonePeer:
    """Loopback WebSocket phone speaking real device.register / heartbeat / RPC."""

    def __init__(self, ws_url: str, device_id: str, device_token: str, *,
                 reg_caps: list[str], hb_caps: list[str], methods: list[str], handler):
        self.ws_url = ws_url
        self.device_id = device_id
        self.device_token = device_token
        self.reg_caps = reg_caps
        self.hb_caps = hb_caps
        self.methods = methods
        self.handler = handler
        self.calls: list[tuple[str, dict]] = []
        self._task = None
        self._ready = asyncio.Event()
        self._ws = None

    async def __aenter__(self):
        self._task = asyncio.create_task(self._run())
        await asyncio.wait_for(self._ready.wait(), 5)
        return self

    async def __aexit__(self, *args):
        if self._ws:
            await self._ws.close()
        if self._task:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
                pass

    async def send_heartbeat(self, caps: list[str], *, unlocked: bool = True, paused: bool = False):
        req = {
            "jsonrpc": "2.0",
            "id": uuid4().hex,
            "method": "device.heartbeat",
            "params": {
                "capabilities": caps,
                "a11y_enabled": True,
                "screen_on": True,
                "wechat_unlocked": unlocked,
                "paused": paused,
            },
        }
        await self._ws.send(json.dumps(req))

    async def _run(self):
        async with websockets.connect(
            f"{self.ws_url}?device_id={self.device_id}",
            additional_headers={"Authorization": f"Bearer {self.device_token}"},
        ) as ws:
            self._ws = ws
            await ws.send(json.dumps({
                "jsonrpc": "2.0",
                "id": "reg-1",
                "method": "device.register",
                "params": {
                    "device_id": self.device_id,
                    "device_type": "phone",
                    "android_api": 34,
                    "supported_methods": self.methods,
                    "capabilities": self.reg_caps,
                },
            }))
            reg_ack = json.loads(await ws.recv())
            assert "result" in reg_ack, reg_ack
            await self.send_heartbeat(self.hb_caps)
            hb_ack = json.loads(await ws.recv())
            assert "result" in hb_ack, hb_ack
            self._ready.set()
            async for raw in ws:
                msg = json.loads(raw)
                method = msg.get("method")
                if not method:
                    continue
                params = msg.get("params") or {}
                self.calls.append((method, params))
                result = await self.handler(method, params)
                await ws.send(json.dumps({"jsonrpc": "2.0", "id": msg["id"], "result": result}))


def _build_action_command(module_name: str, *, account_id: str = "app", device_ref: str = "sb_device_ref"):
    m = importlib.import_module(module_name)
    action = m.rule.action
    manual = {
        "action": action,
        "accountId": account_id,
        "epoch": 1,
        "authRev": 1,
        "grantRev": 1,
        "agentRev": 1,
        **m.manual(),
    }
    facts = m.facts()
    if action == "xiaohongshu.dm":
        facts["consentUntil"] = (utcnow() + timedelta(minutes=20)).isoformat()
        facts["platformFrom"] = (utcnow() - timedelta(minutes=5)).isoformat()
        facts["platformUntil"] = (utcnow() + timedelta(minutes=20)).isoformat()
    digest_val = digest({k: v for k, v in manual.items() if v is not None})
    target = manual.get("groupRef") or manual.get("commentRef") or manual.get("audienceRef") or "target"
    target_rev = manual.get("audienceRev") or 1
    op_id = str(uuid4())
    approval_id = uuid4().hex
    approval_digest = digest("approved:" + action)
    cmd = {
        "tenantId": "team",
        "accountId": account_id,
        "deviceId": device_ref,
        "approvalId": approval_id,
        "approvalDigest": approval_digest,
        "requestId": uuid4().hex,
        "challengeRef": uuid4().hex,
        "part": 0,
        "delivery": {
            "operationId": op_id,
            "action": action,
            "executionEpoch": 1,
            "instanceRef": "instance",
            "epoch": 1,
            "authRev": 1,
            "targetRef": target,
            "snapshotRef": "snap-1",
            "snapshotDigest": digest_val,
            "expiresAt": (utcnow() + timedelta(minutes=10)).isoformat(),
        },
        "manual": manual,
        "targetRev": target_rev,
        "subjectRef": "nativeSubject",
    }
    grant = {
        "action": action,
        "targetRef": target,
        "targetRev": target_rev,
        "subjectRef": "nativeSubject",
        "agentRev": 1,
        "grantRev": 1,
        "executionEpoch": 1,
        "approvalId": approval_id,
        "approvalDigest": approval_digest,
        "snapshotDigest": digest_val,
        "starts": (utcnow() - timedelta(minutes=1)).isoformat(),
        "ends": (utcnow() + timedelta(minutes=15)).isoformat(),
        "proofRef": "proof-" + action.replace(".", "-"),
        "facts": facts,
    }
    return m, cmd, grant


def test_task_host_config_fail_closed(tmp_path: Path):
    base = dict(
        superbots_task_secret=TASK_SECRET,
        superbots_task_issuer_secret=ISSUER_SECRET,
        superbots_task_sources_file=str(tmp_path / "sources.signed"),
        superbots_task_submit_actions=[],
        heartbeat_timeout_sec=60,
    )
    with pytest.raises(ValueError, match="PostgreSQL"):
        TaskHost(SimpleNamespace(**base), "sqlite+aiosqlite:///tmp/x.db")
    with pytest.raises(ValueError, match="superbots_task_secret"):
        TaskHost(SimpleNamespace(**{**base, "superbots_task_secret": "short"}), "postgresql+asyncpg://x")
    with pytest.raises(ValueError, match="superbots_task_issuer_secret"):
        TaskHost(SimpleNamespace(**{**base, "superbots_task_issuer_secret": "short"}), "postgresql+asyncpg://x")
    with pytest.raises(ValueError, match="must differ"):
        TaskHost(SimpleNamespace(**{**base, "superbots_task_issuer_secret": TASK_SECRET}), "postgresql+asyncpg://x")
    with pytest.raises(ValueError, match="absolute path"):
        TaskHost(SimpleNamespace(**{**base, "superbots_task_sources_file": "relative.json"}), "postgresql+asyncpg://x")
    with pytest.raises(ValueError, match="superbots_task_submit_actions"):
        TaskHost(SimpleNamespace(**{**base, "superbots_task_submit_actions": ["bad.action"]}), "postgresql+asyncpg://x")


@pytest.fixture
async def fresh_pg_url(isolated_pg_url):
    pg = isolated_pg_url.replace("postgresql+asyncpg:", "postgresql:")
    admin = await asyncpg.connect(pg)
    name = "tl_task_" + uuid4().hex[:12]
    await admin.execute(f"CREATE DATABASE {name}")
    try:
        yield isolated_pg_url.rsplit("/", 1)[0] + "/" + name
    finally:
        await admin.execute(f"DROP DATABASE IF EXISTS {name} WITH (FORCE)")
        await admin.close()


async def test_default_off_does_not_mount_routes(fresh_pg_url, monkeypatch):
    monkeypatch.setattr(settings, "superbots_task_enabled", False)
    app = create_app(database_url=fresh_pg_url, redis_url="", bootstrap_demo=False, start_background_loops=False)
    port, runner, thread = _start_app(app)
    try:
        async with httpx.AsyncClient(base_url=f"http://127.0.0.1:{port}") as client:
            res = await send(client, "tl_sb_not_mounted_token", str(uuid4()))
            assert res.status_code == 404
    finally:
        runner.should_exit = True
        thread.join(5)


async def test_host_all_six_actions_capability_gate_rollback_and_disable(fresh_pg_url, tmp_path: Path, monkeypatch):
    sources_path = tmp_path / "task_sources.signed"
    write_sources(sources_path, {
        "revision": 1,
        "expiresAt": (utcnow() + timedelta(hours=1)).isoformat(),
        "sources": [],
    })
    monkeypatch.setattr(settings, "superbots_task_enabled", True)
    monkeypatch.setattr(settings, "superbots_task_secret", TASK_SECRET)
    monkeypatch.setattr(settings, "superbots_task_issuer_secret", ISSUER_SECRET)
    monkeypatch.setattr(settings, "superbots_task_sources_file", str(sources_path))
    monkeypatch.setattr(settings, "superbots_task_submit_actions", list(ALL_ACTIONS))

    app = create_app(database_url=fresh_pg_url, redis_url="", bootstrap_demo=True, start_background_loops=False)
    port, runner, thread = _start_app(app)
    server = dict(
        base_url=f"http://127.0.0.1:{port}",
        ws_url=f"ws://127.0.0.1:{port}/ws/v1/device",
        pg_url=fresh_pg_url,
        channel=SimpleNamespace(credential="", permit=None, result=None),
    )
    try:
        async with d.setup(server, monkeypatch) as (client, auth, _ws, original, db, _):
            # 1. Verify B26 wechat.followup through real TaskHost + WS peer on the bound primary phone.
            followup_cmd = configure_followup(server, auth, original, text="正式宿主核验")
            primary_token = auth["Authorization"][7:]
            primary_cred = hash_secret(primary_token)
            async with db.session_factory() as session:
                grant_row = await session.scalar(select(WeChatCsChannelGrant).where(
                    WeChatCsChannelGrant.token_hash == primary_cred,
                ))
                assert grant_row is not None
                db_dev = await session.get(Device, grant_row.bound_device_id)
                assert db_dev is not None and db_dev.owner_user_id
                primary_dev_id = db_dev.id
                user_id = db_dev.owner_user_id
                tenant_id = db_dev.tenant_id
                phone_digest = hash_secret(f"{db_dev.id}:{db_dev.token_hash}")

            # 2. Provision a second dedicated phone for non-followup WeChat & Xiaohongshu actions,
            # using a deliberately distinct SB-visible deviceId ("sb_device_ref") to prove physical routing
            # only uses TaskSources.phoneId.
            xhs_token = "tl_sb_" + uuid4().hex
            wx_pub_token = "tl_sb_" + uuid4().hex
            other_phone_id = "phone_phys_" + uuid4().hex[:8]
            other_phone_tok = "dev_tok_" + uuid4().hex
            other_phone_tok_hash = hash_secret(other_phone_tok)
            other_phone_digest = hash_secret(f"{other_phone_id}:{other_phone_tok_hash}")
            async with db.session_factory.begin() as session:
                session.add(Device(
                    id=other_phone_id,
                    tenant_id=tenant_id,
                    owner_user_id=user_id,
                    model_name="Dedicated Task Phone",
                    device_type="phone",
                    android_api=34,
                    pool_name="personal",
                    status="idle",
                    token_hash=other_phone_tok_hash,
                    capabilities=[],
                ))

            wx_group_m, wx_group_cmd, wx_group_grant = _build_action_command("test_task_wechat_group")
            wx_moments_m, wx_moments_cmd, wx_moments_grant = _build_action_command("test_task_wechat_moments")
            xhs_dm_m, xhs_dm_cmd, xhs_dm_grant = _build_action_command("test_task_xhs_dm")
            xhs_comment_m, xhs_comment_cmd, xhs_comment_grant = _build_action_command("test_task_xhs_comment")
            xhs_note_m, xhs_note_cmd, xhs_note_grant = _build_action_command("test_task_xhs_note")

            followup_facts = {
                **server["channel"].permit.facts,
                "consentUntil": server["channel"].permit.facts["consentUntil"].isoformat(),
            }
            followup_grant = {
                "action": "wechat.followup",
                "targetRef": followup_cmd["delivery"]["targetRef"],
                "targetRev": 1,
                "subjectRef": followup_cmd["subjectRef"],
                "agentRev": 1,
                "grantRev": 1,
                "executionEpoch": followup_cmd["delivery"]["executionEpoch"],
                "approvalId": followup_cmd["approvalId"],
                "approvalDigest": followup_cmd["approvalDigest"],
                "snapshotDigest": followup_cmd["delivery"]["snapshotDigest"],
                "starts": (utcnow() - timedelta(minutes=1)).isoformat(),
                "ends": (utcnow() + timedelta(minutes=15)).isoformat(),
                "proofRef": "proof-followup",
                "facts": followup_facts,
            }

            base_sources = [
                {
                    "credentialHash": primary_cred,
                    "tenantId": "team",
                    "accountId": followup_cmd["accountId"],
                    "instanceRef": followup_cmd["delivery"]["instanceRef"],
                    "deviceId": followup_cmd["deviceId"],
                    "epoch": followup_cmd["delivery"]["epoch"],
                    "authRev": followup_cmd["delivery"]["authRev"],
                    "userId": user_id,
                    "phoneId": primary_dev_id,
                    "phoneDigest": phone_digest,
                    "platform": "wechat",
                    "basis": "verified_platform",
                    "loginProofRef": "login-proof-primary",
                    "readActions": ["wechat.followup"],
                    "grants": [followup_grant],
                },
                {
                    "credentialHash": hash_secret(wx_pub_token),
                    "tenantId": "team",
                    "accountId": "app",
                    "instanceRef": "instance",
                    "deviceId": "sb_device_ref",
                    "epoch": 1,
                    "authRev": 1,
                    "userId": user_id,
                    "phoneId": other_phone_id,
                    "phoneDigest": other_phone_digest,
                    "platform": "wechat",
                    "basis": "verified_platform",
                    "loginProofRef": "login-proof-wx-pub",
                    "readActions": ["wechat.group_notice", "wechat.moments"],
                    "grants": [wx_group_grant, wx_moments_grant],
                },
                {
                    "credentialHash": hash_secret(xhs_token),
                    "tenantId": "team",
                    "accountId": "app",
                    "instanceRef": "instance",
                    "deviceId": "sb_device_ref",
                    "epoch": 1,
                    "authRev": 1,
                    "userId": user_id,
                    "phoneId": other_phone_id,
                    "phoneDigest": other_phone_digest,
                    "platform": "xiaohongshu",
                    "basis": "verified_platform",
                    "loginProofRef": "login-proof-xhs",
                    "readActions": ["xiaohongshu.dm", "xiaohongshu.comment", "xiaohongshu.note"],
                    "grants": [xhs_dm_grant, xhs_comment_grant, xhs_note_grant],
                },
            ]
            snapshot_v2 = {
                "revision": 2,
                "expiresAt": (utcnow() + timedelta(hours=1)).isoformat(),
                "sources": base_sources,
            }
            write_sources(sources_path, snapshot_v2)

            # Primary phone already connected inside d.setup(); inject task capability & RPC hooks on its session.
            primary_sess = app.state.ws_hub.get_session(primary_dev_id)
            assert primary_sess is not None
            # Without superbots_task_wechat_followup_v1 capability, submit must fail closed with 409!
            r_no_cap = await send(client, primary_token, followup_cmd)
            assert r_no_cap.status_code == 409, r_no_cap.text
            assert r_no_cap.json()["detail"] == "DEVICE_UNAVAILABLE"

            primary_sess.registered_tasks = (capability_for("wechat.followup"),)
            primary_sess.reception["tasks"] = (capability_for("wechat.followup"),)
            primary_sess.supported_methods = list({*primary_sess.supported_methods, PERFORM_METHOD, LOOKUP_METHOD})

            primary_rpc_calls = []
            orig_call_rpc = app.state.ws_hub.call_rpc

            async def intercepted_call_rpc(device_id, method, params, **kwargs):
                if device_id == primary_dev_id and method in (PERFORM_METHOD, LOOKUP_METHOD):
                    primary_rpc_calls.append((method, params))
                    return {
                        "challenge": params["challenge"],
                        "operation": params["operationId"],
                        "context": params["context"],
                        "kind": "observed",
                        "native": "f" * 32,
                        "details": server["channel"].result,
                    }
                return await orig_call_rpc(device_id, method, params, **kwargs)

            monkeypatch.setattr(app.state.ws_hub, "call_rpc", intercepted_call_rpc)

            r_followup = await send(client, primary_token, followup_cmd)
            assert r_followup.status_code == 200, r_followup.text
            assert r_followup.json()["proof"]["kind"] == "observed"
            assert len(primary_rpc_calls) == 1 and primary_rpc_calls[0][0] == PERFORM_METHOD
            async with db.session_factory() as session:
                out = await session.scalar(select(WeChatCsOutboundMessage))
                assert out is not None and out.status == "ui_displayed"

            # Connect real WebSocket PhonePeer for the other 5 actions.
            expected_by_action = {
                "wechat.group_notice": wx_group_m.result(),
                "wechat.moments": wx_moments_m.result(),
                "xiaohongshu.dm": xhs_dm_m.result(),
                "xiaohongshu.comment": xhs_comment_m.result(),
                "xiaohongshu.note": xhs_note_m.result(),
            }
            native_by_op: dict[str, str] = {}
            reply_tamper = {"bad_challenge": False}

            async def handle_rpc(method: str, params: dict):
                op = params["operationId"]
                action = params["action"]
                challenge = "0" * 64 if reply_tamper["bad_challenge"] else params["challenge"]
                native = native_by_op.setdefault(op, "nat_" + uuid4().hex[:16])
                if method == LOOKUP_METHOD:
                    # Lookup must NEVER carry manual/body/title!
                    assert "manual" not in params and "body" not in params and "title" not in params
                    details = {k: native if v == "native" else v for k, v in expected_by_action[action].items()}
                    return {
                        "challenge": challenge,
                        "operation": op,
                        "context": params["context"],
                        "kind": "observed",
                        "native": native,
                        "details": details,
                    }
                assert method == PERFORM_METHOD
                if action == "wechat.moments":
                    return {
                        "challenge": challenge,
                        "operation": op,
                        "context": params["context"],
                        "kind": "unknown",
                        "details": {},
                    }
                if action == "xiaohongshu.note":
                    return {
                        "challenge": challenge,
                        "operation": op,
                        "context": params["context"],
                        "kind": "in_review",
                        "native": native,
                        "details": {"moderation": "in_review"},
                    }
                details = {k: native if v == "native" else v for k, v in expected_by_action[action].items()}
                return {
                    "challenge": challenge,
                    "operation": op,
                    "context": params["context"],
                    "kind": "observed",
                    "native": native,
                    "details": details,
                }

            all_other_caps = [capability_for(a) for a in ALL_ACTIONS if a != "wechat.followup"]
            async with PhonePeer(
                server["ws_url"],
                other_phone_id,
                other_phone_tok,
                reg_caps=all_other_caps,
                hb_caps=all_other_caps,
                methods=[PERFORM_METHOD, LOOKUP_METHOD],
                handler=handle_rpc,
            ) as phone:
                # 3a. Direct observed actions: group_notice, xhs.dm, xhs.comment
                for tok, cmd in ((wx_pub_token, wx_group_cmd), (xhs_token, xhs_dm_cmd), (xhs_token, xhs_comment_cmd)):
                    res = await send(client, tok, cmd)
                    assert res.status_code == 200, res.text
                    assert res.json()["proof"]["kind"] == "observed"

                # 3b. Deferred publication actions: wechat.moments (unknown) + xhs.note (in_review)
                r_mom = await send(client, wx_pub_token, wx_moments_cmd)
                assert r_mom.status_code == 200 and r_mom.json()["proof"]["kind"] == "unknown", r_mom.text
                r_note = await send(client, xhs_token, xhs_note_cmd)
                assert r_note.status_code == 200 and r_note.json()["proof"]["kind"] == "in_review", r_note.text

                # 3c. Forged challenge on lookup is ignored (receipt stays unknown).
                reply_tamper["bad_challenge"] = True
                r_bad = await send(client, wx_pub_token, wx_moments_cmd["delivery"]["operationId"])
                assert r_bad.status_code == 200 and r_bad.json()["proof"]["kind"] == "unknown"
                reply_tamper["bad_challenge"] = False

                # 3d. Disable submit AND withdraw grants in revision 3 (keeping readActions):
                # submit must now fail (404 TASK_DISABLED), while lookup settles both deferred orders!
                app.state.task_host.service.enabled = False
                snapshot_v3 = {
                    "revision": 3,
                    "expiresAt": (utcnow() + timedelta(hours=1)).isoformat(),
                    "sources": [{**s, "grants": []} for s in base_sources],
                }
                write_sources(sources_path, snapshot_v3)

                r_disabled = await send(client, wx_pub_token, {**wx_group_cmd, "requestId": uuid4().hex,
                                                               "delivery": {**wx_group_cmd["delivery"], "operationId": str(uuid4())}})
                assert r_disabled.status_code == 404

                r_mom_done = await send(client, wx_pub_token, wx_moments_cmd["delivery"]["operationId"])
                assert r_mom_done.status_code == 200 and r_mom_done.json()["proof"]["kind"] == "observed", r_mom_done.text
                r_note_done = await send(client, xhs_token, xhs_note_cmd["delivery"]["operationId"])
                assert r_note_done.status_code == 200 and r_note_done.json()["proof"]["kind"] == "observed", r_note_done.text

                # 3e. Verify rollback to revision 2 is rejected with 409 TASK_SOURCE_ROLLBACK.
                write_sources(sources_path, snapshot_v2)
                r_rollback = await send(client, wx_pub_token, wx_moments_cmd["delivery"]["operationId"])
                assert r_rollback.status_code == 409 and r_rollback.json()["detail"] == "TASK_SOURCE_ROLLBACK"

                # 3f. Verify moving a bearer to a different account in revision 4 is rejected with TASK_CHANNEL_CHANGED.
                moved = {
                    "revision": 4,
                    "expiresAt": (utcnow() + timedelta(hours=1)).isoformat(),
                    "sources": [{**base_sources[1], "accountId": "hijacked_account", "grants": []}],
                }
                write_sources(sources_path, moved)
                r_moved = await send(client, wx_pub_token, wx_moments_cmd["delivery"]["operationId"])
                assert r_moved.status_code == 409 and r_moved.json()["detail"] == "TASK_CHANNEL_CHANGED"

                # 3g. Verify revoking readActions in revision 4 returns 404 TASK_NOT_FOUND.
                revoked = {
                    "revision": 4,
                    "expiresAt": (utcnow() + timedelta(hours=1)).isoformat(),
                    "sources": [base_sources[0]],  # wx_pub_token removed
                }
                write_sources(sources_path, revoked)
                r_revoked = await send(client, wx_pub_token, wx_moments_cmd["delivery"]["operationId"])
                assert r_revoked.status_code == 404

                # 3h. Verify world-readable file mode (0o644) is rejected with 503 TASK_SOURCE_UNAVAILABLE.
                os.chmod(sources_path, 0o644)
                r_perm = await send(client, primary_token, followup_cmd["delivery"]["operationId"])
                assert r_perm.status_code == 503 and r_perm.json()["detail"] == "TASK_SOURCE_UNAVAILABLE"

                assert any(m == LOOKUP_METHOD for m, _ in phone.calls)
                assert sum(1 for m, _ in phone.calls if m == PERFORM_METHOD) == 5

            async with db.session_factory() as session:
                orders = (await session.scalars(select(TaskOrder))).all()
                assert len(orders) == 6
                assert all(o.receipt["proof"]["kind"] == "observed" for o in orders)
    finally:
        runner.should_exit = True
        thread.join(5)


async def test_submit_disabled_when_submit_actions_empty_and_phone_digest_mismatch(fresh_pg_url, tmp_path: Path, monkeypatch):
    sources_path = tmp_path / "task_sources.signed"
    write_sources(sources_path, {
        "revision": 1,
        "expiresAt": (utcnow() + timedelta(hours=1)).isoformat(),
        "sources": [],
    })
    monkeypatch.setattr(settings, "superbots_task_enabled", True)
    monkeypatch.setattr(settings, "superbots_task_secret", TASK_SECRET)
    monkeypatch.setattr(settings, "superbots_task_issuer_secret", ISSUER_SECRET)
    monkeypatch.setattr(settings, "superbots_task_sources_file", str(sources_path))
    monkeypatch.setattr(settings, "superbots_task_submit_actions", [])

    app = create_app(database_url=fresh_pg_url, redis_url="", bootstrap_demo=True, start_background_loops=False)
    port, runner, thread = _start_app(app)
    try:
        async with httpx.AsyncClient(base_url=f"http://127.0.0.1:{port}") as client:
            _, cmd, grant = _build_action_command("test_task_wechat_group")
            tok = "tl_sb_" + uuid4().hex
            write_sources(sources_path, {
                "revision": 2,
                "expiresAt": (utcnow() + timedelta(hours=1)).isoformat(),
                "sources": [{
                    "credentialHash": hash_secret(tok),
                    "tenantId": "team",
                    "accountId": "app",
                    "instanceRef": "instance",
                    "deviceId": "sb_device_ref",
                    "epoch": 1,
                    "authRev": 1,
                    "userId": "u1",
                    "phoneId": "p1",
                    "phoneDigest": "a" * 64,
                    "platform": "wechat",
                    "basis": "verified_platform",
                    "loginProofRef": "lp",
                    "readActions": ["wechat.group_notice"],
                    "grants": [grant],
                }],
            })
            # Empty submit_actions -> 404 TASK_DISABLED even with valid grant!
            res = await send(client, tok, cmd)
            assert res.status_code == 404 and res.json()["detail"] == "TASK_DISABLED"
            # When submit is enabled, wrong phoneDigest must fail closed with 403 DEVICE_FORBIDDEN.
            app.state.task_host.service.enabled = True
            app.state.task_host.service.adapters["wechat.group_notice"] = type(
                app.state.task_host.service.adapters["wechat.group_notice"]
            )(
                rule=app.state.task_host.service.adapters["wechat.group_notice"].rule,
                lock=app.state.task_host.service.adapters["wechat.group_notice"].lock,
                can_read=app.state.task_host.service.adapters["wechat.group_notice"].can_read,
                perform=app.state.task_host.service.adapters["wechat.group_notice"].perform,
                lookup=app.state.task_host.service.adapters["wechat.group_notice"].lookup,
                enabled=True,
            )
            res_bad_phone = await send(client, tok, cmd)
            assert res_bad_phone.status_code == 403 and res_bad_phone.json()["detail"] == "DEVICE_FORBIDDEN"
    finally:
        runner.should_exit = True
        thread.join(5)
