from __future__ import annotations

import pytest
from httpx import ASGITransport, AsyncClient

from app.db.models import Device, WeChatCsCustomer
from app.main import create_app


class _UnifiedOptimalPhoneWs:
    """Simulated v0.5.9+ Android WebSocket phone supporting both ESP32 BLE HID Pinyin and Controlled A11y IME."""

    def __init__(self, hub, device_id: str) -> None:
        self._hub = hub
        self._dev = device_id
        self.logged_in_wechat_id = "neomei"
        self.customer_name = "酷客"
        self.customer_stable_id = "quukk2026"
        self.draft_text = ""
        self.sent_bubbles: list[str] = []
        self.rpc_calls: list[dict] = []
        self.ime_open = False
        self.esp32_draft_mode = "ok"  # ok | abort_clean | abort_uncleared
        self.esp32_approve_mode = "ui_displayed"  # ui_displayed | rejected_before_tap | unknown
        self.cancel_clears_input = True
        self._staged_id = ""
        self._seq = 0

    def _chat_obs(self) -> dict:
        input_y = 620 if self.ime_open else 910
        nodes = [
            {"cls": "android.widget.TextView", "text": self.customer_name, "bounds": [180, 50, 480, 105]},
            {"cls": "android.widget.TextView", "text": "请问有现货吗", "bounds": [120, 220, 520, 280]},
        ]
        for idx, msg in enumerate(self.sent_bubbles):
            y = 320 + idx * 70
            nodes.append({"cls": "android.widget.TextView", "text": msg, "bounds": [340, y, 920, y + 55]})
        nodes.extend(
            [
                {
                    "cls": "android.widget.EditText",
                    "text": self.draft_text,
                    "bounds": [140, input_y, 780, input_y + 70],
                },
                {
                    "cls": "android.widget.Button",
                    "text": "发送",
                    "bounds": [840, input_y, 980, input_y + 70],
                },
            ]
        )
        return {
            "ts_ms": 1766800000000,
            "snapshot_id": "snap_opt",
            "pkg": "com.tencent.mm",
            "screen_w": 1080,
            "screen_h": 2400,
            "wechat_clone_slot": "primary",
            "clone_slot_verified": True,
            "logged_in_wechat_id": self.logged_in_wechat_id,
            "logged_in_wechat_verified": True,
            "stable_contact_id_verified": True,
            "verified_stable_contact_id": self.customer_stable_id,
            "nodes": nodes,
        }

    async def send_json(self, frame: dict) -> None:
        method = frame.get("method", "")
        params = frame.get("params") or {}
        action = params.get("action") or {}
        act_type = str(action.get("type") or "")
        self.rpc_calls.append({"method": method, "action_type": act_type, "params": params})

        if method == "observe.snapshot":
            self._hub.resolve_response(
                self._dev,
                {"jsonrpc": "2.0", "id": frame["id"], "result": {"ok": True, "observation": self._chat_obs()}},
            )
            return

        if method == "wechat.esp32PinyinDraft":
            self.ime_open = True
            if self.esp32_draft_mode == "ok":
                self._seq += 1
                self._staged_id = f"hw_draft_{self._seq}"
                self.draft_text = str(params.get("target_text") or "")
                res = {
                    "ok": True,
                    "status": "ready_for_approval",
                    "draft_id": self._staged_id,
                    "send_dispatched": False,
                }
            elif self.esp32_draft_mode == "abort_clean":
                self.draft_text = ""
                res = {
                    "ok": False,
                    "status": "aborted",
                    "error_code": "CANDIDATE_MISMATCH_ABORT",
                    "error_detail": "第2段首候选词不匹配，已自动清空",
                    "partial_typed": True,
                    "input_cleared": True,
                    "send_dispatched": False,
                }
            else:
                self.draft_text = "残余半句"
                res = {
                    "ok": False,
                    "status": "aborted",
                    "error_code": "BLE_DISCONNECTED_ABORT",
                    "error_detail": "蓝牙断开且未能清空输入框",
                    "partial_typed": True,
                    "input_cleared": False,
                    "send_dispatched": False,
                }
            self._hub.resolve_response(self._dev, {"jsonrpc": "2.0", "id": frame["id"], "result": res})
            return

        if method == "wechat.esp32PinyinApproveSend":
            did = self._staged_id
            self._staged_id = ""
            if self.esp32_approve_mode == "ui_displayed":
                if self.draft_text:
                    self.sent_bubbles.append(self.draft_text)
                    self.draft_text = ""
                res = {
                    "ok": True,
                    "draft_id": did,
                    "delivery_status": "ui_displayed",
                    "delivered_to_wechat_ui": True,
                    "retry_allowed": False,
                }
            elif self.esp32_approve_mode == "rejected_before_tap":
                res = {
                    "ok": False,
                    "delivery_status": "rejected",
                    "error_code": "IME_STATE_CHANGED_BEFORE_TAP",
                    "error_detail": "点击发送前输入法重排（未点击发送）",
                    "retry_allowed": False,
                }
            else:
                # Send tap WAS dispatched, post-send bubble unconfirmed -> unknown!
                self.draft_text = ""
                res = {
                    "ok": False,
                    "draft_id": did,
                    "delivery_status": "unknown",
                    "error_code": "POST_SEND_BUBBLE_UNCONFIRMED",
                    "error_detail": "已点击发送但未确认右侧新气泡",
                    "retry_allowed": False,
                }
            self._hub.resolve_response(self._dev, {"jsonrpc": "2.0", "id": frame["id"], "result": res})
            return

        if method == "wechat.esp32PinyinCancel":
            old = self._staged_id
            self._staged_id = ""
            if self.cancel_clears_input:
                self.draft_text = ""
            self._hub.resolve_response(
                self._dev,
                {
                    "jsonrpc": "2.0",
                    "id": frame["id"],
                    "result": {
                        "ok": True,
                        "cancelled_draft_id": old,
                        "input_cleared": self.cancel_clears_input,
                    },
                },
            )
            return

        if method == "action.exec":
            if act_type == "set_text":
                # Verify Tier 2 used the refreshed Y coordinate when IME opened!
                expected_y = 655 if self.ime_open else 945
                assert abs(int(action.get("y", 0)) - expected_y) <= 40
                self.draft_text = str(action.get("text") or "")
            elif act_type == "tap":
                if self.draft_text:
                    self.sent_bubbles.append(self.draft_text)
                    self.draft_text = ""
            res = {"ok": True, "executor_actual": "a11y", "latency_ms": 10}
            if params.get("return_observe"):
                res["observation"] = self._chat_obs()
            self._hub.resolve_response(self._dev, {"jsonrpc": "2.0", "id": frame["id"], "result": res})
            return

        self._hub.resolve_response(self._dev, {"jsonrpc": "2.0", "id": frame["id"], "result": {"ok": True}})

    async def close(self, code: int = 1000, reason: str = "") -> None:
        return None


@pytest.mark.asyncio
async def test_unified_optimal_send_hardware_first_and_seamless_ime_fallback(tmp_path):
    db_path = tmp_path / "unified_optimal_send.db"
    app = create_app(
        database_url=f"sqlite+aiosqlite:///{db_path}",
        redis_url="",
        bootstrap_demo=True,
        start_background_loops=False,
    )
    async with app.router.lifespan_context(app):
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            login = await client.post("/api/v1/auth/dev-login", json={"username": "opt_admin", "role": "user"})
            assert login.status_code == 200
            hdr = {"Authorization": f"Bearer {login.json()['access_token']}"}
            user_id = login.json()["user"]["id"]
            dev_id = "tl-opt-phone-01"

            async with app.state.db.session_factory() as session:
                session.add(
                    Device(
                        id=dev_id,
                        owner_user_id=user_id,
                        pool_name="std",
                        token_hash="h_opt",
                        model_name="OnePlus PJE110",
                        status="idle",
                    )
                )
                await session.commit()

            sub_info = (await client.get("/api/v1/services/wechat-cs", headers=hdr)).json()
            sub_id = sub_info["subscription"]["id"]
            cfg_res = await client.put(
                "/api/v1/services/wechat-cs/config",
                headers=hdr,
                json={
                    "subscription_id": sub_id,
                    "account_label": "统一最优发送客服",
                    "channel_type": "device_wechat",
                    "bound_device_id": dev_id,
                    "wechat_account_name": "梅雪峰",
                    "wechat_id": "neomei",
                    "wechat_clone_slot": "primary",
                    "external_reply_only": True,
                },
            )
            assert cfg_res.status_code == 200
            binding_ver = int(cfg_res.json()["subscription"]["binding_version"])

            tok_res = await client.post(
                f"/api/v1/services/wechat-cs/mcp-token/rotate?subscription_id={sub_id}",
                headers=hdr,
            )
            assert tok_res.status_code == 200
            ch_hdr = {"Authorization": f"Bearer {tok_res.json()['mcp_token']}"}

            # Seed verified 1:1 customer '酷客' (quukk2026)
            async with app.state.db.session_factory() as session:
                cust = WeChatCsCustomer(
                    subscription_id=sub_id,
                    user_id=user_id,
                    customer_name="酷客",
                    customer_key="stable:quukk2026",
                    is_group=False,
                    stable_contact_id="quukk2026",
                    stable_contact_verified=True,
                    stable_contact_binding_version=binding_ver,
                )
                session.add(cust)
                await session.commit()
                cust_id = cust.id

            hub = app.state.ws_hub
            phone = _UnifiedOptimalPhoneWs(hub, dev_id)
            await hub.attach(dev_id, phone)
            hub.mark_registered(
                dev_id,
                capabilities=[
                    "intent",
                    "a11y",
                    "esp32_hid",
                    "wechat_clone_isolation",
                    "wechat_in_app_account_check",
                    "wechat_stable_contact_id",
                    "wechat_contact_profile_verify",
                ],
                supported_methods=[
                    "observe.snapshot",
                    "action.exec",
                    "wechat.esp32PinyinDraft",
                    "wechat.esp32PinyinApproveSend",
                    "wechat.esp32PinyinCancel",
                ],
            )

            # 1. Pure Chinese reply -> automatically uses Tier 1 (ESP32 BLE HID Pinyin) in a single call!
            phone.rpc_calls.clear()
            r1 = await client.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=ch_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "req_opt_zh_1",
                    "customer_id": cust_id,
                    "customer_name": "酷客",
                    "customer_ref": "stable:quukk2026",
                    "reply_text": "你好，蓝色衬衣还有现货，请稍等。",
                },
            )
            assert r1.status_code == 200
            out1 = r1.json()["outbound"]
            assert out1["status"] == "ui_displayed"
            assert out1["verification"]["send_driver"] == "esp32_ble_hid_pinyin"
            methods1 = [c["method"] for c in phone.rpc_calls]
            assert "wechat.esp32PinyinDraft" in methods1
            assert "wechat.esp32PinyinApproveSend" in methods1
            assert not any(c["method"] == "action.exec" and c["action_type"] == "set_text" for c in phone.rpc_calls)
            assert phone.sent_bubbles[-1] == "你好，蓝色衬衣还有现货，请稍等。"

            # 2. Mixed Chinese + English/digits/URL -> skips Tier 1 in 0 RPCs and sends via Tier 2 Controlled A11y IME
            phone.rpc_calls.clear()
            phone.ime_open = False
            mixed_reply = "订单号 A1024 已发货，请查看 https://quukk.com"
            r2 = await client.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=ch_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "req_opt_mixed_2",
                    "customer_id": cust_id,
                    "customer_name": "酷客",
                    "customer_ref": "stable:quukk2026",
                    "reply_text": mixed_reply,
                },
            )
            assert r2.status_code == 200
            out2 = r2.json()["outbound"]
            assert out2["status"] == "ui_displayed"
            assert out2["verification"]["send_driver"] == "controlled_a11y_ime"
            assert out2["verification"]["esp32_skipped_reason"] == "UNSUPPORTED_PINYIN_CHAR"
            assert not any(c["method"].startswith("wechat.esp32Pinyin") for c in phone.rpc_calls)
            assert phone.sent_bubbles[-1] == mixed_reply

            # 3. Tier 1 candidate mismatch abort (input_cleared=True, IME shifted Y coordinate) -> seamless Tier 2 fallback!
            phone.rpc_calls.clear()
            phone.ime_open = False
            phone.esp32_draft_mode = "abort_clean"
            r3 = await client.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=ch_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "req_opt_fb_3",
                    "customer_id": cust_id,
                    "customer_name": "酷客",
                    "customer_ref": "stable:quukk2026",
                    "reply_text": "谢谢您的支持，马上为您处理！",
                },
            )
            assert r3.status_code == 200
            out3 = r3.json()["outbound"]
            assert out3["status"] == "ui_displayed"
            assert out3["verification"]["send_driver"] == "controlled_a11y_ime"
            assert out3["verification"]["esp32_fallback_reason"] == "CANDIDATE_MISMATCH_ABORT"
            assert any(c["method"] == "wechat.esp32PinyinDraft" for c in phone.rpc_calls)
            assert any(c["method"] == "action.exec" and c["action_type"] == "set_text" for c in phone.rpc_calls)
            assert phone.sent_bubbles[-1] == "谢谢您的支持，马上为您处理！"

            # 4. Tier 1 ApproveSend rejected BEFORE tap -> cancels/clears staged draft & seamlessly falls back to Tier 2!
            phone.rpc_calls.clear()
            phone.ime_open = False
            phone.esp32_draft_mode = "ok"
            phone.esp32_approve_mode = "rejected_before_tap"
            phone.cancel_clears_input = True
            r4 = await client.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=ch_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "req_opt_rej_fb_4",
                    "customer_id": cust_id,
                    "customer_name": "酷客",
                    "customer_ref": "stable:quukk2026",
                    "reply_text": "好的，已经为您记录。",
                },
            )
            assert r4.status_code == 200
            out4 = r4.json()["outbound"]
            assert out4["status"] == "ui_displayed"
            assert out4["verification"]["send_driver"] == "controlled_a11y_ime"
            assert out4["verification"]["esp32_fallback_reason"] == "IME_STATE_CHANGED_BEFORE_TAP"
            assert any(c["method"] == "wechat.esp32PinyinCancel" for c in phone.rpc_calls)
            assert phone.sent_bubbles[-1] == "好的，已经为您记录。"

            # 5. Tier 1 post-tap outcome unknown -> MUST return status='unknown' and NEVER fall back to Tier 2!
            phone.rpc_calls.clear()
            phone.esp32_draft_mode = "ok"
            phone.esp32_approve_mode = "unknown"
            bubbles_before_unk = len(phone.sent_bubbles)
            r5 = await client.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=ch_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "req_opt_unk_5",
                    "customer_id": cust_id,
                    "customer_name": "酷客",
                    "customer_ref": "stable:quukk2026",
                    "reply_text": "您好，请问需要什么尺码？",
                },
            )
            assert r5.status_code == 200
            out5 = r5.json()["outbound"]
            assert out5["status"] == "unknown"
            assert out5["delivery_confidence"] == "unknown"
            assert out5["verification"]["send_driver"] == "esp32_ble_hid_pinyin"
            assert not any(
                c["method"] == "action.exec" and c["action_type"] in ("set_text", "tap") for c in phone.rpc_calls
            )
            assert len(phone.sent_bubbles) == bubbles_before_unk

            # 6. Tier 1 partial residue uncleared -> fails closed with ESP32_DRAFT_RESIDUE_UNCLEARED without concatenating!
            phone.rpc_calls.clear()
            phone.esp32_draft_mode = "abort_uncleared"
            phone.cancel_clears_input = False
            r6 = await client.post(
                "/api/v1/services/wechat-cs/channel/messages/send",
                headers=ch_hdr,
                json={
                    "subscription_id": sub_id,
                    "client_request_id": "req_opt_residue_6",
                    "customer_id": cust_id,
                    "customer_name": "酷客",
                    "customer_ref": "stable:quukk2026",
                    "reply_text": "可以的，没问题。",
                },
            )
            assert r6.status_code == 200
            out6 = r6.json()["outbound"]
            assert out6["status"] == "failed"
            assert out6["error_code"] == "ESP32_DRAFT_RESIDUE_UNCLEARED"
            assert not any(c["method"] == "action.exec" and c["action_type"] == "set_text" for c in phone.rpc_calls)
