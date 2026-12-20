from __future__ import annotations

import json
import pytest
from httpx import ASGITransport, AsyncClient

from app.main import create_app


@pytest.mark.asyncio
async def test_wechat_cs_subscription_rules_app_bind_and_mcp(tmp_path):
    db_path = tmp_path / "wechat_cs_test.db"
    app = create_app(
        database_url=f"sqlite+aiosqlite:///{db_path}",
        redis_url="",
        bootstrap_demo=True,
        start_background_loops=False,
    )
    async with app.router.lifespan_context(app):
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            # 1. Dev login as demo_admin
            login = await client.post("/api/v1/auth/dev-login", json={"username": "demo_admin", "role": "admin"})
            assert login.status_code == 200
            jwt_tok = login.json()["access_token"]
            hdr = {"Authorization": f"Bearer {jwt_tok}"}

            # 2. Storefront exposes official service subscriptions category
            cat = await client.get("/api/v1/store/catalog")
            assert cat.status_code == 200
            cat_ids = [c["id"] for c in cat.json()["categories"]]
            assert "service_sub" in cat_ids

            # 3. Subscribe to WeChat CS Managed Monthly plan & fulfill
            ord_res = await client.post(
                "/api/v1/store/orders",
                headers=hdr,
                json={"sku_id": "tl_svc_wechat_cs_managed", "provider": "wechat"},
            )
            assert ord_res.status_code == 201
            order_id = ord_res.json()["order"]["id"]
            done = await client.post(f"/api/v1/store/orders/{order_id}/dev-complete", headers=hdr)
            assert done.status_code == 200
            assert done.json()["paid"] is True
            assert done.json()["wallet"]["token_credits"] >= 3_000_000

            # 4. Bind WeChat CS account from Android App
            bind = await client.post(
                "/api/v1/services/wechat-cs/bind-account",
                headers=hdr,
                json={
                    "wechat_account_name": "灵指官方客服-小灵",
                    "wechat_id": "touchlink_cs_01",
                    "wechat_clone_slot": "primary",
                    "device_id": "touchlink-demo-01",
                },
            )
            assert bind.status_code == 200
            assert bind.json()["subscription"]["wechat_account_name"] == "灵指官方客服-小灵"
            assert bind.json()["subscription"]["plan_id"] == "tl_svc_wechat_cs_managed"

            # 5. Create custom customer script & action rule
            rule_res = await client.post(
                "/api/v1/services/wechat-cs/rules",
                headers=hdr,
                json={
                    "rule_type": "faq_script",
                    "name": "发货时效说明",
                    "trigger_keywords": ["什么时候发货", "几天到"],
                    "reply_template": "现货 24 小时内顺丰发出，江浙沪次日达！",
                    "action_type": "reply_text",
                    "priority": 80,
                },
            )
            assert rule_res.status_code == 201

            # 6. Simulate customer reply & escalation guardrail
            sim_ok = await client.post(
                "/api/v1/services/wechat-cs/simulate",
                headers=hdr,
                json={"customer_name": "张老板", "message": "下单后什么时候发货呀？"},
            )
            assert sim_ok.status_code == 200
            assert "24 小时内顺丰" in sim_ok.json()["reply_text"]
            assert sim_ok.json()["escalate"] is False

            sim_esc = await client.post(
                "/api/v1/services/wechat-cs/simulate",
                headers=hdr,
                json={"customer_name": "李女士", "message": "我要投诉申请退款"},
            )
            assert sim_esc.status_code == 200
            assert sim_esc.json()["escalate"] is True

            # 7. Rotate dedicated MCP token and verify initial unconnected 0/1 slot
            rot = await client.post("/api/v1/services/wechat-cs/mcp-token/rotate", headers=hdr)
            assert rot.status_code == 200
            mcp_tok = rot.json()["mcp_token"]
            mcp_hdr = {"Authorization": f"Bearer {mcp_tok}"}

            ws0 = (await client.get("/api/v1/services/wechat-cs", headers=hdr)).json()
            rt0 = ws0["subscription"]["agent_runtime"]
            assert rt0["slot_limit"] == 1
            assert rt0["slot_used"] == 0
            assert rt0["bound"] is False
            assert rt0["connection_state"] == "unconnected"

            # 8. Agent A (SuperWagie) connects via MCP initialize -> exclusively occupies 1/1 slot
            init_res = await client.post(
                "/mcp/wechat-cs",
                headers=mcp_hdr,
                json={
                    "jsonrpc": "2.0",
                    "id": 1,
                    "method": "initialize",
                    "params": {"clientInfo": {"name": "SuperWagie", "version": "1.6.0"}},
                },
            )
            assert init_res.status_code == 200
            assert init_res.json()["result"]["serverInfo"]["name"] == "touchlink-wechat-cs-mcp"
            sid_a = init_res.headers.get("mcp-session-id")
            assert sid_a and sid_a.startswith("ags_")
            mcp_hdr_a = {**mcp_hdr, "Mcp-Session-Id": sid_a}

            tools_res = await client.post(
                "/mcp/wechat-cs",
                headers=mcp_hdr_a,
                json={"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}},
            )
            assert tools_res.status_code == 200
            tool_names = [t["name"] for t in tools_res.json()["result"]["tools"]]
            assert "wechat_cs_get_profile" in tool_names
            assert "wechat_cs_send_reply" in tool_names
            assert "wechat_cs_list_rules" in tool_names

            prof_res = await client.post(
                "/mcp/wechat-cs",
                headers=mcp_hdr_a,
                json={"jsonrpc": "2.0", "id": 3, "method": "tools/call", "params": {"name": "wechat_cs_get_profile", "arguments": {}}},
            )
            assert prof_res.status_code == 200
            prof_data = json.loads(prof_res.json()["result"]["content"][0]["text"])
            assert prof_data["wechat_account_name"] == "灵指官方客服-小灵"
            assert prof_data["wechat_id"] == "touchlink_cs_01"

            match_res = await client.post(
                "/mcp/wechat-cs",
                headers=mcp_hdr_a,
                json={
                    "jsonrpc": "2.0",
                    "id": 4,
                    "method": "tools/call",
                    "params": {"name": "wechat_cs_match_rule", "arguments": {"message": "请问几天到？"}},
                },
            )
            assert match_res.status_code == 200
            match_data = json.loads(match_res.json()["result"]["content"][0]["text"])
            assert match_data["matched"] is True
            assert "顺丰" in match_data["reply_text"]

            # 9. Verify live connection & runtime telemetry in workspace
            ws1 = (await client.get("/api/v1/services/wechat-cs", headers=hdr)).json()
            rt1 = ws1["subscription"]["agent_runtime"]
            assert rt1["bound"] is True
            assert rt1["slot_used"] == 1
            assert rt1["connection_state"] == "online"
            assert rt1["agent_name"] == "SuperWagie"
            assert rt1["agent_version"] == "1.6.0"
            assert rt1["last_tool"] == "wechat_cs_match_rule"
            assert rt1["last_status"] == "ok"
            assert rt1["session_call_count"] == 2
            assert len(rt1["recent_events"]) >= 2

            # 10. Agent B (Claude Desktop) attempts to connect -> HARD REJECT 409 (-32009)
            init_b = await client.post(
                "/mcp/wechat-cs",
                headers=mcp_hdr,
                json={
                    "jsonrpc": "2.0",
                    "id": 10,
                    "method": "initialize",
                    "params": {"clientInfo": {"name": "Claude Desktop", "version": "0.9.1"}},
                },
            )
            assert init_b.status_code == 409
            assert init_b.json()["error"]["code"] == -32009
            assert init_b.json()["error"]["data"]["error_code"] == "AGENT_SLOT_OCCUPIED"
            assert init_b.json()["error"]["data"]["active_agent_name"] == "SuperWagie"

            # Rejected attempt counter incremented
            ws2 = (await client.get("/api/v1/services/wechat-cs", headers=hdr)).json()
            assert ws2["subscription"]["agent_runtime"]["rejected_attempts"] == 1

            # 11. Console force-disconnects Agent A to release the 1/1 slot
            disc = await client.post("/api/v1/services/wechat-cs/agent/disconnect", headers=hdr)
            assert disc.status_code == 200
            assert disc.json()["subscription"]["agent_runtime"]["bound"] is False
            assert disc.json()["subscription"]["agent_runtime"]["connection_state"] == "unconnected"

            # 12. Now Agent B can connect cleanly, and Agent A's old session is rejected
            init_b_ok = await client.post(
                "/mcp/wechat-cs",
                headers=mcp_hdr,
                json={
                    "jsonrpc": "2.0",
                    "id": 11,
                    "method": "initialize",
                    "params": {"clientInfo": {"name": "Claude Desktop", "version": "0.9.1"}},
                },
            )
            assert init_b_ok.status_code == 200
            sid_b = init_b_ok.headers.get("mcp-session-id")
            assert sid_b and sid_b != sid_a

            stale_a = await client.post(
                "/mcp/wechat-cs",
                headers=mcp_hdr_a,
                json={"jsonrpc": "2.0", "id": 12, "method": "tools/list", "params": {}},
            )
            assert stale_a.status_code == 409

            # 13. Agent B cleanly disconnects via DELETE /mcp/wechat-cs
            del_b = await client.delete("/mcp/wechat-cs", headers={**mcp_hdr, "Mcp-Session-Id": sid_b})
            assert del_b.status_code == 204
            ws3 = (await client.get("/api/v1/services/wechat-cs", headers=hdr)).json()
            assert ws3["subscription"]["agent_runtime"]["bound"] is False
            assert ws3["subscription"]["agent_runtime"]["connection_state"] == "unconnected"


@pytest.mark.asyncio
async def test_wechat_cs_working_hours_group_policy_and_ui_locator():
    from datetime import datetime, timezone

    from app.core.protocol import ObservationEnvelope, UiNode
    from app.db.models import ServiceScriptRule, ServiceSubscription
    from app.services.wechat_cs_engine import (
        generate_official_agent_reply,
        is_within_working_hours,
        match_customer_message,
        should_reply_to_group,
    )
    from app.services.wechat_ui_locator import (
        find_chat_input_and_send,
        find_dual_app_choice,
        find_search_result_row,
        inspect_chat_input_state,
        verify_chat_title,
    )

    # 1. Working hours (Asia/Shanghai = UTC+8)
    wh = {"enabled": True, "start": "09:00", "end": "18:00", "timezone": "Asia/Shanghai", "off_hours_reply": "下班自动回复"}
    assert is_within_working_hours(wh, now=datetime(2026, 12, 18, 2, 0, tzinfo=timezone.utc))[0] is True  # 10:00 CST
    assert is_within_working_hours(wh, now=datetime(2026, 12, 18, 14, 0, tzinfo=timezone.utc))[0] is False  # 22:00 CST

    # Overnight window (22:00 -> 08:00)
    wh_night = {"enabled": True, "start": "22:00", "end": "08:00", "timezone": "Asia/Shanghai"}
    assert is_within_working_hours(wh_night, now=datetime(2026, 12, 18, 15, 0, tzinfo=timezone.utc))[0] is True  # 23:00 CST
    assert is_within_working_hours(wh_night, now=datetime(2026, 12, 18, 4, 0, tzinfo=timezone.utc))[0] is False  # 12:00 CST

    # 2. Group chat policy
    gc = {"enabled": True, "whitelist_groups": ["VIP交流群"], "reply_on_mention_only": True, "bot_mention_names": ["小灵"]}
    assert should_reply_to_group(group_cs=gc, group_name="普通水群", incoming_text="@小灵 价格")[0] is False
    assert should_reply_to_group(group_cs=gc, group_name="灵指VIP交流群", incoming_text="大家好")[0] is False
    assert should_reply_to_group(group_cs=gc, group_name="灵指VIP交流群", incoming_text="@小灵 怎么买")[0] is True

    # 3. all_keywords vs any_keyword + off-hours reply + voice guidance
    r_all = ServiceScriptRule(
        id="r1",
        subscription_id="s1",
        user_id="u1",
        rule_type="faq_script",
        name="企业对公开票",
        trigger_keywords=["对公", "发票"],
        match_mode="all_keywords",
        reply_template="支持对公转账并开具专票",
        action_type="reply_text",
        priority=50,
        enabled=True,
    )
    assert match_customer_message(message="可以开发票吗", rules=[r_all], escalation_keywords=[])["matched"] is False
    assert match_customer_message(message="支持对公打款开发票吗", rules=[r_all], escalation_keywords=[])["matched"] is True

    sub = ServiceSubscription(
        id="s1",
        user_id="u1",
        wechat_account_name="小灵",
        working_hours_json=wh,
        group_cs_json=gc,
        escalation_keywords=["投诉"],
    )
    off_res = await generate_official_agent_reply(
        sub=sub,
        rules=[],
        customer_name="陈女士",
        incoming_text="在吗",
        now=datetime(2026, 12, 18, 14, 0, tzinfo=timezone.utc),  # 22:00 CST
    )
    assert off_res["source"] == "off_hours"
    assert off_res["reply_text"] == "下班自动回复"

    voice_res = await generate_official_agent_reply(
        sub=sub,
        rules=[],
        customer_name="陈女士",
        incoming_text="[语音]",
        msg_type="voice",
        now=datetime(2026, 12, 18, 2, 0, tzinfo=timezone.utc),  # 10:00 CST
    )
    assert voice_res["source"] == "media_guidance"
    assert "打字" in voice_res["reply_text"]

    # 4. Smart A11y UI locator
    dual_obs = ObservationEnvelope(
        screen_w=1080,
        screen_h=2400,
        nodes=[
            UiNode(text="微信", bounds=[180, 1800, 420, 2000]),
            UiNode(text="微信分身", bounds=[640, 1800, 900, 2000]),
        ],
    )
    c_primary = find_dual_app_choice(dual_obs, "primary")
    c_clone = find_dual_app_choice(dual_obs, "clone")
    assert c_primary is not None and c_primary[0] < 400
    assert c_clone is not None and c_clone[0] > 600

    search_obs = ObservationEnvelope(
        screen_w=1080,
        screen_h=2400,
        nodes=[
            UiNode(cls="android.widget.EditText", text="张老板", bounds=[120, 100, 900, 200]),
            UiNode(cls="android.widget.TextView", text="张老板", bounds=[200, 480, 600, 560]),
        ],
    )
    row = find_search_result_row(search_obs, "张老板")
    assert row is not None and row[1] > 180

    chat_obs = ObservationEnvelope(
        screen_w=1080,
        screen_h=2400,
        nodes=[
            UiNode(text="张老板", bounds=[200, 80, 500, 160]),
            UiNode(cls="android.widget.EditText", text="", bounds=[150, 2200, 820, 2340]),
            UiNode(cls="android.widget.Button", text="发送", bounds=[860, 2200, 1040, 2340]),
        ],
    )
    assert verify_chat_title(chat_obs, "张老板")[0] is True
    assert verify_chat_title(chat_obs, "李四")[0] is False
    inp_pos, send_pos = find_chat_input_and_send(chat_obs)
    assert inp_pos[1] > 900 and send_pos[0] > 800

    def _input_obs(text: str, *, hint: str = "输入消息", flags: list[str] | None = None, btn_text: str = "发送") -> ObservationEnvelope:
        return ObservationEnvelope(
            screen_w=1080,
            screen_h=2400,
            nodes=[
                UiNode(cls="android.widget.EditText", text=text, hint=hint, flags=flags or [], bounds=[150, 2200, 820, 2340]),
                UiNode(cls="android.widget.Button", text=btn_text, bounds=[860, 2200, 1040, 2340]),
            ],
        )

    assert inspect_chat_input_state(_input_obs("测" * 239 + " ", btn_text=" 发送 "))["input_text"] == "测" * 239 + " "
    assert inspect_chat_input_state(_input_obs(" 发送 ", btn_text=" 发送 "))["send_pos"] is not None
    assert inspect_chat_input_state(_input_obs(" \n "))["has_draft"] is True
    assert inspect_chat_input_state(_input_obs(" \n "))["input_text"] == " \n "
    assert inspect_chat_input_state(_input_obs("输入消息 "))["has_draft"] is True
    assert inspect_chat_input_state(_input_obs("输入消息", hint=""))["has_draft"] is True
    assert inspect_chat_input_state(_input_obs("输入消息", hint="输入消息"))["has_draft"] is True
    assert inspect_chat_input_state(_input_obs("输入消息", hint="输入消息"))["input_text"] == "输入消息"
    assert inspect_chat_input_state(_input_obs("输入消息", hint="输入消息", flags=["hint"]))["has_draft"] is True
    assert inspect_chat_input_state(_input_obs("输入消息", hint="输入消息", flags=["hint"]))["input_text"] == "输入消息"
    assert inspect_chat_input_state(_input_obs("", flags=["showing_hint"]))["has_draft"] is False
    assert inspect_chat_input_state(_input_obs("", flags=["showing_hint"]))["input_text"] == ""
    assert inspect_chat_input_state(_input_obs("输入消息", hint="输入消息", flags=["showing_hint"]))["has_draft"] is False
    assert inspect_chat_input_state(_input_obs("可按住 转文字", flags=["showing_hint"]))["has_draft"] is False


@pytest.mark.asyncio
async def test_wechat_cs_patrol_mode_isolation_takeover_side_effects_and_exports(tmp_path):
    from sqlalchemy import select

    from app.api.v1.services import _AGENT_LIVE_STATE
    from app.db.models import Device, Task, TaskBlueprint, WeChatCsCustomer
    from app.services.wechat_cs_engine import execute_rule_side_effects, get_or_create_customer
    from app.services.wechat_ui_locator import device_exec_lock

    db_path = tmp_path / "wechat_cs_full.db"
    app = create_app(
        database_url=f"sqlite+aiosqlite:///{db_path}",
        redis_url="",
        bootstrap_demo=True,
        start_background_loops=False,
    )
    async with app.router.lifespan_context(app):
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            login = await client.post("/api/v1/auth/dev-login", json={"username": "demo_admin", "role": "admin"})
            hdr = {"Authorization": f"Bearer {login.json()['access_token']}"}

            # Configure working hours, group CS, escalation webhook/email, and auto-reply patrol
            cfg = await client.put(
                "/api/v1/services/wechat-cs/config",
                headers=hdr,
                json={
                    "mode": "hybrid",
                    "wechat_account_name": "小灵客服",
                    "auto_reply_enabled": True,
                    "poll_interval_sec": 15,
                    "escalation_notify_webhook": "memory://wechat-cs-alert",
                    "escalation_notify_email": "ops@touchlink.test",
                    "working_hours": {
                        "enabled": False,
                        "start": "09:00",
                        "end": "21:00",
                        "off_hours_reply": "值守留言",
                    },
                    "group_cs": {
                        "enabled": True,
                        "whitelist_groups": ["VIP客户群"],
                        "reply_on_mention_only": True,
                        "bot_mention_names": ["小灵"],
                    },
                },
            )
            assert cfg.status_code == 200
            sub_data = cfg.json()["subscription"]
            assert sub_data["group_cs"]["enabled"] is True
            assert sub_data["escalation_notify_webhook"] == "memory://wechat-cs-alert"

            # Mode isolation: official_agent blocks MCP (403); external_mcp blocks run-now (409)
            rot = await client.post("/api/v1/services/wechat-cs/mcp-token/rotate", headers=hdr)
            mcp_hdr = {"Authorization": f"Bearer {rot.json()['mcp_token']}"}

            await client.put("/api/v1/services/wechat-cs/config", headers=hdr, json={"mode": "official_agent"})
            blocked_mcp = await client.post(
                "/mcp/wechat-cs",
                headers=mcp_hdr,
                json={"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"clientInfo": {"name": "Bot"}}},
            )
            assert blocked_mcp.status_code == 403

            await client.put("/api/v1/services/wechat-cs/config", headers=hdr, json={"mode": "external_mcp"})
            blocked_run = await client.post("/api/v1/services/wechat-cs/run-now", headers=hdr, json={"dry_run": True})
            assert blocked_run.status_code == 409

            # Switch back to hybrid and connect MCP Agent
            await client.put("/api/v1/services/wechat-cs/config", headers=hdr, json={"mode": "hybrid"})
            init = await client.post(
                "/mcp/wechat-cs",
                headers=mcp_hdr,
                json={"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"clientInfo": {"name": "WagieBot", "version": "2.0"}}},
            )
            assert init.status_code == 200
            sid = init.headers["mcp-session-id"]
            mcp_s = {**mcp_hdr, "Mcp-Session-Id": sid}

            # Verify 11 MCP tools including new customer CRM & chat history tools
            tl = await client.post("/mcp/wechat-cs", headers=mcp_s, json={"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}})
            names = [t["name"] for t in tl.json()["result"]["tools"]]
            assert "wechat_cs_list_customers" in names
            assert "wechat_cs_set_customer_state" in names
            assert "wechat_cs_get_chat_history" in names
            assert len(names) == 11

            # Escalate via MCP -> triggers takeover mute + webhook delivery
            esc_call = await client.post(
                "/mcp/wechat-cs",
                headers=mcp_s,
                json={
                    "jsonrpc": "2.0",
                    "id": 3,
                    "method": "tools/call",
                    "params": {
                        "name": "wechat_cs_log_escalation",
                        "arguments": {"customer_name": "赵总", "incoming_text": "我要退款", "reason": "售后退款"},
                    },
                },
            )
            assert esc_call.status_code == 200
            assert any(e["event"] == "wechat_cs.escalation" for e in app.state.webhooks.delivered_log)

            # Simulator must respect human takeover mute for 赵总
            sim_muted = await client.post(
                "/api/v1/services/wechat-cs/simulate",
                headers=hdr,
                json={"customer_name": "赵总", "message": "有人吗"},
            )
            assert sim_muted.status_code == 200
            assert sim_muted.json()["source"] == "human_takeover"
            assert sim_muted.json()["action_type"] == "skip"

            # Verify persisted MCP events survive in-memory telemetry reset
            _AGENT_LIVE_STATE.clear()
            ws_after_restart = (await client.get("/api/v1/services/wechat-cs", headers=hdr)).json()
            assert len(ws_after_restart["subscription"]["agent_runtime"]["recent_events"]) >= 1

            # List & resume customer via REST API
            cust_list = (await client.get("/api/v1/services/wechat-cs/customers?only_takeover=true", headers=hdr)).json()["items"]
            assert len(cust_list) == 1 and cust_list[0]["customer_name"] == "赵总"
            cust_id = cust_list[0]["id"]
            resumed = await client.put(
                f"/api/v1/services/wechat-cs/customers/{cust_id}",
                headers=hdr,
                json={"human_takeover": False, "tags": ["高价值客户", "已安抚"]},
            )
            assert resumed.status_code == 200
            assert resumed.json()["human_takeover"] is False
            assert "高价值客户" in resumed.json()["tags"]

            # Test rule side effects (tag_customer + run_blueprint) directly
            async with app.state.db.session_factory() as session:
                from app.db.models import ServiceSubscription

                sub_obj = await session.get(ServiceSubscription, sub_data["id"])
                bp = TaskBlueprint(
                    code="bp_send_brochure",
                    name="发送产品画册",
                    description="自动发送产品资料",
                    app_group_code="workflow_dsl",
                )
                session.add(bp)
                await session.flush()
                cust_obj = await get_or_create_customer(session, sub=sub_obj, customer_name="孙女士")
                fx_tag = await execute_rule_side_effects(
                    session,
                    sub=sub_obj,
                    customer=cust_obj,
                    decision={"action_type": "tag_customer", "action_params": {"tags": ["意向大客户"]}, "matched_rule_name": "大客户"},
                    incoming_text="批量采购20台",
                )
                assert "意向大客户" in fx_tag["detail"]
                fx_bp = await execute_rule_side_effects(
                    session,
                    sub=sub_obj,
                    customer=cust_obj,
                    decision={"action_type": "run_blueprint", "action_params": {"blueprint_id": bp.id}, "matched_rule_name": "发画册"},
                    incoming_text="发一下画册",
                )
                assert fx_bp["dispatched_task_id"]
                created_bp_task = await session.get(Task, fx_bp["dispatched_task_id"])
                assert created_bp_task is not None and created_bp_task.blueprint_id == bp.id
                await session.commit()

            # Test rule export & bulk import
            exp_rules = (await client.get("/api/v1/services/wechat-cs/rules/export", headers=hdr)).json()
            assert len(exp_rules["rules"]) >= 4
            imp_res = await client.post(
                "/api/v1/services/wechat-cs/rules/import",
                headers=hdr,
                json={
                    "replace_existing": False,
                    "rules": [
                        {
                            "name": "导入测试规则",
                            "rule_type": "faq_script",
                            "match_mode": "all_keywords",
                            "trigger_keywords": ["保修", "几年"],
                            "reply_template": "硬件享 1 年质保，7 天无理由退换。",
                            "action_type": "reply_text",
                            "priority": 45,
                        }
                    ],
                },
            )
            assert imp_res.status_code == 200
            assert imp_res.json()["imported_count"] == 1

            # Test paginated/filtered logs & CSV export
            logs_res = await client.get("/api/v1/services/wechat-cs/logs?page=1&page_size=10&status=escalated", headers=hdr)
            assert logs_res.status_code == 200
            assert logs_res.json()["total"] >= 1
            csv_res = await client.get("/api/v1/services/wechat-cs/logs/export?status=escalated", headers=hdr)
            assert csv_res.status_code == 200
            assert "text/csv" in csv_res.headers["content-type"]
            assert "赵总" in csv_res.text

            # Test 24h auto-patrol scheduler tick_once with simulated connected device + device_exec_lock
            class _FakeWs:
                def __init__(self, dev_id: str) -> None:
                    self._dev = dev_id

                def is_connected(self, dev_id: str) -> bool:
                    return dev_id == self._dev

                def connected_device_ids(self) -> list[str]:
                    return [self._dev]

            app.state.wechat_cs_patrol.ws_hub = _FakeWs("phone-cs-01")
            await client.put("/api/v1/services/wechat-cs/config", headers=hdr, json={"bound_device_id": "phone-cs-01"})

            # When device is locked by MCP, patrol skips cleanly
            ok_lock, _ = await device_exec_lock.try_acquire("phone-cs-01", "mcp:test")
            assert ok_lock is True
            assert await app.state.wechat_cs_patrol.tick_once() == []
            await device_exec_lock.release("phone-cs-01", "mcp:test")

            # Once unlocked, patrol dispatches a queued wechat_cs_agent task!
            dispatched = await app.state.wechat_cs_patrol.tick_once()
            assert len(dispatched) == 1
            # Immediate second tick respects poll_interval_sec & busy task guard -> no duplicate dispatch
            assert await app.state.wechat_cs_patrol.tick_once() == []


@pytest.mark.asyncio
async def test_wechat_cs_handler_multi_customer_loop_and_dedup(tmp_path):
    from app.core.protocol import ObservationEnvelope, RpcExecutionResult, UiNode
    from app.db.models import ServiceSubscription, User
    from app.handlers.base import AppGroupConfig, TaskRuntimeContext
    from app.handlers.wechat_cs_agent import WeChatCustomerServiceHandler
    from app.services.wechat_cs_engine import ensure_wechat_cs_subscription

    db_path = tmp_path / "wechat_cs_handler.db"
    app = create_app(
        database_url=f"sqlite+aiosqlite:///{db_path}",
        redis_url="",
        bootstrap_demo=True,
        start_background_loops=False,
    )
    async with app.router.lifespan_context(app):
        async with app.state.db.session_factory() as session:
            from sqlalchemy import select

            user = (await session.execute(select(User).limit(1))).scalar_one()
            sub, _ = await ensure_wechat_cs_subscription(session, user=user)
            await session.commit()
            sub_id, user_id, tenant_id = sub.id, user.id, user.tenant_id or ""

        handler = WeChatCustomerServiceHandler(db_override=app.state.db, webhooks=app.state.webhooks)
        # Force deterministic A11y path without remote LLM calls
        handler.llm.api_key = ""
        grp = AppGroupConfig(
            code="wechat_cs_agent",
            name="WeChat CS",
            target_packages=["com.tencent.mm"],
            policy={"humanize": "stealth"},
            handler_type="wechat_cs_agent",
            handler_config={},
        )

        def make_ctx(state: dict) -> TaskRuntimeContext:
            return TaskRuntimeContext(
                task_id="t1",
                tenant_id=tenant_id,
                device_id="dev-1",
                app_group_code="wechat_cs_agent",
                input_payload={"subscription_id": sub_id, "user_id": user_id, "max_replies": 2, "dry_run": False},
                context_state=state,
                step_count=1,
                max_steps=20,
            )

        # Home list with 2 unread customers (A11y fallback)
        home_obs = ObservationEnvelope(
            screen_w=1080,
            screen_h=2400,
            nodes=[
                UiNode(text="客户A 未读 多少钱", bounds=[100, 360, 900, 480]),
                UiNode(text="客户B 未读 安全吗", bounds=[100, 560, 900, 680]),
                UiNode(text="微信", bounds=[50, 2240, 220, 2360]),
                UiNode(text="通讯录", bounds=[300, 2240, 500, 2360]),
            ],
        )
        # Step 1: pick 客户A
        d1 = await handler.on_observation(make_ctx({"stage": "check_wechat_home", "handled": [], "visited_customers": []}), grp, home_obs, RpcExecutionResult(ok=True))
        assert d1.kind == "exec" and d1.context_patch["active_customer"] == "客户A"

        # Step 2: reply to 客户A -> stage becomes return_to_home because max_replies=2!
        chat_a_obs = ObservationEnvelope(
            screen_w=1080,
            screen_h=2400,
            nodes=[
                UiNode(text="客户A", bounds=[200, 80, 500, 150]),
                UiNode(cls="android.widget.EditText", text="", bounds=[150, 2200, 820, 2340]),
                UiNode(cls="android.widget.Button", text="发送", bounds=[860, 2200, 1040, 2340]),
            ],
        )
        d2 = await handler.on_observation(make_ctx(d1.context_patch), grp, chat_a_obs, RpcExecutionResult(ok=True))
        assert d2.kind == "batch"
        assert d2.context_patch["stage"] == "return_to_home"
        assert len(d2.context_patch["handled"]) == 1

        # Step 3: return_to_home back on home_obs -> skips visited 客户A and picks 客户B!
        d3 = await handler.on_observation(make_ctx(d2.context_patch), grp, home_obs, RpcExecutionResult(ok=True))
        assert d3.kind == "exec" and d3.context_patch["active_customer"] == "客户B"

        # Step 4: reply to 客户B -> reaches max_replies=2, stage becomes done!
        chat_b_obs = ObservationEnvelope(
            screen_w=1080,
            screen_h=2400,
            nodes=[
                UiNode(text="客户B", bounds=[200, 80, 500, 150]),
                UiNode(cls="android.widget.EditText", text="", bounds=[150, 2200, 820, 2340]),
                UiNode(cls="android.widget.Button", text="发送", bounds=[860, 2200, 1040, 2340]),
            ],
        )
        d4 = await handler.on_observation(make_ctx(d3.context_patch), grp, chat_b_obs, RpcExecutionResult(ok=True))
        assert d4.kind == "batch"
        assert d4.context_patch["stage"] == "done"
        assert len(d4.context_patch["handled"]) == 2

        # Step 5: Second patrol with same message from 客户A -> anti-duplicate protection skips!
        d_dup = await handler.on_observation(
            make_ctx({"stage": "read_and_reply", "active_customer": "客户A", "preview_text": "客户A 未读 多少钱", "handled": [], "visited_customers": ["客户A"]}),
            grp,
            chat_a_obs,
            RpcExecutionResult(ok=True),
        )
        assert d_dup.kind == "exec"
        assert d_dup.context_patch["handled"][0]["skipped"] is True
        assert "防重复回复" in d_dup.context_patch["handled"][0]["reason"]


@pytest.mark.asyncio
async def test_wechat_cs_mcp_device_tools_use_android_supported_rpc_methods(tmp_path):
    """
    Regression guard: every RPC that /mcp/wechat-cs live-device tools send to the phone
    must use a method name the Android RpcDispatcher actually implements
    (see android_agent RpcDispatcher.kt: device.capabilities / device.list_apps /
    observe.snapshot / action.exec / action.batch / env.reset).
    A wrong name (e.g. action.execute / device.observe) makes the device answer
    -32601 METHOD_NOT_FOUND and the tool call fails on real hardware.
    """
    db_path = tmp_path / "wechat_cs_dev_tools.db"
    app = create_app(
        database_url=f"sqlite+aiosqlite:///{db_path}",
        redis_url="",
        bootstrap_demo=True,
        start_background_loops=False,
    )
    async with app.router.lifespan_context(app):
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            login = await client.post("/api/v1/auth/dev-login", json={"username": "demo_admin", "role": "admin"})
            hdr = {"Authorization": f"Bearer {login.json()['access_token']}"}

            bind = await client.post(
                "/api/v1/services/wechat-cs/bind-account",
                headers=hdr,
                json={
                    "wechat_account_name": "灵指官方客服-小灵",
                    "wechat_id": "touchlink_cs_01",
                    "wechat_clone_slot": "primary",
                    "device_id": "touchlink-demo-01",
                },
            )
            assert bind.status_code == 200

            rot = await client.post("/api/v1/services/wechat-cs/mcp-token/rotate", headers=hdr)
            mcp_hdr = {"Authorization": f"Bearer {rot.json()['mcp_token']}"}
            init = await client.post(
                "/mcp/wechat-cs",
                headers=mcp_hdr,
                json={
                    "jsonrpc": "2.0",
                    "id": 1,
                    "method": "initialize",
                    "params": {"clientInfo": {"name": "SuperWagie", "version": "1.6.0"}},
                },
            )
            assert init.status_code == 200
            mcp_s = {**mcp_hdr, "Mcp-Session-Id": init.headers["mcp-session-id"]}

            DEVICE_RPC_METHODS = {
                "observe.snapshot",
                "action.exec",
                "action.batch",
                "device.capabilities",
                "device.list_apps",
                "env.reset",
            }
            calls: list[dict[str, str]] = []

            class _SimulatedAndroidWs:
                """Attached to the REAL DeviceWsHub; speaks Android RpcDispatcher JSON-RPC with nested observation."""

                def __init__(self, hub, dev_id: str) -> None:
                    self._hub = hub
                    self._dev = dev_id
                    self._screen = "home"
                    self._search_text = ""
                    self._draft_text = ""
                    self._sent_bubbles: list[str] = []

                def _current_obs(self) -> dict:
                    base = {
                        "ts_ms": 1766200000000,
                        "snapshot_id": "snap_1",
                        "pkg": "com.tencent.mm",
                        "screen_w": 1080,
                        "screen_h": 2400,
                        "screenshot_b64": "",
                    }
                    if self._screen == "home":
                        base["nodes"] = [
                            {"cls": "android.widget.TextView", "text": "搜索", "bounds": [780, 40, 860, 100]},
                            {"cls": "android.widget.TextView", "text": "张老板 未读 什么时候发货？", "bounds": [80, 200, 920, 280]},
                            {"cls": "android.widget.TextView", "text": "微信", "bounds": [50, 920, 200, 980]},
                            {"cls": "android.widget.TextView", "text": "通讯录", "bounds": [300, 920, 450, 980]},
                        ]
                    elif self._screen == "search":
                        nodes = [
                            {"cls": "android.widget.EditText", "text": self._search_text or "搜索", "bounds": [120, 50, 880, 110]},
                        ]
                        if self._search_text == "张老板":
                            nodes.append({"cls": "android.widget.TextView", "text": "张老板", "bounds": [160, 220, 620, 280]})
                        base["nodes"] = nodes
                    elif self._screen == "chat":
                        nodes = [
                            {"cls": "android.widget.TextView", "text": "张老板", "bounds": [180, 50, 480, 105]},
                            {"cls": "android.widget.TextView", "text": "什么时候发货？", "bounds": [120, 260, 620, 320]},
                        ]
                        for idx, msg in enumerate(self._sent_bubbles):
                            y = 380 + idx * 80
                            nodes.append({"cls": "android.widget.TextView", "text": msg, "bounds": [340, y, 920, y + 60]})
                        nodes.extend([
                            {"cls": "android.widget.EditText", "text": self._draft_text, "bounds": [140, 910, 780, 980]},
                            {"cls": "android.widget.Button", "text": "发送", "bounds": [840, 910, 980, 980]},
                        ])
                        base["nodes"] = nodes
                    else:
                        base["nodes"] = []
                    return base

                async def send_json(self, frame: dict) -> None:
                    method = frame.get("method", "")
                    params = frame.get("params") or {}
                    assert method in DEVICE_RPC_METHODS, (
                        f"RPC method '{method}' is not supported by android RpcDispatcher "
                        f"(supported: {sorted(DEVICE_RPC_METHODS)})"
                    )
                    action = params.get("action") or {}
                    act_type = str(action.get("type") or "")
                    calls.append({"device_id": self._dev, "method": method, "action_type": act_type})

                    if method == "observe.snapshot":
                        result = {"ok": True, "observation": self._current_obs()}
                    elif method == "action.exec":
                        if act_type == "open_app":
                            self._screen = "home"
                        elif act_type == "tap":
                            x, y = int(action.get("x", 0)), int(action.get("y", 0))
                            if self._screen == "home" and y < 160 and x > 700:
                                self._screen = "search"
                                self._search_text = ""
                            elif self._screen == "search" and 180 <= y <= 320:
                                self._screen = "chat"
                            elif self._screen == "chat" and y >= 880 and x >= 800:
                                if self._draft_text:
                                    self._sent_bubbles.append(self._draft_text)
                                    self._draft_text = ""
                        elif act_type == "set_text":
                            txt = str(action.get("text") or "")
                            if self._screen == "search":
                                self._search_text = txt
                            elif self._screen == "chat":
                                self._draft_text = txt
                        elif act_type == "press_back":
                            self._screen = "home"
                        result = {"ok": True, "executor_actual": "esp32", "latency_ms": 18}
                        if params.get("return_observe"):
                            result["observation"] = self._current_obs()
                    else:
                        result = {"ok": True}

                    self._hub.resolve_response(self._dev, {"jsonrpc": "2.0", "id": frame["id"], "result": result})

                async def close(self, code: int = 1000, reason: str = "") -> None:
                    return None

            hub = app.state.ws_hub
            await hub.attach("touchlink-demo-01", _SimulatedAndroidWs(hub, "touchlink-demo-01"))
            hub.mark_registered("touchlink-demo-01", supported_methods=sorted(DEVICE_RPC_METHODS))

            async def call_tool(name: str, arguments: dict) -> dict:
                res = await client.post(
                    "/mcp/wechat-cs",
                    headers=mcp_s,
                    json={
                        "jsonrpc": "2.0",
                        "id": 2,
                        "method": "tools/call",
                        "params": {"name": name, "arguments": arguments},
                    },
                )
                assert res.status_code == 200, res.text
                result = res.json()["result"]
                assert result.get("isError") is not True, result["content"][0]["text"]
                return json.loads(result["content"][0]["text"])

            # 1. wechat_cs_check_unread: open WeChat (action.exec) + observe (observe.snapshot)
            prof = await call_tool("wechat_cs_check_unread", {"include_screenshot": False})
            assert prof["device_id"] == "touchlink-demo-01"
            assert prof["wechat_account"] == "灵指官方客服-小灵"
            assert prof["package"] == "com.tencent.mm"
            assert len(prof["nodes_sample"]) >= 3

            # 2. wechat_cs_open_and_read_chat: search chain + title verification, then observe chat
            chat = await call_tool("wechat_cs_open_and_read_chat", {"customer_name": "张老板", "include_screenshot": False})
            assert chat["customer_name"] == "张老板"
            assert any(n.get("text") == "张老板" for n in chat["nodes"])

            # 3. wechat_cs_send_reply: open chat, set_text + tap send, verify UI bubble & persist reply state
            sent = await call_tool(
                "wechat_cs_send_reply",
                {
                    "customer_name": "张老板",
                    "reply_text": "现货 24 小时内顺丰发出！",
                    "incoming_text": "什么时候发货？",
                    "matched_rule_name": "发货时效说明",
                    "client_request_id": "req-demo-001",
                },
            )
            assert sent["ok"] is True and sent["reply_text"] == "现货 24 小时内顺丰发出！"
            assert sent["status"] == "ui_displayed"
            assert sent["delivery_confidence"] == "ui_verified"

            # 4. wechat_cs_execute_action: single passthrough device action
            act = await call_tool("wechat_cs_execute_action", {"action": {"type": "press_back"}, "humanize": "stealth"})
            assert act["ok"] is True

            # Every RPC the four tools issued is a method the device implements,
            # observations went via observe.snapshot and actions via action.exec.
            assert calls, "expected live-device tools to issue RPC calls to the phone"
            methods = {c["method"] for c in calls}
            assert methods <= DEVICE_RPC_METHODS
            assert "action.execute" not in methods and "device.observe" not in methods
            observe_calls = [c for c in calls if c["method"] == "observe.snapshot"]
            action_calls = [c for c in calls if c["method"] == "action.exec"]
            assert observe_calls and all(c["action_type"] == "" for c in observe_calls)
            assert {c["action_type"] for c in action_calls} >= {"open_app", "set_text", "tap", "press_back"}

            # Reply was audited with the MCP actor and verified status
            logs = (await client.get("/api/v1/services/wechat-cs/logs?page=1&page_size=10", headers=hdr)).json()
            assert any(
                item["actor"] == "external_mcp"
                and item["action_taken"] == "reply_text"
                and item["customer_name"] == "张老板"
                and item["status"] == "ui_displayed"
                for item in logs["items"]
            )
