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
