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

            # 7. Rotate dedicated MCP token and call /mcp/wechat-cs as an external Agent
            rot = await client.post("/api/v1/services/wechat-cs/mcp-token/rotate", headers=hdr)
            assert rot.status_code == 200
            mcp_tok = rot.json()["mcp_token"]
            mcp_hdr = {"Authorization": f"Bearer {mcp_tok}"}

            init_res = await client.post(
                "/mcp/wechat-cs",
                headers=mcp_hdr,
                json={"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}},
            )
            assert init_res.status_code == 200
            assert init_res.json()["result"]["serverInfo"]["name"] == "touchlink-wechat-cs-mcp"

            tools_res = await client.post(
                "/mcp/wechat-cs",
                headers=mcp_hdr,
                json={"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}},
            )
            tool_names = [t["name"] for t in tools_res.json()["result"]["tools"]]
            assert "wechat_cs_get_profile" in tool_names
            assert "wechat_cs_send_reply" in tool_names
            assert "wechat_cs_list_rules" in tool_names

            prof_res = await client.post(
                "/mcp/wechat-cs",
                headers=mcp_hdr,
                json={"jsonrpc": "2.0", "id": 3, "method": "tools/call", "params": {"name": "wechat_cs_get_profile", "arguments": {}}},
            )
            prof_data = json.loads(prof_res.json()["result"]["content"][0]["text"])
            assert prof_data["wechat_account_name"] == "灵指官方客服-小灵"
            assert prof_data["wechat_id"] == "touchlink_cs_01"

            match_res = await client.post(
                "/mcp/wechat-cs",
                headers=mcp_hdr,
                json={
                    "jsonrpc": "2.0",
                    "id": 4,
                    "method": "tools/call",
                    "params": {"name": "wechat_cs_match_rule", "arguments": {"message": "请问几天到？"}},
                },
            )
            match_data = json.loads(match_res.json()["result"]["content"][0]["text"])
            assert match_data["matched"] is True
            assert "顺丰" in match_data["reply_text"]
