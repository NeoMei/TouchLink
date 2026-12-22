from __future__ import annotations

import asyncio
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any

import pytest
from httpx import ASGITransport, AsyncClient
from sqlalchemy import select

from app.core.security import hash_secret
from app.db.models import Device, ServiceSubscription, WeChatCsInboundEvent
from app.main import create_app
from app.services.wechat_cs_channel import evaluate_subscription_wechat_login_state
from app.services.wechat_ui_locator import device_exec_lock


class _TraceReconcileWs:
    """Fake WebSocket endpoint attached to REAL DeviceWsHub that records exact RPC call sequences."""

    def __init__(self, hub, device_id: str) -> None:
        self._hub = hub
        self._dev = device_id
        self.rpc_trace: list[dict[str, Any]] = []
        self.observe_purposes: list[Any] = []
        self.mode: str = "valid_primary_home"
        self.on_rpc_hook = None
        self.open_triggers_chooser = False
        self.chooser_tap_done = False
        self.post_open_mode: str = "valid_primary_home"

    def _obs(self) -> dict[str, Any]:
        if self.mode == "valid_primary_home":
            return {
                "pkg": "com.tencent.mm",
                "screen_w": 1080,
                "screen_h": 2400,
                "active_clone_slot": "primary",
                "android_user_id": 0,
                "nodes": [
                    {"cls": "android.widget.TextView", "text": "搜索", "bounds": [780, 40, 860, 100]},
                    {"cls": "android.widget.TextView", "text": "孙女士 未读 请问有现货吗", "bounds": [80, 220, 920, 300]},
                    {"cls": "android.widget.TextView", "text": "微信", "bounds": [50, 920, 200, 980]},
                    {"cls": "android.widget.TextView", "text": "通讯录", "bounds": [300, 920, 450, 980]},
                ],
            }
        if self.mode == "non_wechat_launcher":
            return {
                "pkg": "com.android.launcher",
                "screen_w": 1080,
                "screen_h": 2400,
                "active_clone_slot": "primary",
                "nodes": [
                    {"cls": "android.widget.TextView", "text": "设置", "bounds": [120, 320, 240, 420]},
                    {"cls": "android.widget.TextView", "text": "电话", "bounds": [320, 320, 440, 420]},
                ],
            }
        if self.mode == "chooser_after_open":
            return {
                "pkg": "android",
                "screen_w": 1080,
                "screen_h": 2400,
                "nodes": [
                    {"cls": "android.widget.TextView", "text": "请选择要打开的应用", "bounds": [200, 250, 880, 310]},
                    {"cls": "android.widget.TextView", "text": "微信", "bounds": [220, 800, 380, 860]},
                    {"cls": "android.widget.TextView", "text": "微信分身", "bounds": [620, 800, 820, 860]},
                ],
            }
        if self.mode == "foreground_chooser_wechat_pkg":
            return {
                "pkg": "com.tencent.mm",
                "screen_w": 1080,
                "screen_h": 2400,
                "active_clone_slot": "primary",
                "nodes": [
                    {"cls": "android.widget.TextView", "text": "微信", "bounds": [220, 800, 380, 860]},
                    {"cls": "android.widget.TextView", "text": "微信分身", "bounds": [620, 800, 820, 860]},
                ],
            }
        if self.mode == "wechat_empty_tree":
            return {
                "pkg": "com.tencent.mm",
                "screen_w": 1080,
                "screen_h": 2400,
                "active_clone_slot": "primary",
                "logged_in_wechat_id": "wxid_primary_real",
                "nodes": [],
            }
        if self.mode == "unknown_source_empty":
            return {
                "pkg": "",
                "screen_w": 1080,
                "screen_h": 2400,
                "nodes": [],
            }
        if self.mode == "unknown_source_nodes":
            return {
                "pkg": "",
                "screen_w": 1080,
                "screen_h": 2400,
                "nodes": [
                    {"cls": "android.widget.TextView", "text": "不明弹窗 敏感客户内容_LEAK_XYZ", "bounds": [80, 220, 920, 300]},
                ],
            }
        if self.mode == "wechat_chat_screen":
            return {
                "pkg": "com.tencent.mm",
                "screen_w": 1080,
                "screen_h": 2400,
                "active_clone_slot": "primary",
                "logged_in_wechat_id": "wxid_primary_real",
                "nodes": [
                    {"cls": "android.widget.TextView", "text": "返回", "bounds": [20, 40, 120, 110]},
                    {"cls": "android.widget.TextView", "text": "陈先生", "bounds": [300, 40, 700, 110]},
                    {"cls": "android.widget.Button", "text": "发送", "bounds": [800, 880, 960, 960]},
                ],
            }
        if self.mode == "wechat_clone_slot":
            return {
                "pkg": "com.tencent.mm",
                "screen_w": 1080,
                "screen_h": 2400,
                "active_clone_slot": "clone",
                "android_user_id": 999,
                "logged_in_wechat_id": "wxid_primary_real",
                "nodes": [
                    {"cls": "android.widget.TextView", "text": "微信", "bounds": [50, 920, 200, 980]},
                    {"cls": "android.widget.TextView", "text": "通讯录", "bounds": [300, 920, 450, 980]},
                ],
            }
        if self.mode == "wechat_wrong_account_with_secret":
            return {
                "pkg": "com.tencent.mm",
                "screen_w": 1080,
                "screen_h": 2400,
                "active_clone_slot": "primary",
                "logged_in_wechat_id": "wxid_wrong_acc",
                "logged_in_wechat_account_name": "敏感昵称_LEAK_ACC",
                "nodes": [
                    {"cls": "android.widget.TextView", "text": "敏感未读_LEAK_CUSTOMER_MSG", "bounds": [80, 220, 920, 300]},
                    {"cls": "android.widget.TextView", "text": "微信", "bounds": [50, 920, 200, 980]},
                    {"cls": "android.widget.TextView", "text": "通讯录", "bounds": [300, 920, 450, 980]},
                ],
            }
        if self.mode == "wechat_unverified_account":
            return {
                "pkg": "com.tencent.mm",
                "screen_w": 1080,
                "screen_h": 2400,
                "active_clone_slot": "primary",
                "nodes": [
                    {"cls": "android.widget.TextView", "text": "微信", "bounds": [50, 920, 200, 980]},
                    {"cls": "android.widget.TextView", "text": "通讯录", "bounds": [300, 920, 450, 980]},
                ],
            }
        if self.mode == "oplus_multiapp_resolver_title_only":
            return {
                "pkg": "com.oplus.resolver",
                "activity": "com.oplus.multiapp.OplusMultiAppResolverActivity",
                "screen_w": 1080,
                "screen_h": 2400,
                "nodes": [
                    {"cls": "android.widget.TextView", "text": "选择应用", "bounds": [180, 720, 900, 790]},
                ],
            }
        if self.mode == "contradictory_slot_user999":
            return {
                "pkg": "com.tencent.mm",
                "screen_w": 1080,
                "screen_h": 2400,
                "active_clone_slot": "primary",
                "android_user_id": 999,
                "logged_in_wechat_id": "wxid_primary_real",
                "nodes": [
                    {"cls": "android.widget.TextView", "text": "搜索", "bounds": [780, 40, 860, 100]},
                    {"cls": "android.widget.TextView", "text": "孙女士 未读 请问有现货吗", "bounds": [80, 220, 920, 300]},
                    {"cls": "android.widget.TextView", "text": "微信", "bounds": [50, 920, 200, 980]},
                    {"cls": "android.widget.TextView", "text": "通讯录", "bounds": [300, 920, 450, 980]},
                ],
            }
        if self.mode == "isolation_unknown_with_list":
            return {
                "pkg": "com.tencent.mm",
                "screen_w": 1080,
                "screen_h": 2400,
                "active_clone_slot": "primary",
                "isolation_blocked": True,
                "wechat_window_source": "unknown",
                "block_error_code": "WECHAT_SOURCE_UNKNOWN",
                "block_reason": "SECRET_RAW_BLOCK_REASON_LEAK",
                "nodes": [
                    {"cls": "android.widget.TextView", "text": "搜索", "bounds": [780, 40, 860, 100]},
                    {"cls": "android.widget.TextView", "text": "孙女士 未读 SECRET_UNREAD_TEXT", "bounds": [80, 220, 920, 300]},
                    {"cls": "android.widget.TextView", "text": "微信", "bounds": [50, 920, 200, 980]},
                    {"cls": "android.widget.TextView", "text": "通讯录", "bounds": [300, 920, 450, 980]},
                ],
            }
        if self.mode == "isolation_unknown_empty":
            return {
                "pkg": "com.tencent.mm",
                "screen_w": 1080,
                "screen_h": 2400,
                "active_clone_slot": "unknown",
                "isolation_blocked": True,
                "wechat_window_source": "unknown",
                "block_error_code": "WECHAT_SOURCE_UNKNOWN",
                "block_reason": "SECRET_RAW_BLOCK_REASON_LEAK",
                "nodes": [],
            }
        if self.mode == "launcher_isolation_blocked":
            return {
                "pkg": "com.android.launcher",
                "screen_w": 1080,
                "screen_h": 2400,
                "isolation_blocked": True,
                "wechat_window_source": "unknown",
                "block_error_code": "WECHAT_SOURCE_UNKNOWN",
                "nodes": [
                    {"cls": "android.widget.TextView", "text": "设置", "bounds": [120, 320, 240, 420]},
                ],
            }
        if self.mode == "wechat_me_tab":
            return {
                "pkg": "com.tencent.mm",
                "screen_w": 1080,
                "screen_h": 2400,
                "active_clone_slot": "primary",
                "android_user_id": 0,
                "logged_in_wechat_id": "wxid_primary_real",
                "nodes": [
                    {"cls": "android.widget.TextView", "text": "我的二维码", "bounds": [160, 240, 480, 300]},
                    {"cls": "android.widget.TextView", "text": "设置", "bounds": [160, 620, 360, 680]},
                    {"cls": "android.widget.TextView", "text": "微信", "bounds": [50, 920, 200, 980]},
                    {"cls": "android.widget.TextView", "text": "通讯录", "bounds": [300, 920, 450, 980]},
                ],
            }
        if self.mode == "wechat_contacts_tab":
            return {
                "pkg": "com.tencent.mm",
                "screen_w": 1080,
                "screen_h": 2400,
                "active_clone_slot": "primary",
                "android_user_id": 0,
                "logged_in_wechat_id": "wxid_primary_real",
                "nodes": [
                    {"cls": "android.widget.TextView", "text": "通讯录", "bounds": [440, 40, 640, 100]},
                    {"cls": "android.widget.TextView", "text": "新的朋友", "bounds": [160, 220, 420, 280]},
                    {"cls": "android.widget.TextView", "text": "微信", "bounds": [50, 920, 200, 980]},
                    {"cls": "android.widget.TextView", "text": "通讯录", "bounds": [300, 920, 450, 980]},
                ],
            }
        if self.mode == "valid_home_preview_mentions_shuang_kai":
            return {
                "pkg": "com.tencent.mm",
                "screen_w": 1080,
                "screen_h": 2400,
                "active_clone_slot": "primary",
                "android_user_id": 0,
                "wechat_window_source": "primary_verified",
                "logged_in_wechat_id": "wxid_primary_real",
                "nodes": [
                    {"cls": "android.widget.TextView", "text": "搜索", "bounds": [780, 40, 860, 100]},
                    {"cls": "android.widget.TextView", "text": "张先生 未读 双开的设置在哪", "bounds": [80, 220, 920, 300]},
                    {"cls": "android.widget.TextView", "text": "微信", "bounds": [50, 920, 200, 980]},
                    {"cls": "android.widget.TextView", "text": "通讯录", "bounds": [300, 920, 450, 980]},
                ],
            }
        if self.mode == "valid_home_with_wechat_pay_row":
            return {
                "pkg": "com.tencent.mm",
                "screen_w": 1080,
                "screen_h": 2400,
                "active_clone_slot": "primary",
                "android_user_id": 0,
                "logged_in_wechat_id": "wxid_primary_real",
                "nodes": [
                    {"cls": "android.widget.TextView", "text": "搜索", "bounds": [780, 40, 860, 100]},
                    {"cls": "android.widget.TextView", "text": "微信支付", "bounds": [140, 220, 360, 270]},
                    {"cls": "android.widget.TextView", "text": "陈女士 未读 请问发货吗", "bounds": [140, 320, 900, 390]},
                    {"cls": "android.widget.TextView", "text": "微信", "bounds": [50, 920, 200, 980]},
                    {"cls": "android.widget.TextView", "text": "通讯录", "bounds": [300, 920, 450, 980]},
                ],
            }
        if self.mode == "valid_home_with_separate_unread_badge":
            return {
                "pkg": "com.tencent.mm",
                "screen_w": 1080,
                "screen_h": 2400,
                "active_clone_slot": "primary",
                "android_user_id": 0,
                "logged_in_wechat_id": "wxid_primary_real",
                "nodes": [
                    {"cls": "android.widget.TextView", "text": "搜索", "bounds": [780, 40, 860, 100]},
                    {"cls": "android.widget.TextView", "text": "微信支付", "bounds": [140, 220, 360, 270]},
                    {"cls": "android.widget.TextView", "text": "未读", "bounds": [80, 220, 130, 270]},
                    {"cls": "android.widget.TextView", "text": "微信", "bounds": [50, 920, 200, 980]},
                    {"cls": "android.widget.TextView", "text": "通讯录", "bounds": [300, 920, 450, 980]},
                ],
            }
        if self.mode == "valid_home_with_moments_and_miniprogram":
            return {
                "pkg": "com.tencent.mm",
                "screen_w": 1080,
                "screen_h": 2400,
                "active_clone_slot": "primary",
                "android_user_id": 0,
                "logged_in_wechat_id": "wxid_primary_real",
                "nodes": [
                    {"cls": "android.widget.TextView", "text": "搜索", "bounds": [780, 40, 860, 100]},
                    {"cls": "android.widget.TextView", "text": "朋友圈", "bounds": [140, 220, 360, 270]},
                    {"cls": "android.widget.TextView", "text": "小程序", "bounds": [140, 340, 360, 390]},
                    {"cls": "android.widget.TextView", "text": "微信", "bounds": [50, 920, 200, 980]},
                    {"cls": "android.widget.TextView", "text": "通讯录", "bounds": [300, 920, 450, 980]},
                ],
            }
        if self.mode == "wechat_discover_tab":
            return {
                "pkg": "com.tencent.mm",
                "screen_w": 1080,
                "screen_h": 2400,
                "active_clone_slot": "primary",
                "android_user_id": 0,
                "logged_in_wechat_id": "wxid_primary_real",
                "nodes": [
                    {"cls": "android.widget.TextView", "text": "发现", "bounds": [440, 40, 640, 100]},
                    {"cls": "android.widget.TextView", "text": "朋友圈", "bounds": [160, 220, 420, 280]},
                    {"cls": "android.widget.TextView", "text": "扫一扫", "bounds": [160, 360, 420, 420]},
                    {"cls": "android.widget.TextView", "text": "微信", "bounds": [50, 920, 200, 980]},
                    {"cls": "android.widget.TextView", "text": "通讯录", "bounds": [300, 920, 450, 980]},
                ],
            }
        if self.mode == "wechat_selected_contacts_bottom_tab":
            return {
                "pkg": "com.tencent.mm",
                "screen_w": 1080,
                "screen_h": 2400,
                "active_clone_slot": "primary",
                "android_user_id": 0,
                "logged_in_wechat_id": "wxid_primary_real",
                "nodes": [
                    {"cls": "android.widget.TextView", "text": "微信", "bounds": [50, 920, 200, 980]},
                    {"cls": "android.widget.TextView", "text": "通讯录", "bounds": [300, 920, 450, 980], "selected": True},
                ],
            }
        if self.mode == "launcher_desktop_shortcuts":
            return {
                "pkg": "com.android.launcher",
                "activity": "com.android.launcher/.Launcher",
                "wechat_window_source": "non_wechat",
                "screen_w": 1080,
                "screen_h": 2400,
                "nodes": [
                    {"cls": "android.widget.TextView", "text": "微信", "bounds": [180, 640, 320, 740]},
                    {"cls": "android.widget.TextView", "text": "双开助手", "bounds": [480, 640, 680, 740]},
                ],
            }
        return {"pkg": "com.tencent.mm", "nodes": []}

    async def send_json(self, frame: dict[str, Any]) -> None:
        method = str(frame.get("method") or "")
        params = dict(frame.get("params") or {})
        action = dict(params.get("action") or {})
        self.rpc_trace.append(
            {
                "method": method,
                "action_type": str(action.get("type") or ""),
                "include_screenshot": params.get("include_screenshot"),
            }
        )
        if method == "observe.snapshot":
            self.observe_purposes.append(params.get("purpose"))
        if self.on_rpc_hook is not None:
            res = self.on_rpc_hook(self, frame)
            if asyncio.iscoroutine(res):
                await res

        if self.mode == "rpc_error_leak":
            self._hub.resolve_response(
                self._dev,
                {
                    "jsonrpc": "2.0",
                    "id": frame["id"],
                    "error": {
                        "code": -32000,
                        "message": "LEAK_RAW_CHAT_李四_13800138000",
                        "data": {"secret": "LEAK_RAW_TOKEN_999"},
                    },
                },
            )
            return

        if self.mode == "snapshot_result_failed_leak" and method == "observe.snapshot":
            self._hub.resolve_response(
                self._dev,
                {
                    "jsonrpc": "2.0",
                    "id": frame["id"],
                    "result": {
                        "ok": False,
                        "error_code": "SNAPSHOT_FAIL",
                        "detail": "LEAK_RAW_OBS_DETAIL",
                    },
                },
            )
            return

        if method == "action.exec":
            act_type = str(action.get("type") or "")
            if act_type == "open_app" and self.mode in ("non_wechat_launcher", "launcher_desktop_shortcuts"):
                if self.open_triggers_chooser and not self.chooser_tap_done:
                    self.mode = "chooser_after_open"
                else:
                    self.mode = self.post_open_mode
            elif act_type == "tap" and self.mode == "chooser_after_open":
                self.chooser_tap_done = True
                self.mode = self.post_open_mode
            self._hub.resolve_response(
                self._dev,
                {"jsonrpc": "2.0", "id": frame["id"], "result": {"ok": True}},
            )
            return

        if method == "observe.snapshot":
            self._hub.resolve_response(
                self._dev,
                {"jsonrpc": "2.0", "id": frame["id"], "result": {"ok": True, "observation": self._obs()}},
            )


async def _setup_reconcile_app(tmp_path: Path, db_name: str = "reconcile_fg.db"):
    db_path = tmp_path / db_name
    base_now = datetime(2026, 12, 22, 6, 0, 0, tzinfo=timezone.utc)
    clock = [base_now]
    app = create_app(
        database_url=f"sqlite+aiosqlite:///{db_path}",
        redis_url="",
        bootstrap_demo=True,
        start_background_loops=False,
    )
    return app, clock


@pytest.mark.asyncio
async def test_reconcile_foreground_primary_wechat_skips_open_app_and_rejects_ambiguous_states(
    tmp_path,
    monkeypatch,
):
    app, clock = await _setup_reconcile_app(tmp_path, "reconcile_cases.db")
    orig_sleep = asyncio.sleep
    monkeypatch.setattr("app.services.wechat_cs_channel.asyncio.sleep", lambda _sec: orig_sleep(0))

    async with app.router.lifespan_context(app):
        hub = app.state.ws_hub
        hub._now_fn = lambda: clock[0]

        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            login_owner = await client.post("/api/v1/auth/dev-login", json={"username": "reconcile_owner", "role": "user"})
            owner_hdr = {"Authorization": f"Bearer {login_owner.json()['access_token']}"}
            owner_id = login_owner.json()["user"]["id"]

            login_other = await client.post("/api/v1/auth/dev-login", json={"username": "other_user", "role": "user"})
            other_hdr = {"Authorization": f"Bearer {login_other.json()['access_token']}"}

            ws_init = (await client.get("/api/v1/services/wechat-cs", headers=owner_hdr)).json()
            sub_id = ws_init["subscription"]["id"]
            dev_id = "phone-reconcile-fg-01"

            async with app.state.db.session_factory() as session:
                session.add(
                    Device(
                        id=dev_id,
                        owner_user_id=owner_id,
                        pool_name="standard",
                        token_hash=hash_secret("devtok_rec_01"),
                        model_name="OnePlus PJD110",
                        status="idle",
                        capabilities=[
                            "a11y",
                            "intent",
                            "wechat_clone_isolation",
                            "wechat_in_app_account_check",
                            "wechat_stable_contact_id",
                        ],
                    )
                )
                sub = await session.get(ServiceSubscription, sub_id)
                assert sub is not None
                sub.bound_device_id = dev_id
                sub.wechat_clone_slot = "primary"
                sub.wechat_id = "wxid_primary_real"
                sub.wechat_account_name = "主客服"
                sub.needs_unread_reconcile = True
                sub.binding_version = 3
                await session.commit()

            mcp_tok = (
                await client.post(
                    f"/api/v1/services/wechat-cs/mcp-token/rotate?subscription_id={sub_id}",
                    headers=owner_hdr,
                )
            ).json()["mcp_token"]
            mcp_hdr = {"Authorization": f"Bearer {mcp_tok}"}

            # Attach real WS session and record login verification 26s before reconcile
            sim_ws = _TraceReconcileWs(hub, dev_id)
            await hub.attach(dev_id, sim_ws)
            hub.mark_registered(
                dev_id,
                capabilities=[
                    "a11y",
                    "intent",
                    "wechat_clone_isolation",
                    "wechat_in_app_account_check",
                    "wechat_stable_contact_id",
                ],
                supported_methods=["action.exec", "observe.snapshot"],
            )
            hub.record_wechat_contact_verification(
                dev_id,
                subscription_id=sub_id,
                binding_version=3,
                verified_wechat_id="wxid_primary_real",
                wechat_clone_slot="primary",
                stable_contact_id="wxid_cust_anchor_1",
                contact_display_name="锚点客户",
                live_role="customer",
                source_proof="a11y_contact_profile",
            )
            clock[0] = clock[0] + timedelta(seconds=26)

            # Permission isolation: another user or wrong subscription_id must be denied without hitting phone
            other_sub = (await client.get("/api/v1/services/wechat-cs", headers=other_hdr)).json()["subscription"]["id"]
            wrong_perm = await client.post(
                "/api/v1/services/wechat-cs/channel/reconcile",
                headers=mcp_hdr,
                json={"subscription_id": other_sub},
            )
            assert wrong_perm.status_code == 403
            assert sim_ws.rpc_trace == []

            # 1. Bound primary WeChat already verified & on home chat list (26s later, even with include_screenshot=True):
            # MUST NOT call open_app or screenshot; single read-only observe.snapshot succeeds and persists deduplicated unread.
            sim_ws.mode = "valid_primary_home"
            sim_ws.observe_purposes.clear()
            ok_resp = await client.post(
                "/api/v1/services/wechat-cs/channel/reconcile",
                headers=mcp_hdr,
                json={"include_screenshot": True},
            )
            assert ok_resp.status_code == 200, ok_resp.text
            ok_body = ok_resp.json()
            assert ok_body["ok"] is True
            assert ok_body["needs_unread_reconcile"] is False
            assert ok_body["wechat_clone_slot"] == "primary"
            assert ok_body["wechat_id"] == "wxid_primary_real"
            assert len(ok_body["unread_candidates"]) == 1
            assert ok_body["unread_candidates"][0]["customer_name"] == "孙女士"
            assert ok_body["unread_candidates"][0]["created"] is True
            assert sim_ws.rpc_trace == [
                {"method": "observe.snapshot", "action_type": "", "include_screenshot": False},
            ]

            # Repeat identical foreground reconcile -> deduplicated (created=False), still single read-only snapshot
            sim_ws.rpc_trace.clear()
            dedup_resp = await client.post("/api/v1/services/wechat-cs/channel/reconcile", headers=mcp_hdr, json={})
            assert dedup_resp.status_code == 200
            assert dedup_resp.json()["unread_candidates"][0]["created"] is False

            # Set needs_unread_reconcile back to True to verify negative cases NEVER falsely clear it
            async with app.state.db.session_factory() as session:
                sub_row = await session.get(ServiceSubscription, sub_id)
                assert sub_row is not None
                sub_row.needs_unread_reconcile = True
                await session.commit()

            # 2. All foreground / ambiguous / chooser / clone / identity / RPC failure cases MUST return 409,
            # MUST NOT trigger open_app/tap, MUST preserve needs_unread_reconcile=True, and MUST NOT leak raw data.
            negative_cases = [
                ("wechat_empty_tree", "RECONCILE_EMPTY_UI_TREE"),
                ("unknown_source_empty", "RECONCILE_EMPTY_UI_TREE"),
                ("unknown_source_nodes", "RECONCILE_WRONG_APP"),
                ("wechat_chat_screen", "RECONCILE_WRONG_SCREEN"),
                ("chooser_after_open", "DUAL_APP_CHOOSER_VISIBLE"),
                ("foreground_chooser_wechat_pkg", "DUAL_APP_CHOOSER_VISIBLE"),
                ("oplus_multiapp_resolver_title_only", "DUAL_APP_CHOOSER_VISIBLE"),
                ("wechat_clone_slot", "CLONE_SLOT_MISMATCH"),
                ("contradictory_slot_user999", "CLONE_SLOT_MISMATCH"),
                ("isolation_unknown_with_list", "WECHAT_SOURCE_UNKNOWN"),
                ("isolation_unknown_empty", "WECHAT_SOURCE_UNKNOWN"),
                ("launcher_isolation_blocked", "WECHAT_SOURCE_UNKNOWN"),
                ("wechat_me_tab", "RECONCILE_WRONG_SCREEN"),
                ("wechat_contacts_tab", "RECONCILE_WRONG_SCREEN"),
                ("wechat_discover_tab", "RECONCILE_WRONG_SCREEN"),
                ("wechat_selected_contacts_bottom_tab", "RECONCILE_WRONG_SCREEN"),
                ("wechat_wrong_account_with_secret", "IN_APP_ACCOUNT_SWITCHED"),
                ("rpc_error_leak", "DEVICE_RPC_ERROR"),
                ("snapshot_result_failed_leak", "DEVICE_RPC_ERROR"),
            ]
            for mode, expected_code in negative_cases:
                sim_ws.mode = mode
                sim_ws.rpc_trace.clear()
                resp = await client.post("/api/v1/services/wechat-cs/channel/reconcile", headers=mcp_hdr, json={})
                assert resp.status_code == 409, f"mode={mode} got {resp.status_code}: {resp.text}"
                assert expected_code in resp.text, f"mode={mode} got {resp.text}"
                assert sim_ws.rpc_trace == [
                    {"method": "observe.snapshot", "action_type": "", "include_screenshot": False},
                ], f"mode={mode} sent unexpected RPCs: {sim_ws.rpc_trace}"
                for leak in (
                    "LEAK_RAW_CHAT",
                    "13800138000",
                    "LEAK_RAW_TOKEN",
                    "LEAK_RAW_OBS_DETAIL",
                    "SECRET_RAW_BLOCK_REASON_LEAK",
                    "SECRET_UNREAD_TEXT",
                    "敏感客户内容_LEAK_XYZ",
                    "敏感昵称_LEAK_ACC",
                    "敏感未读_LEAK_CUSTOMER_MSG",
                ):
                    assert leak not in resp.text, f"mode={mode} leaked {leak} in {resp.text}"
                async with app.state.db.session_factory() as session:
                    sub_chk = await session.get(ServiceSubscription, sub_id)
                    assert sub_chk is not None and sub_chk.needs_unread_reconcile is True

            # Verify slot/account mismatch cleared login verification, so missing account proof without re-verify -> 409
            async with app.state.db.session_factory() as session:
                sub_chk = await session.get(ServiceSubscription, sub_id)
                dev_chk = await session.get(Device, dev_id)
                assert sub_chk is not None
                login_state = evaluate_subscription_wechat_login_state(dev_chk, hub, sub_chk)
                assert login_state["wechat_login_state"] == "unknown"

            sim_ws.mode = "wechat_unverified_account"
            sim_ws.rpc_trace.clear()
            unverified_resp = await client.post("/api/v1/services/wechat-cs/channel/reconcile", headers=mcp_hdr, json={})
            assert unverified_resp.status_code == 409
            assert "WECHAT_PRIMARY_UNVERIFIED" in unverified_resp.text
            assert sim_ws.rpc_trace == [
                {"method": "observe.snapshot", "action_type": "", "include_screenshot": False},
            ]

            # Re-verify login before testing explicit non-WeChat foreground recovery
            hub.record_wechat_contact_verification(
                dev_id,
                subscription_id=sub_id,
                binding_version=3,
                verified_wechat_id="wxid_primary_real",
                wechat_clone_slot="primary",
                stable_contact_id="wxid_cust_anchor_1",
                contact_display_name="锚点客户",
                live_role="customer",
                source_proof="a11y_contact_profile",
            )

            # 3. Explicit non-WeChat foreground (e.g. Launcher) retains open_wechat_and_handle_clone path cleanly
            sim_ws.mode = "non_wechat_launcher"
            sim_ws.open_triggers_chooser = True
            sim_ws.chooser_tap_done = False
            sim_ws.rpc_trace.clear()
            launcher_resp = await client.post("/api/v1/services/wechat-cs/channel/reconcile", headers=mcp_hdr, json={})
            assert launcher_resp.status_code == 200, launcher_resp.text
            assert launcher_resp.json()["needs_unread_reconcile"] is False
            assert [r["method"] + ":" + r["action_type"] for r in sim_ws.rpc_trace] == [
                "observe.snapshot:",
                "action.exec:open_app",
                "observe.snapshot:",
                "action.exec:tap",
                "observe.snapshot:",
                "observe.snapshot:",
            ]

            # Also verify non-WeChat foreground without chooser popup recovers cleanly
            sim_ws.mode = "non_wechat_launcher"
            sim_ws.open_triggers_chooser = False
            sim_ws.post_open_mode = "valid_primary_home"
            sim_ws.rpc_trace.clear()
            sim_ws.observe_purposes.clear()
            launcher_direct_resp = await client.post("/api/v1/services/wechat-cs/channel/reconcile", headers=mcp_hdr, json={})
            assert launcher_direct_resp.status_code == 200, launcher_direct_resp.text
            assert [r["method"] + ":" + r["action_type"] for r in sim_ws.rpc_trace] == [
                "observe.snapshot:",
                "action.exec:open_app",
                "observe.snapshot:",
                "observe.snapshot:",
            ]
            assert sim_ws.observe_purposes == ["unread_reconcile", None, "unread_reconcile"]

            # 4. Home list with "搜索" + preview "双开的设置在哪" MUST pass without false chooser block or tap
            #    both on direct foreground AND after non-WeChat open_app transition.
            sim_ws.mode = "valid_home_preview_mentions_shuang_kai"
            sim_ws.rpc_trace.clear()
            preview_fg_resp = await client.post("/api/v1/services/wechat-cs/channel/reconcile", headers=mcp_hdr, json={})
            assert preview_fg_resp.status_code == 200, preview_fg_resp.text
            assert any(c["customer_name"] == "张先生" for c in preview_fg_resp.json()["unread_candidates"])
            assert sim_ws.rpc_trace == [
                {"method": "observe.snapshot", "action_type": "", "include_screenshot": False},
            ]

            sim_ws.mode = "non_wechat_launcher"
            sim_ws.open_triggers_chooser = False
            sim_ws.post_open_mode = "valid_home_preview_mentions_shuang_kai"
            sim_ws.rpc_trace.clear()
            preview_open_resp = await client.post("/api/v1/services/wechat-cs/channel/reconcile", headers=mcp_hdr, json={})
            assert preview_open_resp.status_code == 200, preview_open_resp.text
            assert any(c["customer_name"] == "张先生" for c in preview_open_resp.json()["unread_candidates"])
            assert [r["method"] + ":" + r["action_type"] for r in sim_ws.rpc_trace] == [
                "observe.snapshot:",
                "action.exec:open_app",
                "observe.snapshot:",
                "observe.snapshot:",
            ]

            # 5. Post-open contradiction / isolation blocked snapshots from non-WeChat path MUST return 409 & keep needs_unread_reconcile=True
            async with app.state.db.session_factory() as session:
                sub_row = await session.get(ServiceSubscription, sub_id)
                assert sub_row is not None
                sub_row.needs_unread_reconcile = True
                await session.commit()

            for bad_post_mode, bad_code in (
                ("contradictory_slot_user999", "CLONE_SLOT_MISMATCH"),
                ("isolation_unknown_with_list", "WECHAT_SOURCE_UNKNOWN"),
                ("isolation_unknown_empty", "WECHAT_SOURCE_UNKNOWN"),
            ):
                sim_ws.mode = "non_wechat_launcher"
                sim_ws.open_triggers_chooser = False
                sim_ws.post_open_mode = bad_post_mode
                sim_ws.rpc_trace.clear()
                post_bad_resp = await client.post("/api/v1/services/wechat-cs/channel/reconcile", headers=mcp_hdr, json={})
                assert post_bad_resp.status_code == 409, f"post_open={bad_post_mode} got {post_bad_resp.text}"
                assert bad_code in post_bad_resp.text
                assert "SECRET_RAW_BLOCK_REASON_LEAK" not in post_bad_resp.text
                assert "SECRET_UNREAD_TEXT" not in post_bad_resp.text
                async with app.state.db.session_factory() as session:
                    sub_chk = await session.get(ServiceSubscription, sub_id)
                    assert sub_chk is not None and sub_chk.needs_unread_reconcile is True

            # 6. PR #57 regressions: home list containing "微信支付", separate "未读" badge, or two rows ("朋友圈", "小程序")
            # MUST NOT be misclassified as non-home tab (returns 200 with 1 read-only snapshot, 0 action.exec).
            for valid_home_mode in (
                "valid_home_with_wechat_pay_row",
                "valid_home_with_separate_unread_badge",
                "valid_home_with_moments_and_miniprogram",
            ):
                sim_ws.mode = valid_home_mode
                sim_ws.rpc_trace.clear()
                ok_home = await client.post("/api/v1/services/wechat-cs/channel/reconcile", headers=mcp_hdr, json={})
                assert ok_home.status_code == 200, f"mode={valid_home_mode} got {ok_home.text}"
                assert ok_home.json()["needs_unread_reconcile"] is False
                assert sim_ws.rpc_trace == [
                    {"method": "observe.snapshot", "action_type": "", "include_screenshot": False},
                ]

            # 7. Launcher desktop (non_wechat + com.android.launcher/.Launcher) with "微信" and "双开助手" shortcuts
            # MUST NOT be treated as a system chooser: opens WeChat once via open_app (no shortcut tap) and verifies primary.
            hub.record_wechat_contact_verification(
                dev_id,
                subscription_id=sub_id,
                binding_version=3,
                verified_wechat_id="wxid_primary_real",
                wechat_clone_slot="primary",
                stable_contact_id="wxid_cust_anchor_1",
                contact_display_name="锚点客户",
                live_role="customer",
                source_proof="a11y_contact_profile",
            )
            sim_ws.mode = "launcher_desktop_shortcuts"
            sim_ws.open_triggers_chooser = False
            sim_ws.post_open_mode = "valid_primary_home"
            sim_ws.rpc_trace.clear()
            launcher_sc_resp = await client.post("/api/v1/services/wechat-cs/channel/reconcile", headers=mcp_hdr, json={})
            assert launcher_sc_resp.status_code == 200, launcher_sc_resp.text
            assert launcher_sc_resp.json()["needs_unread_reconcile"] is False
            assert launcher_sc_resp.json()["wechat_clone_slot"] == "primary"
            assert [r["method"] + ":" + r["action_type"] for r in sim_ws.rpc_trace] == [
                "observe.snapshot:",
                "action.exec:open_app",
                "observe.snapshot:",
                "observe.snapshot:",
            ]


@pytest.mark.asyncio
async def test_reconcile_rejects_lock_wait_rebind_and_ws_session_change(tmp_path):
    app, _ = await _setup_reconcile_app(tmp_path, "reconcile_lock_ws.db")

    async with app.router.lifespan_context(app):
        hub = app.state.ws_hub
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            login_owner = await client.post("/api/v1/auth/dev-login", json={"username": "lock_owner", "role": "user"})
            owner_hdr = {"Authorization": f"Bearer {login_owner.json()['access_token']}"}
            owner_id = login_owner.json()["user"]["id"]
            sub_id = (await client.get("/api/v1/services/wechat-cs", headers=owner_hdr)).json()["subscription"]["id"]
            dev_id = "phone-lock-ws-01"

            async with app.state.db.session_factory() as session:
                session.add(
                    Device(
                        id=dev_id,
                        owner_user_id=owner_id,
                        pool_name="standard",
                        token_hash=hash_secret("devtok_lock_01"),
                        model_name="OnePlus PJD110",
                        status="idle",
                        capabilities=["a11y", "intent", "wechat_clone_isolation", "wechat_in_app_account_check"],
                    )
                )
                sub = await session.get(ServiceSubscription, sub_id)
                assert sub is not None
                sub.bound_device_id = dev_id
                sub.wechat_clone_slot = "primary"
                sub.wechat_id = "wxid_lock_1"
                sub.wechat_account_name = "锁测试客服"
                sub.needs_unread_reconcile = True
                sub.binding_version = 1
                await session.commit()

            mcp_tok = (
                await client.post(
                    f"/api/v1/services/wechat-cs/mcp-token/rotate?subscription_id={sub_id}",
                    headers=owner_hdr,
                )
            ).json()["mcp_token"]
            mcp_hdr = {"Authorization": f"Bearer {mcp_tok}"}

            sim_ws = _TraceReconcileWs(hub, dev_id)
            await hub.attach(dev_id, sim_ws)
            hub.mark_registered(dev_id, capabilities=["a11y", "intent", "wechat_clone_isolation"])
            hub.record_wechat_contact_verification(
                dev_id,
                subscription_id=sub_id,
                binding_version=1,
                verified_wechat_id="wxid_lock_1",
                wechat_clone_slot="primary",
                stable_contact_id="wxid_cust_l",
                contact_display_name="孙女士",
                live_role="customer",
                source_proof="a11y_contact_profile",
            )

            # A. Rebind / bump version while waiting for device_exec_lock.serial_hold -> 409, ZERO RPCs sent!
            acquired = asyncio.Event()
            release = asyncio.Event()

            async def _hold_lock():
                async with device_exec_lock.serial_hold(dev_id, "test_blocker"):
                    acquired.set()
                    await release.wait()

            blocker = asyncio.create_task(_hold_lock())
            await acquired.wait()
            req_task = asyncio.create_task(
                client.post("/api/v1/services/wechat-cs/channel/reconcile", headers=mcp_hdr, json={})
            )
            await asyncio.sleep(0.05)
            async with app.state.db.session_factory() as session:
                sub_upd = await session.get(ServiceSubscription, sub_id)
                assert sub_upd is not None
                sub_upd.binding_version = 2
                sub_upd.wechat_id = "wxid_lock_2"
                await session.commit()
            release.set()
            await blocker
            rebind_resp = await req_task
            assert rebind_resp.status_code == 409
            assert "BINDING_VERSION_MISMATCH" in rebind_resp.text
            assert sim_ws.rpc_trace == []

            # B. WS session reconnect while waiting on serial_hold -> 409 WS_SESSION_CHANGED, ZERO RPCs on new session!
            sim_ws2 = _TraceReconcileWs(hub, dev_id)
            hub.record_wechat_contact_verification(
                dev_id,
                subscription_id=sub_id,
                binding_version=2,
                verified_wechat_id="wxid_lock_2",
                wechat_clone_slot="primary",
                stable_contact_id="wxid_cust_l",
                contact_display_name="孙女士",
                live_role="customer",
                source_proof="a11y_contact_profile",
            )
            acquired2 = asyncio.Event()
            release2 = asyncio.Event()

            async def _hold_lock2():
                async with device_exec_lock.serial_hold(dev_id, "test_blocker_ws"):
                    acquired2.set()
                    await release2.wait()

            blocker2 = asyncio.create_task(_hold_lock2())
            await acquired2.wait()
            req_task2 = asyncio.create_task(
                client.post("/api/v1/services/wechat-cs/channel/reconcile", headers=mcp_hdr, json={})
            )
            await asyncio.sleep(0.05)
            await hub.attach(dev_id, sim_ws2)
            hub.mark_registered(dev_id, capabilities=["a11y", "intent", "wechat_clone_isolation"])
            release2.set()
            await blocker2
            ws_wait_resp = await req_task2
            assert ws_wait_resp.status_code == 409
            assert "WS_SESSION_CHANGED" in ws_wait_resp.text
            assert sim_ws.rpc_trace == []
            assert sim_ws2.rpc_trace == []

            # C. WS session replaced right after snapshot returns -> 409 WS_SESSION_CHANGED, no unread event persisted!
            sim_ws3 = _TraceReconcileWs(hub, dev_id)
            hub.record_wechat_contact_verification(
                dev_id,
                subscription_id=sub_id,
                binding_version=2,
                verified_wechat_id="wxid_lock_2",
                wechat_clone_slot="primary",
                stable_contact_id="wxid_cust_l",
                contact_display_name="孙女士",
                live_role="customer",
                source_proof="a11y_contact_profile",
            )

            async def _swap_ws_after_snap(_ws, _frame):
                async def _do_swap():
                    await asyncio.sleep(0)
                    await hub.attach(dev_id, sim_ws3)
                    hub.mark_registered(dev_id, capabilities=["a11y", "intent", "wechat_clone_isolation"])

                asyncio.create_task(_do_swap())

            sim_ws2.on_rpc_hook = _swap_ws_after_snap
            swap_resp = await client.post("/api/v1/services/wechat-cs/channel/reconcile", headers=mcp_hdr, json={})
            assert swap_resp.status_code == 409
            assert "WS_SESSION_CHANGED" in swap_resp.text
            async with app.state.db.session_factory() as session:
                sub_fin = await session.get(ServiceSubscription, sub_id)
                assert sub_fin is not None and sub_fin.needs_unread_reconcile is True
                unread_rows = list(
                    (
                        await session.execute(
                            select(WeChatCsInboundEvent).where(
                                WeChatCsInboundEvent.subscription_id == sub_id,
                                WeChatCsInboundEvent.event_type == "unread_detected",
                            )
                        )
                    ).scalars().all()
                )
                assert unread_rows == []
