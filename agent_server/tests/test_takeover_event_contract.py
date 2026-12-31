"""Channel events must use the same conversation reference as verified inbound messages."""
import secrets

import pytest
from httpx import ASGITransport, AsyncClient

from app.core.security import hash_secret
from app.db.models import ServiceSubscription, User, WeChatCsCustomer
from app.main import create_app


@pytest.mark.parametrize("verified,version", [(True, 2), (False, 2), (True, 1)])
async def test_takeover_and_release_emit_only_current_verified_ref(tmp_path, verified, version):
    app = create_app(database_url=f"sqlite+aiosqlite:///{tmp_path}/events.db", redis_url="",
                     bootstrap_demo=False, start_background_loops=False)
    async with app.router.lifespan_context(app):
        token = "tl_mcp_" + secrets.token_hex(16)
        async with app.state.db.session_factory() as session:
            session.add_all([
                User(id="u", username="fixture"),
                ServiceSubscription(id="sub", user_id="u", service_code="wechat_cs", status="active",
                                    channel_type="device_wechat", mcp_token_hash=hash_secret(token), binding_version=2),
                WeChatCsCustomer(id="cust", user_id="u", subscription_id="sub", customer_name="fixture",
                                 stable_contact_id="fixture02", stable_contact_verified=verified,
                                 stable_contact_binding_version=version),
            ])
            await session.commit()
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test",
                               headers={"X-API-Key": token}) as http:
            for action in ("takeover", "release"):
                result = await http.post(f"/api/v1/services/wechat-cs/channel/customers/stable:fixture02/{action}",
                                         json={"subscription_id": "sub"})
                assert result.status_code == 200
                event = result.json()["event"]
                assert event["event_type"] == "takeover_changed" and event["customer_id"] == "cust"
                assert event["meta"]["human_takeover"] is (action == "takeover")
                expected = "stable:fixture02" if verified and version == 2 else None
                assert event["meta"].get("customer_ref") == expected
