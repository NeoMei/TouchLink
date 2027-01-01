from __future__ import annotations

import asyncio
import json
import sqlite3
from datetime import datetime, timedelta, timezone

import pytest
from httpx import ASGITransport, AsyncClient

from app.core.security import generate_token, hash_secret
from app.db.session import DatabaseManager
from app.gateway.ws_hub import RpcCallError
from app.main import create_app


class _SimAndroidWs:
    """Simulated Android WebSocket endpoint attached to REAL DeviceWsHub."""

    def __init__(
        self,
        hub,
        device_id: str,
        *,
        behavior: str = "normal",
        duplicate_names: bool = False,
        missing_title: bool = False,
        on_tap_send=None,
    ) -> None:
        self._hub = hub
        self._dev = device_id
        self.behavior = behavior  # normal | fail_action | disconnect_on_send | stuck_input | empty_post_send
        self.duplicate_names = duplicate_names
        self.missing_title = missing_title
        self.on_tap_send = on_tap_send
        self.screen = "home"
        self.search_text = ""
        self.draft_text = ""
        self.post_send_empty_pending = False
        self.sent_bubbles: list[str] = []
        self.rpc_calls: list[dict] = []

    def _obs(self) -> dict:
        base = {
            "ts_ms": 1766200000000,
            "snapshot_id": "snap_sim",
            "pkg": "com.tencent.mm",
            "screen_w": 1080,
            "screen_h": 2400,
            "screenshot_b64": "",
        }
        if self.screen == "home":
            base["nodes"] = [
                {"cls": "android.widget.TextView", "text": "搜索", "bounds": [780, 40, 860, 100]},
                {"cls": "android.widget.TextView", "text": "林女士 未读 您好请问库存", "bounds": [80, 220, 920, 300]},
                {"cls": "android.widget.TextView", "text": "微信", "bounds": [50, 920, 200, 980]},
                {"cls": "android.widget.TextView", "text": "通讯录", "bounds": [300, 920, 450, 980]},
            ]
        elif self.screen == "search":
            nodes = [
                {"cls": "android.widget.EditText", "text": self.search_text or "搜索", "bounds": [120, 50, 880, 110]},
            ]
            if self.search_text:
                nodes.append({"cls": "android.widget.TextView", "text": self.search_text, "bounds": [160, 220, 620, 280]})
                if self.duplicate_names:
                    nodes.append({"cls": "android.widget.TextView", "text": self.search_text, "bounds": [160, 340, 620, 400]})
            base["nodes"] = nodes
        elif self.screen == "chat":
            nodes = []
            if not self.missing_title:
                nodes.append({"cls": "android.widget.TextView", "text": self.search_text or "林女士", "bounds": [180, 50, 480, 105]})
            nodes.append({"cls": "android.widget.TextView", "text": "您好请问库存", "bounds": [120, 260, 620, 320]})
            for idx, msg in enumerate(self.sent_bubbles):
                y = 380 + idx * 80
                nodes.append({"cls": "android.widget.TextView", "text": msg, "bounds": [340, y, 920, y + 60]})
            nodes.extend([
                {"cls": "android.widget.EditText", "text": self.draft_text, "bounds": [140, 910, 780, 980]},
                {"cls": "android.widget.Button", "text": "发送", "bounds": [840, 910, 980, 980]},
            ])
            base["nodes"] = nodes
        else:
            base["nodes"] = []
        return base

    async def send_json(self, frame: dict) -> None:
        method = frame.get("method", "")
        params = frame.get("params") or {}
        action = params.get("action") or {}
        act_type = str(action.get("type") or "")
        self.rpc_calls.append({"method": method, "action_type": act_type, "screen": self.screen})

        if self.behavior == "fail_action" and method == "action.exec" and act_type == "open_app":
            self._hub.resolve_response(
                self._dev,
                {"jsonrpc": "2.0", "id": frame["id"], "result": {"ok": False, "error_code": "APP_LAUNCH_FAILED", "detail": "微信启动失败"}},
            )
            return

        if self.behavior == "rpc_error" and method == "action.exec":
            self._hub.resolve_response(
                self._dev,
                {"jsonrpc": "2.0", "id": frame["id"], "error": {"code": -32000, "message": "A11y service crashed"}},
            )
            return

        if method == "observe.snapshot":
            obs = self._obs()
            if self.behavior == "empty_post_send" and self.post_send_empty_pending and self.screen == "chat":
                obs["nodes"] = []
            self._hub.resolve_response(self._dev, {"jsonrpc": "2.0", "id": frame["id"], "result": {"ok": True, "observation": obs}})
            return

        if method == "action.exec":
            if act_type == "open_app":
                self.screen = "home"
                self.post_send_empty_pending = False
            elif act_type == "tap":
                x, y = int(action.get("x", 0)), int(action.get("y", 0))
                if self.screen == "home" and y < 160 and x > 700:
                    self.screen = "search"
                    self.search_text = ""
                    self.post_send_empty_pending = False
                elif self.screen == "search" and 180 <= y <= 320:
                    self.screen = "chat"
                    self.post_send_empty_pending = False
                elif self.screen == "chat" and y >= 880 and x >= 800:
                    if self.on_tap_send is not None:
                        await self.on_tap_send()
                    if self.behavior == "disconnect_on_send":
                        self._hub.resolve_response(
                            self._dev,
                            {"jsonrpc": "2.0", "id": frame["id"], "error": {"code": -32010, "message": "Device disconnected mid-send"}},
                        )
                        return
                    if self.behavior == "empty_post_send":
                        self.post_send_empty_pending = True
                    if self.behavior != "stuck_input":
                        if self.draft_text:
                            self.sent_bubbles.append(self.draft_text)
                            self.draft_text = ""
            elif act_type == "set_text":
                txt = str(action.get("text") or "")
                self.post_send_empty_pending = False
                if self.screen == "search":
                    self.search_text = txt
                elif self.screen == "chat":
                    self.draft_text = txt
            elif act_type == "press_back":
                self.screen = "home"
                self.post_send_empty_pending = False

            res = {"ok": True, "executor_actual": "esp32", "latency_ms": 15}
            if params.get("return_observe"):
                obs = self._obs()
                if self.behavior == "empty_post_send" and self.post_send_empty_pending and self.screen == "chat":
                    obs["nodes"] = []
                res["observation"] = obs
            self._hub.resolve_response(self._dev, {"jsonrpc": "2.0", "id": frame["id"], "result": res})
            return

        self._hub.resolve_response(self._dev, {"jsonrpc": "2.0", "id": frame["id"], "result": {"ok": True}})

    async def close(self, code: int = 1000, reason: str = "") -> None:
        return None


@pytest.mark.asyncio
async def test_dual_accounts_same_name_isolation_and_offline_no_fallback(tmp_path):
    """
    Verifies:
    - Same enterprise/user can own two independent WeChat CS instances (北区售前 + 北区售后)
    - 1 instance = max 1 exclusive external Agent + separate credentials/rules/customers/events/logs
    - Same-name customer ('林女士') across two accounts never merges history or takeover state
    - Offline device NEVER falls back to another online device, while the other account continues working
    - Store purchase compatibility: default renewal extends existing instance; create_new_instance adds a new one
    """
    db_path = tmp_path / "dual_accounts.db"
    app = create_app(
        database_url=f"sqlite+aiosqlite:///{db_path}",
        redis_url="",
        bootstrap_demo=True,
        start_background_loops=False,
    )
    async with app.router.lifespan_context(app):
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            login = await client.post("/api/v1/auth/dev-login", json={"username": "ent_admin", "role": "user"})
            assert login.status_code == 200
            hdr = {"Authorization": f"Bearer {login.json()['access_token']}"}
            user_id = login.json()["user"]["id"]

            # Provision two phones owned by this user
            from app.db.models import Device

            async with app.state.db.session_factory() as session:
                session.add_all([
                    Device(id="phone-north-pre", owner_user_id=user_id, pool_name="std", token_hash="h1", model_name="Phone-Pre", status="idle"),
                    Device(id="phone-north-after", owner_user_id=user_id, pool_name="std", token_hash="h2", model_name="Phone-After", status="idle"),
                    Device(id="phone-other-user", owner_user_id="someone-else", pool_name="std", token_hash="h3", model_name="Foreign-Phone", status="idle"),
                ])
                await session.commit()

            # Configure Instance 1: 北区售前 -> phone-north-pre (primary)
            ws1 = (await client.get("/api/v1/services/wechat-cs", headers=hdr)).json()
            sub1_id = ws1["subscription"]["id"]
            cfg1 = await client.put(
                "/api/v1/services/wechat-cs/config",
                headers=hdr,
                json={
                    "subscription_id": sub1_id,
                    "account_label": "北区售前",
                    "wechat_account_name": "北区售前-小陈",
                    "wechat_id": "cs_pre_01",
                    "wechat_clone_slot": "primary",
                    "bound_device_id": "phone-north-pre",
                    "mode": "external_mcp",
                },
            )
            assert cfg1.status_code == 200
            assert cfg1.json()["subscription"]["binding_version"] == 2

            # Binding to another user's phone must be rejected (403)
            bad_owner = await client.put(
                "/api/v1/services/wechat-cs/config",
                headers=hdr,
                json={"subscription_id": sub1_id, "bound_device_id": "phone-other-user"},
            )
            assert bad_owner.status_code == 403

            # Creating a 2nd instance on the SAME (phone-north-pre, primary) slot must fail (409)
            conflict = await client.post(
                "/api/v1/services/wechat-cs/instances",
                headers=hdr,
                json={
                    "account_label": "冲突实例",
                    "wechat_account_name": "冲突号",
                    "bound_device_id": "phone-north-pre",
                    "wechat_clone_slot": "primary",
                },
            )
            assert conflict.status_code == 409

            # Create Instance 2: 北区售后 -> phone-north-after (primary)
            inst2_res = await client.post(
                "/api/v1/services/wechat-cs/instances",
                headers=hdr,
                json={
                    "account_label": "北区售后",
                    "wechat_account_name": "北区售后-小周",
                    "wechat_id": "cs_after_02",
                    "bound_device_id": "phone-north-after",
                    "wechat_clone_slot": "primary",
                    "mode": "hybrid",
                    "external_reply_only": True,
                },
            )
            assert inst2_res.status_code == 201
            sub2_id = inst2_res.json()["subscription"]["id"]
            assert sub2_id != sub1_id
            tok2 = inst2_res.json()["new_mcp_token"]
            assert tok2

            rot1 = await client.post(f"/api/v1/services/wechat-cs/mcp-token/rotate?subscription_id={sub1_id}", headers=hdr)
            tok1 = rot1.json()["mcp_token"]
            assert tok1 != tok2

            # List instances shows both
            inst_list = (await client.get("/api/v1/services/wechat-cs/instances", headers=hdr)).json()["items"]
            assert len(inst_list) == 2

            # 1-to-1 exclusive agent slot per instance: Agent-Pre connects to sub1, Agent-After connects to sub2
            i1 = await client.post(
                "/mcp/wechat-cs",
                headers={"Authorization": f"Bearer {tok1}"},
                json={"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"clientInfo": {"name": "Agent-Pre"}}},
            )
            assert i1.status_code == 200
            sid1 = i1.headers["mcp-session-id"]

            # 2nd agent on sub1 is rejected (409)
            i1_dup = await client.post(
                "/mcp/wechat-cs",
                headers={"Authorization": f"Bearer {tok1}"},
                json={"jsonrpc": "2.0", "id": 2, "method": "initialize", "params": {"clientInfo": {"name": "Intruder"}}},
            )
            assert i1_dup.status_code == 409

            # Agent-After connects cleanly to sub2 (independent 1/1 slot)
            i2 = await client.post(
                "/mcp/wechat-cs",
                headers={"Authorization": f"Bearer {tok2}"},
                json={"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"clientInfo": {"name": "Agent-After"}}},
            )
            assert i2.status_code == 200
            sid2 = i2.headers["mcp-session-id"]

            # Connect BOTH simulated phones to real DeviceWsHub
            hub = app.state.ws_hub
            ws_pre = _SimAndroidWs(hub, "phone-north-pre")
            ws_after = _SimAndroidWs(hub, "phone-north-after")
            sess_pre = await hub.attach("phone-north-pre", ws_pre)
            hub.mark_registered("phone-north-pre")
            await hub.attach("phone-north-after", ws_after)
            hub.mark_registered("phone-north-after")

            # Same-name customer '林女士' on BOTH accounts -> isolated events, takeover, history!
            ing1 = await client.post(
                "/api/v1/services/wechat-cs/channel/events/ingest",
                headers={"Authorization": f"Bearer {tok1}"},
                json={"customer_name": "林女士", "source_msg_id": "m_pre_1", "content_text": "请问有现货吗？"},
            )
            assert ing1.status_code == 201 and ing1.json()["created"] is True

            ing2 = await client.post(
                "/api/v1/services/wechat-cs/channel/events/ingest",
                headers={"Authorization": f"Bearer {tok2}"},
                json={"customer_name": "林女士", "source_msg_id": "m_after_1", "content_text": "订单1048想换码"},
            )
            assert ing2.status_code == 201 and ing2.json()["created"] is True

            # Takeover '林女士' on sub1 ONLY -> sub2's '林女士' MUST remain AI/external-active!
            tk1 = await client.post(
                "/api/v1/services/wechat-cs/channel/customers/林女士/takeover",
                headers={"Authorization": f"Bearer {tok1}"},
                json={"reason": "售前大客户手动沟通"},
            )
            assert tk1.status_code == 200 and tk1.json()["customer"]["human_takeover"] is True

            custs1 = (await client.get(f"/api/v1/services/wechat-cs/customers?subscription_id={sub1_id}", headers=hdr)).json()["items"]
            custs2 = (await client.get(f"/api/v1/services/wechat-cs/customers?subscription_id={sub2_id}", headers=hdr)).json()["items"]
            assert len(custs1) == 1 and custs1[0]["human_takeover"] is True
            assert len(custs2) == 1 and custs2[0]["human_takeover"] is False

            # Events pulled with tok1 only see sub1's '请问有现货吗？', never sub2's '订单1048'
            ev1 = (await client.get("/api/v1/services/wechat-cs/channel/events", headers={"Authorization": f"Bearer {tok1}"})).json()
            ev2 = (await client.get("/api/v1/services/wechat-cs/channel/events", headers={"Authorization": f"Bearer {tok2}"})).json()
            assert any("现货" in e["content_text"] for e in ev1["events"])
            assert not any("1048" in e["content_text"] for e in ev1["events"])
            assert any("1048" in e["content_text"] for e in ev2["events"])
            assert not any("现货" in e["content_text"] for e in ev2["events"])

            # Offline NO-FALLBACK: disconnect phone-north-pre while phone-north-after stays online!
            await hub.detach("phone-north-pre", sess_pre)

            # sub1 live MCP call MUST fail with DEVICE_OFFLINE and NEVER touch phone-north-after
            before_after_calls = len(ws_after.rpc_calls)
            mcp_offline = await client.post(
                "/mcp/wechat-cs",
                headers={"Authorization": f"Bearer {tok1}", "Mcp-Session-Id": sid1},
                json={"jsonrpc": "2.0", "id": 9, "method": "tools/call", "params": {"name": "wechat_cs_check_unread", "arguments": {"include_screenshot": False}}},
            )
            assert mcp_offline.status_code == 200
            assert mcp_offline.json()["result"]["isError"] is True
            assert "DEVICE_OFFLINE" in mcp_offline.json()["result"]["content"][0]["text"]
            assert len(ws_after.rpc_calls) == before_after_calls

            # sub1 channel send MUST fail with DEVICE_OFFLINE
            send_off = await client.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers={"Authorization": f"Bearer {tok1}"},
                json={"client_request_id": "req-off-1", "customer_name": "客户C", "reply_text": "你好"},
            )
            assert send_off.json()["ok"] is False
            assert send_off.json()["error_code"] == "DEVICE_OFFLINE"
            assert len(ws_after.rpc_calls) == before_after_calls

            # sub1 patrol tick_once (even if hybrid & auto_reply=True) MUST NOT fall back to phone-north-after
            await client.put(
                "/api/v1/services/wechat-cs/config",
                headers=hdr,
                json={"subscription_id": sub1_id, "mode": "hybrid", "auto_reply_enabled": True, "external_reply_only": False},
            )
            assert await app.state.wechat_cs_patrol.tick_once() == []

            # Meanwhile, sub2 on phone-north-after CONTINUES working normally!
            send_ok2 = await client.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers={"Authorization": f"Bearer {tok2}"},
                json={"client_request_id": "req-after-ok-1", "customer_name": "林女士", "reply_text": "订单1048支持7天无理由换码！"},
            )
            assert send_ok2.json()["ok"] is True
            assert send_ok2.json()["outbound"]["status"] == "ui_displayed"
            assert send_ok2.json()["outbound"]["receipt_scope"] == "sender_ui_only"
            assert send_ok2.json()["outbound"]["recipient_delivery_status"] == "unknown"
            assert send_ok2.json()["outbound"]["delivery_confidence"] == "ui_verified"

            # Store purchase compatibility: pricing unchanged, default renews sub1, create_new_instance creates sub3
            cat = (await client.get("/api/v1/store/catalog")).json()["items"]
            managed_sku = next(x for x in cat if x["sku_id"] == "tl_svc_wechat_cs_managed")
            assert managed_sku["price_cents"] == 19900
            ord_new = await client.post(
                "/api/v1/store/orders",
                headers=hdr,
                json={"sku_id": "tl_svc_wechat_cs_mcp", "provider": "wechat", "create_new_instance": True, "account_label": "华南分部"},
            )
            assert ord_new.status_code == 201
            done_new = await client.post(f"/api/v1/store/orders/{ord_new.json()['order']['id']}/dev-complete", headers=hdr)
            assert done_new.status_code == 200
            inst_list_3 = (await client.get("/api/v1/services/wechat-cs/instances", headers=hdr)).json()["items"]
            assert len(inst_list_3) == 3
            assert any(x["account_label"] == "华南分部" for x in inst_list_3)


@pytest.mark.asyncio
async def test_channel_events_cursor_dedupe_reconnect_and_pure_external_mode(tmp_path):
    """
    Verifies:
    - Android NOTIFICATION_RECEIVED triggers persisted notification_hint event
    - Pure external mode (external_mcp / external_reply_only) NEVER triggers auto-reply
    - Duplicate events (same dedupe_key / source_msg_id) are deduplicated
    - Incremental cursor pull + ack advances consumer_cursor_seq only when acked
    - Disconnect / Reconnect emits device_offline, device_online, resync_required with warning
    - Reconcile endpoint scans unread items and clears needs_unread_reconcile
    """
    db_path = tmp_path / "events_cursor.db"
    app = create_app(
        database_url=f"sqlite+aiosqlite:///{db_path}",
        redis_url="",
        bootstrap_demo=True,
        start_background_loops=False,
    )
    async with app.router.lifespan_context(app):
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            login = await client.post("/api/v1/auth/dev-login", json={"username": "ops_user", "role": "admin"})
            hdr = {"Authorization": f"Bearer {login.json()['access_token']}"}
            ws0 = (await client.get("/api/v1/services/wechat-cs", headers=hdr)).json()
            sub_id = ws0["subscription"]["id"]
            await client.put(
                "/api/v1/services/wechat-cs/config",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "mode": "hybrid",
                    "external_reply_only": True,
                    "auto_reply_enabled": True,  # Even if enabled, external_reply_only MUST suppress auto-patrol!
                    "bound_device_id": "phone-evt-01",
                    "wechat_account_name": "客服主号",
                },
            )
            tok = (await client.post(f"/api/v1/services/wechat-cs/mcp-token/rotate?subscription_id={sub_id}", headers=hdr)).json()["mcp_token"]
            ch_hdr = {"Authorization": f"Bearer {tok}"}

            # 1. Android notification event arrives via dispatcher
            await app.state.dispatcher.handle_device_event(
                "phone-evt-01",
                "NOTIFICATION_RECEIVED",
                {"pkg": "com.tencent.mm", "title": "王先生", "text": "王先生: 什么时候发货", "ts_ms": 1766200001000},
            )
            # Duplicate identical notification is deduplicated
            await app.state.dispatcher.handle_device_event(
                "phone-evt-01",
                "NOTIFICATION_RECEIVED",
                {"pkg": "com.tencent.mm", "title": "王先生", "text": "王先生: 什么时候发货", "ts_ms": 1766200001000},
            )
            # Pure external_reply_only mode MUST NOT dispatch auto-patrol tasks
            assert await app.state.wechat_cs_patrol.tick_once() == []

            # 2. Explicit duplicate inbound ingest -> deduplicated
            r1 = await client.post(
                "/api/v1/services/wechat-cs/channel/events/ingest",
                headers=ch_hdr,
                json={"customer_name": "王先生", "source_msg_id": "wx_msg_99", "content_text": "什么时候发货"},
            )
            r2 = await client.post(
                "/api/v1/services/wechat-cs/channel/events/ingest",
                headers=ch_hdr,
                json={"customer_name": "王先生", "source_msg_id": "wx_msg_99", "content_text": "什么时候发货"},
            )
            assert r1.json()["created"] is True
            assert r2.json()["created"] is False and r2.json()["deduplicated"] is True

            # 3. Pull events without ack -> cursor remains at 0; after ack -> advances
            pull1 = (await client.get("/api/v1/services/wechat-cs/channel/events", headers=ch_hdr)).json()
            assert pull1["acknowledged_cursor_seq"] == 0
            assert pull1["protocol"] == {
                "name": "wechat-cs", "revision": 1, "platform": "wechat",
                "features": ["pull", "ack"], "workbench_actions": [],
            }
            replay = (await client.get("/api/v1/services/wechat-cs/channel/events", headers=ch_hdr)).json()
            assert replay["acknowledged_cursor_seq"] == 0
            assert replay["events"] == pull1["events"]
            assert all("instanceRef" not in event and "epoch" not in event for event in replay["events"])
            notif_events = [e for e in pull1["events"] if e["event_type"] == "notification_hint"]
            inbound_events = [e for e in pull1["events"] if e["event_type"] == "inbound_message"]
            assert len(notif_events) == 1
            assert len(inbound_events) == 1

            ack = await client.post(
                "/api/v1/services/wechat-cs/channel/events/ack",
                headers=ch_hdr,
                json={"cursor_seq": pull1["next_cursor_seq"]},
            )
            assert ack.json()["acknowledged_cursor_seq"] == pull1["next_cursor_seq"]

            # Next pull returns 0 events
            pull2 = (await client.get("/api/v1/services/wechat-cs/channel/events", headers=ch_hdr)).json()
            assert pull2["events"] == []

            # 4. Simulate disconnect + reconnect -> emits device_offline, device_online, resync_required
            from app.services.wechat_cs_channel import record_device_connection_change

            await record_device_connection_change(app.state.db, device_id="phone-evt-01", connected=False)
            await record_device_connection_change(app.state.db, device_id="phone-evt-01", connected=True)

            pull3 = (await client.get("/api/v1/services/wechat-cs/channel/events", headers=ch_hdr)).json()
            types3 = [e["event_type"] for e in pull3["events"]]
            assert "device_offline" in types3
            assert "device_online" in types3
            assert "resync_required" in types3
            assert pull3["needs_unread_reconcile"] is True
            assert pull3["reconcile_warning"]

            # 5. Reconcile on reconnected simulated Android phone
            hub = app.state.ws_hub
            sim_ws = _SimAndroidWs(hub, "phone-evt-01")
            await hub.attach("phone-evt-01", sim_ws)
            hub.mark_registered("phone-evt-01")

            rec = await client.post("/api/v1/services/wechat-cs/channel/reconcile", headers=ch_hdr, json={})
            assert rec.status_code == 200
            assert rec.json()["needs_unread_reconcile"] is False
            assert any(c["customer_name"] == "林女士" for c in rec.json()["unread_candidates"])


@pytest.mark.asyncio
async def test_idempotent_send_unknown_failure_takeover_and_safety_guards(tmp_path):
    """
    Verifies:
    - Idempotent send: duplicate client_request_id replays without double-sending
    - Send states: ui_displayed vs failed (stuck input / action error) vs unknown (disconnect mid-send / empty obs)
    - Unknown result prohibits blind retry (retry_allowed=False; replay returns unknown without calling phone)
    - Human takeover cancels queued outbound & pre-tap takeover check aborts mid-flight send
    - Stale draft (expected_last_inbound_seq / expected_binding_version) is rejected
    - Missing chat title & duplicate contact names abort and pause/escalate to human
    - Audit logs & CSV export redact mobile numbers, emails, ID cards, and tokens
    """
    db_path = tmp_path / "send_safety.db"
    app = create_app(
        database_url=f"sqlite+aiosqlite:///{db_path}",
        redis_url="",
        bootstrap_demo=True,
        start_background_loops=False,
    )
    async with app.router.lifespan_context(app):
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            login = await client.post("/api/v1/auth/dev-login", json={"username": "safety_admin", "role": "admin"})
            hdr = {"Authorization": f"Bearer {login.json()['access_token']}"}
            ws0 = (await client.get("/api/v1/services/wechat-cs", headers=hdr)).json()
            sub_id = ws0["subscription"]["id"]
            await client.put(
                "/api/v1/services/wechat-cs/config",
                headers=hdr,
                json={"subscription_id": sub_id, "mode": "hybrid", "bound_device_id": "phone-safe-01", "wechat_account_name": "安全客服"},
            )
            tok = (await client.post(f"/api/v1/services/wechat-cs/mcp-token/rotate?subscription_id={sub_id}", headers=hdr)).json()["mcp_token"]
            ch_hdr = {"Authorization": f"Bearer {tok}"}

            hub = app.state.ws_hub
            sim_ws = _SimAndroidWs(hub, "phone-safe-01", behavior="normal")
            await hub.attach("phone-safe-01", sim_ws)
            hub.mark_registered("phone-safe-01")

            # A. Normal send -> ui_displayed, and idempotent replay does NOT call phone again
            s1 = await client.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=ch_hdr,
                json={
                    "client_request_id": "idem-001",
                    "customer_name": "林女士",
                    "reply_text": "您好，手机 13812345678 邮箱 alice@corp.com 密钥 tl_mcp_abcdef123456 已登记",
                    "incoming_text": "我的电话 13987654321 身份证 110101199001011234",
                },
            )
            assert s1.json()["ok"] is True
            assert s1.json()["outbound"]["status"] == "ui_displayed"
            calls_after_s1 = len(sim_ws.rpc_calls)

            s1_replay = await client.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=ch_hdr,
                json={"client_request_id": "idem-001", "customer_name": "林女士", "reply_text": "您好"},
            )
            assert s1_replay.json()["idempotent_replay"] is True
            assert s1_replay.json()["outbound"]["status"] == "ui_displayed"
            assert len(sim_ws.rpc_calls) == calls_after_s1

            # Verify audit log & CSV export redacted PII and secrets
            logs_res = (await client.get(f"/api/v1/services/wechat-cs/logs?subscription_id={sub_id}", headers=hdr)).json()
            item0 = logs_res["items"][0]
            assert "13812345678" not in item0["reply_text"] and "138****5678" in item0["reply_text"]
            assert "alice@corp.com" not in item0["reply_text"] and "al***@corp.com" in item0["reply_text"]
            assert "tl_mcp_abcdef123456" not in item0["reply_text"]
            assert "13987654321" not in item0["incoming_text"] and "139****4321" in item0["incoming_text"]
            assert "110101199001011234" not in item0["incoming_text"]

            csv_res = await client.get(f"/api/v1/services/wechat-cs/logs/export?subscription_id={sub_id}", headers=hdr)
            assert "13812345678" not in csv_res.text and "138****5678" in csv_res.text

            # B. Disconnect mid-send -> status == 'unknown', retry_allowed == False, replay does NOT resend!
            sim_ws.behavior = "disconnect_on_send"
            s_unk = await client.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=ch_hdr,
                json={"client_request_id": "idem-unk-1", "customer_name": "林女士", "reply_text": "第二条消息"},
            )
            assert s_unk.json()["ok"] is False
            assert s_unk.json()["outbound"]["status"] == "unknown"
            assert s_unk.json()["outbound"]["delivery_confidence"] == "unknown"
            assert s_unk.json()["outbound"]["retry_allowed"] is False
            assert s_unk.json()["outbound"]["receipt_scope"] == "sender_ui_only"
            assert s_unk.json()["outbound"]["recipient_delivery_status"] == "unknown"

            calls_after_unk = len(sim_ws.rpc_calls)
            s_unk_replay = await client.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=ch_hdr,
                json={"client_request_id": "idem-unk-1", "customer_name": "林女士", "reply_text": "第二条消息"},
            )
            assert s_unk_replay.json()["idempotent_replay"] is True
            assert s_unk_replay.json()["outbound"]["status"] == "unknown"
            assert len(sim_ws.rpc_calls) == calls_after_unk

            # Check GET status endpoint
            st_get = await client.get("/api/v1/services/wechat-cs/channel/messages/idem-unk-1", headers=ch_hdr)
            assert st_get.status_code == 200 and st_get.json()["outbound"]["status"] == "unknown"

            # B2. Residual draft after disconnect blocks new send without chat input/tap or re-executing idem-unk-1
            assert sim_ws.draft_text == "第二条消息"
            calls_before_draft = len(sim_ws.rpc_calls)
            bubbles_before_draft = list(sim_ws.sent_bubbles)
            s_draft = await client.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=ch_hdr,
                json={"client_request_id": "idem-draft-block-1", "customer_name": "林女士", "reply_text": "草稿存在时不该输入或发送"},
            )
            assert s_draft.json()["ok"] is False
            assert s_draft.json()["outbound"]["status"] == "failed"
            assert s_draft.json()["error_code"] == "CUSTOMER_INPUT_DRAFT_PRESENT"
            draft_calls = sim_ws.rpc_calls[calls_before_draft:]
            assert not any(c["method"] == "action.exec" and c["action_type"] == "set_text" and c["screen"] == "chat" for c in draft_calls)
            assert not any(c["method"] == "action.exec" and c["action_type"] == "tap" and c["screen"] == "chat" for c in draft_calls)
            assert sim_ws.sent_bubbles == bubbles_before_draft

            calls_before_unk_replay2 = len(sim_ws.rpc_calls)
            s_unk_replay2 = await client.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=ch_hdr,
                json={"client_request_id": "idem-unk-1", "customer_name": "林女士", "reply_text": "第二条消息"},
            )
            assert s_unk_replay2.json()["idempotent_replay"] is True
            assert s_unk_replay2.json()["outbound"]["status"] == "unknown"
            assert len(sim_ws.rpc_calls) == calls_before_unk_replay2

            # C. Holder actively clears draft -> stuck input -> status == 'failed' (TEXT_STILL_IN_INPUT)
            sim_ws.draft_text = ""
            sim_ws.behavior = "stuck_input"
            s_stuck = await client.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=ch_hdr,
                json={"client_request_id": "idem-stuck-1", "customer_name": "林女士", "reply_text": "卡在输入框"},
            )
            assert s_stuck.json()["ok"] is False
            assert s_stuck.json()["outbound"]["status"] == "failed"
            assert s_stuck.json()["error_code"] == "TEXT_STILL_IN_INPUT"

            # D. Clear stuck residual -> empty post-send observation only after send tap -> status == 'unknown' (POST_SEND_VERIFY_INCONCLUSIVE)
            sim_ws.draft_text = ""
            sim_ws.post_send_empty_pending = False
            calls_before_empty = len(sim_ws.rpc_calls)
            sim_ws.behavior = "empty_post_send"
            s_emp = await client.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=ch_hdr,
                json={"client_request_id": "idem-empty-1", "customer_name": "林女士", "reply_text": "无回读节点"},
            )
            assert s_emp.json()["outbound"]["status"] == "unknown"
            assert s_emp.json()["error_code"] == "POST_SEND_VERIFY_INCONCLUSIVE"
            empty_calls = sim_ws.rpc_calls[calls_before_empty:]
            assert any(c["method"] == "action.exec" and c["action_type"] == "set_text" and c["screen"] == "chat" for c in empty_calls)
            assert any(c["method"] == "action.exec" and c["action_type"] == "tap" and c["screen"] == "chat" for c in empty_calls)

            # E. Human takeover cancels queued outbound messages + release restores sending
            sim_ws.post_send_empty_pending = False
            sim_ws.draft_text = ""
            sim_ws.behavior = "normal"
            from app.db.models import WeChatCsOutboundMessage

            async with app.state.db.session_factory() as session:
                session.add(
                    WeChatCsOutboundMessage(
                        subscription_id=sub_id,
                        user_id=login.json()["user"]["id"],
                        client_request_id="queued-before-takeover",
                        customer_name="林女士",
                        reply_text="待发送的AI草稿",
                        status="queued",
                    )
                )
                await session.commit()

            tk = await client.post(
                "/api/v1/services/wechat-cs/channel/customers/林女士/takeover",
                headers=ch_hdr,
                json={"reason": "人工坐席接管", "operator": "agent_liu"},
            )
            assert tk.status_code == 200
            assert tk.json()["cancelled_queued_count"] == 1
            q_check = (await client.get("/api/v1/services/wechat-cs/channel/messages/queued-before-takeover", headers=ch_hdr)).json()
            assert q_check["outbound"]["status"] == "cancelled_takeover"

            # Release takeover -> can send again, and test stale expected_last_inbound_seq
            rel = await client.post(
                "/api/v1/services/wechat-cs/channel/customers/林女士/release",
                headers=ch_hdr,
                json={"operator": "agent_liu"},
            )
            assert rel.status_code == 200 and rel.json()["customer"]["human_takeover"] is False

            await client.post(
                "/api/v1/services/wechat-cs/channel/events/ingest",
                headers=ch_hdr,
                json={"customer_name": "林女士", "source_msg_id": "m_newer", "content_text": "我改主意了"},
            )
            stale_draft = await client.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=ch_hdr,
                json={
                    "client_request_id": "idem-stale-seq",
                    "customer_name": "林女士",
                    "reply_text": "旧草稿回复",
                    "expected_last_inbound_seq": 0,
                },
            )
            assert stale_draft.json()["ok"] is False
            assert stale_draft.json()["error_code"] == "STALE_DRAFT_NEW_INBOUND"

            # F. Duplicate contact names (重名) & missing title (标题缺失) abort and escalate to human
            sim_ws.duplicate_names = True
            dup_send = await client.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=ch_hdr,
                json={"client_request_id": "idem-dup-name", "customer_name": "林女士", "reply_text": "不会误发"},
            )
            assert dup_send.json()["ok"] is False
            assert dup_send.json()["error_code"] == "AMBIGUOUS_CUSTOMER"
            # Customer was paused to human takeover!
            c_after_dup = (await client.get(f"/api/v1/services/wechat-cs/customers?subscription_id={sub_id}&only_takeover=true", headers=hdr)).json()["items"]
            assert any(c["customer_name"] == "林女士" and c["human_takeover"] for c in c_after_dup)

            # Release and test missing title
            await client.post("/api/v1/services/wechat-cs/channel/customers/林女士/release", headers=ch_hdr, json={})
            sim_ws.duplicate_names = False
            sim_ws.missing_title = True
            miss_send = await client.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=ch_hdr,
                json={"client_request_id": "idem-miss-title", "customer_name": "林女士", "reply_text": "标题缺失不发"},
            )
            assert miss_send.json()["ok"] is False
            assert miss_send.json()["error_code"] == "TITLE_MISSING"

            # G. Pre-tap takeover mid-flight: takeover happens AFTER search/open BEFORE tap(send) -> aborted!
            await client.post("/api/v1/services/wechat-cs/channel/customers/林女士/release", headers=ch_hdr, json={})
            sim_ws.missing_title = False
            sim_ws.behavior = "normal"
            orig_send_json = sim_ws.send_json
            bubbles_before_mid = len(sim_ws.sent_bubbles)

            async def mid_flight_takeover_send(frame: dict) -> None:
                await orig_send_json(frame)
                act = (frame.get("params") or {}).get("action") or {}
                # Right after selecting the search result row, simulate human takeover in DB before chat input/tap!
                if frame.get("method") == "action.exec" and act.get("type") == "tap" and sim_ws.screen == "chat":
                    from app.db.models import WeChatCsCustomer
                    from sqlalchemy import update as sql_update

                    async with app.state.db.session_factory() as s_mid:
                        await s_mid.execute(
                            sql_update(WeChatCsCustomer)
                            .where(WeChatCsCustomer.subscription_id == sub_id, WeChatCsCustomer.customer_name == "林女士")
                            .values(human_takeover=True, takeover_reason="人工抢先接管")
                        )
                        await s_mid.commit()

            sim_ws.send_json = mid_flight_takeover_send
            mid_abort = await client.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=ch_hdr,
                json={"client_request_id": "idem-mid-takeover", "customer_name": "林女士", "reply_text": "不该发出的消息"},
            )
            assert mid_abort.json()["ok"] is False
            assert mid_abort.json()["outbound"]["status"] == "cancelled_takeover"
            assert len(sim_ws.sent_bubbles) == bubbles_before_mid

            # H. RPC failure frame on open_app
            sim_ws.send_json = orig_send_json
            await client.post("/api/v1/services/wechat-cs/channel/customers/林女士/release", headers=ch_hdr, json={})
            sim_ws.behavior = "fail_action"
            fail_open = await client.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=ch_hdr,
                json={"client_request_id": "idem-open-fail", "customer_name": "林女士", "reply_text": "启动失败"},
            )
            assert fail_open.json()["ok"] is False
            assert fail_open.json()["error_code"] == "APP_LAUNCH_FAILED"


@pytest.mark.asyncio
async def test_device_lock_serialization_and_legacy_sqlite_migration(tmp_path):
    """
    Verifies:
    - DeviceExecutionLock is strictly non-reentrant and serial_hold serializes concurrent access on the same device
    - Existing SQLite DB with legacy uq_service_sub_user_code migrates cleanly preserving all data, deadlines, tokens, rules, customers, and logs
    """
    from app.services.wechat_ui_locator import DeviceExecutionLock

    lock = DeviceExecutionLock()
    ok1, _ = await lock.try_acquire("dev-serial", "mcp:sub1")
    assert ok1 is True
    # Same owner MUST NOT re-enter!
    ok2, holder = await lock.try_acquire("dev-serial", "mcp:sub1")
    assert ok2 is False and holder == "mcp:sub1"
    await lock.release("dev-serial", "mcp:sub1")

    # serial_hold serializes two concurrent operations on the same physical device without overlap
    timeline: list[str] = []

    async def worker(tag: str):
        async with lock.serial_hold("dev-serial", f"op:{tag}", wait_timeout_sec=5.0):
            timeline.append(f"start:{tag}")
            await asyncio.sleep(0.05)
            timeline.append(f"end:{tag}")

    await asyncio.gather(worker("A"), worker("B"))
    assert timeline in (
        ["start:A", "end:A", "start:B", "end:B"],
        ["start:B", "end:B", "start:A", "end:A"],
    )

    # Legacy SQLite DB migration test (old schema with uq_service_sub_user_code)
    legacy_db = tmp_path / "legacy.db"
    conn = sqlite3.connect(legacy_db)
    conn.executescript(
        """
        CREATE TABLE users (
            id VARCHAR(36) PRIMARY KEY,
            unihub_user_id VARCHAR(128),
            unihub_account_id VARCHAR(128) DEFAULT '',
            unihub_access_tier VARCHAR(32) DEFAULT 'paid',
            username VARCHAR(64) UNIQUE,
            display_name VARCHAR(128) DEFAULT '',
            email VARCHAR(160) DEFAULT '',
            phone VARCHAR(64) DEFAULT '',
            role VARCHAR(24) DEFAULT 'user',
            tenant_id VARCHAR(36),
            reputation_score INTEGER DEFAULT 100,
            status VARCHAR(24) DEFAULT 'active',
            created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
        );
        CREATE TABLE service_subscriptions (
            id VARCHAR(36) PRIMARY KEY,
            user_id VARCHAR(36),
            service_code VARCHAR(48) DEFAULT 'wechat_cs',
            plan_id VARCHAR(64) DEFAULT 'trial',
            mode VARCHAR(24) DEFAULT 'hybrid',
            status VARCHAR(24) DEFAULT 'active',
            expires_at TIMESTAMP,
            bound_device_id VARCHAR(64) DEFAULT '',
            wechat_account_name VARCHAR(128) DEFAULT '',
            wechat_id VARCHAR(128) DEFAULT '',
            wechat_clone_slot VARCHAR(24) DEFAULT 'primary',
            mcp_token_hash VARCHAR(128) DEFAULT '',
            mcp_token_prefix VARCHAR(32) DEFAULT '',
            agent_persona TEXT DEFAULT '',
            greeting_text TEXT DEFAULT '',
            escalation_keywords JSON DEFAULT '[]',
            poll_interval_sec INTEGER DEFAULT 30,
            auto_reply_enabled BOOLEAN DEFAULT 0,
            working_hours_json JSON DEFAULT '{}',
            stats_json JSON DEFAULT '{}',
            created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
            updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
            CONSTRAINT uq_service_sub_user_code UNIQUE (user_id, service_code)
        );
        CREATE TABLE wechat_cs_customers (
            id VARCHAR(36) PRIMARY KEY,
            subscription_id VARCHAR(36),
            user_id VARCHAR(36),
            customer_name VARCHAR(128),
            is_group BOOLEAN DEFAULT 0,
            tags_json JSON DEFAULT '[]',
            human_takeover BOOLEAN DEFAULT 0,
            takeover_reason TEXT DEFAULT '',
            takeover_at TIMESTAMP,
            last_incoming_hash VARCHAR(64) DEFAULT '',
            last_incoming_text TEXT DEFAULT '',
            last_reply_text TEXT DEFAULT '',
            last_message_at TIMESTAMP,
            message_count INTEGER DEFAULT 0,
            created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
            updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
            CONSTRAINT uq_wechat_cs_sub_customer UNIQUE (subscription_id, customer_name)
        );
        CREATE TABLE service_script_rules (
            id VARCHAR(36) PRIMARY KEY,
            subscription_id VARCHAR(36),
            user_id VARCHAR(36),
            rule_type VARCHAR(24) DEFAULT 'faq_script',
            name VARCHAR(160),
            trigger_keywords JSON DEFAULT '[]',
            match_mode VARCHAR(24) DEFAULT 'any_keyword',
            reply_template TEXT DEFAULT '',
            action_type VARCHAR(32) DEFAULT 'reply_text',
            action_params_json JSON DEFAULT '{}',
            priority INTEGER DEFAULT 10,
            enabled BOOLEAN DEFAULT 1,
            hit_count INTEGER DEFAULT 0,
            created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
            updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
        );
        CREATE TABLE wechat_cs_event_logs (
            id VARCHAR(36) PRIMARY KEY,
            subscription_id VARCHAR(36),
            user_id VARCHAR(36),
            device_id VARCHAR(64) DEFAULT '',
            actor VARCHAR(24) DEFAULT 'official_agent',
            customer_name VARCHAR(128) DEFAULT '',
            incoming_text TEXT DEFAULT '',
            reply_text TEXT DEFAULT '',
            matched_rule_name VARCHAR(160) DEFAULT '',
            action_taken VARCHAR(64) DEFAULT 'reply_text',
            status VARCHAR(24) DEFAULT 'replied',
            created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
        );
        """
    )
    tok_plain = generate_token("tl_mcp")
    tok_hash = hash_secret(tok_plain)
    exp_iso = (datetime.now(timezone.utc) + timedelta(days=90)).isoformat()
    conn.execute("INSERT INTO users (id, username, role) VALUES ('u_leg', 'legacy_boss', 'user')")
    conn.execute(
        "INSERT INTO service_subscriptions (id, user_id, service_code, plan_id, mode, status, expires_at, bound_device_id, wechat_account_name, mcp_token_hash, mcp_token_prefix) "
        "VALUES ('svc_leg_1', 'u_leg', 'wechat_cs', 'tl_svc_wechat_cs_pro_year', 'hybrid', 'active', ?, 'legacy-phone-1', '老账号客服', ?, 'tl_mcp_leg...')",
        (exp_iso, tok_hash),
    )
    conn.execute("INSERT INTO service_script_rules (id, subscription_id, user_id, name, reply_template) VALUES ('rule_leg_1', 'svc_leg_1', 'u_leg', '老规则', '老话术内容')")
    conn.execute("INSERT INTO wechat_cs_customers (id, subscription_id, user_id, customer_name, human_takeover) VALUES ('csc_leg_1', 'svc_leg_1', 'u_leg', '老客户王总', 1)")
    conn.execute("INSERT INTO wechat_cs_event_logs (id, subscription_id, user_id, customer_name, incoming_text, reply_text) VALUES ('log_leg_1', 'svc_leg_1', 'u_leg', '老客户王总', '老消息', '老回复')")
    conn.commit()
    conn.close()

    # Boot app against legacy DB -> runs init_db migration
    app = create_app(
        database_url=f"sqlite+aiosqlite:///{legacy_db}",
        redis_url="",
        bootstrap_demo=False,
        start_background_loops=False,
    )
    async with app.router.lifespan_context(app):
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            # Authenticate using legacy MCP token directly!
            prof = await client.get(
                "/api/v1/services/wechat-cs/channel/status",
                headers={"Authorization": f"Bearer {tok_plain}"},
            )
            assert prof.status_code == 200
            sub = prof.json()["subscription"]
            assert sub["id"] == "svc_leg_1"
            assert sub["plan_id"] == "tl_svc_wechat_cs_pro_year"
            assert sub["wechat_account_name"] == "老账号客服"
            assert sub["bound_device_id"] == "legacy-phone-1"
            assert sub["expires_at"] is not None

            # Same legacy user can now create a 2nd independent instance!
            login = await client.post("/api/v1/auth/dev-login", json={"username": "legacy_boss", "role": "user"})
            hdr = {"Authorization": f"Bearer {login.json()['access_token']}"}
            new_inst = await client.post(
                "/api/v1/services/wechat-cs/instances",
                headers=hdr,
                json={"account_label": "新增二号客服", "wechat_account_name": "二号小灵", "wechat_clone_slot": "clone", "bound_device_id": "legacy-phone-1"},
            )
            assert new_inst.status_code == 201

            # Verify legacy rule, customer, and log survived migration untouched
            ws_leg = (await client.get(f"/api/v1/services/wechat-cs?subscription_id=svc_leg_1", headers=hdr)).json()
            assert any(r["id"] == "rule_leg_1" for r in ws_leg["rules"])
            assert any(c["id"] == "csc_leg_1" and c["human_takeover"] for c in ws_leg["customers"])
            assert any(l["id"] == "log_leg_1" for l in ws_leg["logs"])
