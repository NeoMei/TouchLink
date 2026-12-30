from __future__ import annotations

import pytest
from httpx import ASGITransport, AsyncClient

from app.main import create_app
from app.services.unihub_client import UniHubClient, UniHubDeviceSession


class FakeUniHubClient(UniHubClient):
    """Deterministic fake UniHub server for end-to-end auth & recharge tests."""

    def __init__(self) -> None:
        super().__init__(
            origin="https://unihub.test",
            app_id="11111111-2222-4333-8444-555555555555",
            client_secret="sec_test_secret_1234567890",
        )

    async def exchange_web_code(self, code: str, redirect_uri: str | None = None) -> dict:
        if code != "valid_code_123":
            raise RuntimeError("invalid_code")
        return {"userId": "uh-user-web-001", "registrationEmail": "ops@unihub.test"}

    async def get_device_session(self, device_bearer: str) -> UniHubDeviceSession:
        if device_bearer == "uh_dev_tok_publisher":
            return UniHubDeviceSession(
                user_id="uh-user-pub-001",
                name="悬赏发布者Alice",
                email="alice@unihub.test",
                phone="8613800138001",
                account_id="acc-alice-001",
                access_tier="paid",
                usage_mode="paid",
                expires_at="2026-12-31T00:00:00Z",
            )
        if device_bearer == "uh_dev_tok_worker":
            return UniHubDeviceSession(
                user_id="uh-user-wrk-002",
                name="执行者Bob",
                email="bob@unihub.test",
                phone="8613800138002",
                account_id="acc-bob-002",
                access_tier="paid",
                usage_mode="paid",
                expires_at="2026-12-31T00:00:00Z",
            )
        raise RuntimeError("invalid_token")

    async def get_device_store(self, device_bearer: str) -> dict:
        return {
            "wallet": {"availableMinor": "5000"},
            "topups": [
                {"id": "tp_unihub_001", "status": "paid", "provider": "wechat", "amountMinor": "2000"},
                {"id": "tp_unihub_pending", "status": "pending", "provider": "alipay", "amountMinor": "5000"},
            ],
            "orders": [
                {"id": "ord_unihub_001", "orderNo": "UH20261217001", "status": "fulfilled", "tierId": "touchlink_bounty_50", "paidMinor": "5000"},
            ],
        }


@pytest.mark.asyncio
async def test_unihub_auth_recharge_recording_bounty_and_reward_claim(tmp_path):
    db_path = tmp_path / "platform.db"
    app = create_app(
        database_url=f"sqlite+aiosqlite:///{db_path}",
        redis_url="",
        bootstrap_demo=True,
        start_background_loops=False,
    )
    app.state.unihub = FakeUniHubClient()

    async with app.router.lifespan_context(app):
        transport = ASGITransport(app=app)
        async with AsyncClient(transport=transport, base_url="http://test") as client:
            # 1. Public UniHub config exposed cleanly
            cfg = (await client.get("/api/v1/auth/unihub/config")).json()
            assert cfg["unihub_enabled"] is True
            assert cfg["web_sso_enabled"] is True

            # 2. Publisher signs in via UniHub Native Device Bearer -> auto provisions phone device!
            pub_login = await client.post(
                "/api/v1/auth/unihub/device-exchange",
                json={
                    "unihub_access_token": "uh_dev_tok_publisher",
                    "model_name": "Pixel 9 Pro",
                    "auto_provision_device": True,
                },
            )
            assert pub_login.status_code == 200
            pub_data = pub_login.json()
            assert pub_data["user"]["unihub_user_id"] == "uh-user-pub-001"
            assert pub_data["device"]["device_id"].startswith("tl-")
            assert pub_data["device"]["device_token"].startswith("devtok_")
            pub_headers = {"Authorization": f"Bearer {pub_data['access_token']}"}

            # 3. Verify built-in wechat_video_archive blueprint & starter tasks are immediately visible!
            admin_login = await client.post("/api/v1/auth/dev-login", json={"username": "demo_admin", "role": "admin"})
            assert admin_login.status_code == 200
            admin_headers = {"Authorization": f"Bearer {admin_login.json()['access_token']}"}

            bps = (await client.get("/api/v1/blueprints", headers=admin_headers)).json()
            bp_codes = {b["code"] for b in bps}
            assert "wechat_video_archive" in bp_codes
            assert "public_info_verify_dsl" in bp_codes

            bounties = (await client.get("/api/v1/bounties", headers=admin_headers)).json()
            assert any(b["blueprint_code"] == "wechat_video_archive" for b in bounties)

            # 4. Publisher syncs UniHub paid topup (¥20) + fulfilled order (¥50) = ¥70 (7000 cents), idempotently!
            sync1 = await client.post(
                "/api/v1/wallet/unihub/sync",
                headers=pub_headers,
                json={"unihub_access_token": "uh_dev_tok_publisher"},
            )
            assert sync1.status_code == 200
            assert sync1.json()["synced_count"] == 2
            assert sync1.json()["synced_total_cents"] == 7000
            assert sync1.json()["wallet"]["available_cents"] == 7000

            # Second sync MUST be 100% idempotent (0 double-credit)
            sync2 = await client.post(
                "/api/v1/wallet/unihub/sync",
                headers=pub_headers,
                json={"unihub_access_token": "uh_dev_tok_publisher"},
            )
            assert sync2.status_code == 200
            assert sync2.json()["synced_count"] == 0
            assert sync2.json()["wallet"]["available_cents"] == 7000

            # 5. Publisher records & uploads a custom App recording -> compiled into Workflow DSL blueprint
            rec_resp = await client.post(
                "/api/v1/blueprints/recordings",
                headers=pub_headers,
                json={
                    "name": "公开价格采集示范",
                    "description": "录制商品搜索与价格提取",
                    "visibility": "public",
                    "events": [
                        {"op": "open_app", "pkg": "com.example.shop", "name": "打开商城"},
                        {"op": "set_text", "pkg": "com.example.shop", "text": "蓝牙耳机", "is_variable": True, "var_name": "keyword", "name": "输入搜索词"},
                        {"op": "extract_text", "pkg": "com.example.shop", "is_extract": True, "extract_key": "prices", "name": "提取价格列表"},
                    ],
                },
            )
            assert rec_resp.status_code == 201
            rec_bp = rec_resp.json()
            assert rec_bp["source_type"] == "recorded_dsl"
            assert "keyword" in rec_bp["input_schema_json"]
            assert len(rec_bp["dsl_json"]["steps"]) == 3

            # 6. Publisher posts a public C2C bounty from the recorded blueprint (2 slots x ¥10 = ¥20 + 5% fee ¥1 = ¥21 frozen)
            bnt_resp = await client.post(
                "/api/v1/bounties",
                headers=pub_headers,
                json={
                    "blueprint_id": rec_bp["id"],
                    "title": "帮我采集蓝牙耳机实时公开价",
                    "visibility": "public",
                    "dispatch_mode": "pull_marketplace",
                    "input_payload": {"keyword": "蓝牙耳机"},
                    "quota_total": 2,
                    "reward_cents": 1000,
                    "hw_bonus_cents": 0,
                    "verify_mode": "auto",
                },
            )
            assert bnt_resp.status_code == 201
            bounty = bnt_resp.json()
            assert bounty["escrow_total_cents"] == 2100

            pub_wallet = (await client.get("/api/v1/wallet", headers=pub_headers)).json()["wallet"]
            assert pub_wallet["available_cents"] == 7000 - 2100
            assert pub_wallet["frozen_escrow_cents"] == 2100

            # 7. Worker Bob logs in via UniHub, discovers bounty, claims it, and submits structured result
            wrk_login = await client.post(
                "/api/v1/auth/unihub/device-exchange",
                json={"unihub_access_token": "uh_dev_tok_worker", "model_name": "OnePlus 13"},
            )
            assert wrk_login.status_code == 200
            wrk_headers = {"Authorization": f"Bearer {wrk_login.json()['access_token']}"}

            market = (await client.get("/api/v1/bounties?scope=marketplace", headers=wrk_headers)).json()
            assert any(item["id"] == bounty["id"] for item in market)

            claim = (await client.post(f"/api/v1/bounties/{bounty['id']}/claim", headers=wrk_headers, json={})).json()
            task_id = claim["task_id"]
            assert claim["status"] == "claimed"

            # Submit feedback without device TaskSteps -> anti-fraud attestation routes to manual review!
            sub_resp = await client.post(
                f"/api/v1/executions/{task_id}/submit",
                headers=wrk_headers,
                json={
                    "result_payload": {"prices": ["¥199", "¥249"]},
                    "worker_note": "已真机核验采集",
                },
            )
            assert sub_resp.status_code == 200
            sub = sub_resp.json()
            assert sub["review_status"] == "pending"
            assert sub["auto_verify_score"] < 60

            # Publisher reviews and approves -> escrowed reward becomes claimable!
            rev_resp = await client.post(
                f"/api/v1/submissions/{sub['id']}/review",
                headers=pub_headers,
                json={"decision": "approve", "comment": "数据准确，通过放款"},
            )
            assert rev_resp.status_code == 200
            rev = rev_resp.json()
            assert rev["review_status"] == "approved"
            assert rev["reward_status"] == "claimable"
            assert rev["reward_amount_cents"] == 1000

            # 8. Worker clicks "领取奖励金" -> pending_claim moves to available_cents (idempotent!)
            claim_rw = await client.post("/api/v1/wallet/claim-rewards", headers=wrk_headers, json={})
            assert claim_rw.status_code == 200
            assert claim_rw.json()["claimed_count"] == 1
            assert claim_rw.json()["claimed_total_cents"] == 1000
            assert claim_rw.json()["wallet"]["available_cents"] == 1000
            assert claim_rw.json()["wallet"]["pending_claim_cents"] == 0

            # Double-claim must be 100% idempotent
            claim_rw2 = await client.post("/api/v1/wallet/claim-rewards", headers=wrk_headers, json={})
            assert claim_rw2.status_code == 200
            assert claim_rw2.json()["claimed_count"] == 0
            assert claim_rw2.json()["wallet"]["available_cents"] == 1000

            # 9. Publisher cancels remaining 1 slot -> remaining escrow refunded cleanly!
            cancel_resp = await client.post(f"/api/v1/bounties/{bounty['id']}/cancel", headers=pub_headers)
            assert cancel_resp.status_code == 200
            assert cancel_resp.json()["status"] == "cancelled"
            pub_wallet_after = (await client.get("/api/v1/wallet", headers=pub_headers)).json()["wallet"]
            assert pub_wallet_after["frozen_escrow_cents"] == 0
            assert pub_wallet_after["available_cents"] == 7000 - 1050  # Paid 1 completed slot (1000 + 50 fee)

            # 10. Dashboard overview & Web Handoff URL sanity check
            dash = (await client.get("/api/v1/dashboard/overview", headers=admin_headers)).json()
            assert dash["metrics"]["total_blueprints"] >= 5
            handoff = (
                await client.post("/api/v1/wallet/unihub/handoff-url", headers=pub_headers, json={"action": "recharge"})
            ).json()
            assert handoff["handoff_url"].startswith("https://unihub.test/handoff?")
            assert "action=recharge" in handoff["handoff_url"]


@pytest.mark.asyncio
async def test_unihub_device_exchange_handles_preferred_device_id_owned_by_another_user(tmp_path: Path):
    """
    Regression test for switching UniHub accounts on the same phone:
    When User B logs in while the phone still sends User A's cached `device_id`,
    `/api/v1/auth/unihub/device-exchange` must NOT crash with UNIQUE constraint 500
    and must NOT hijack User A's device; it allocates a distinct device ID for User B.
    """
    db_path = tmp_path / "test_unihub_collision.db"
    app = create_app(
        database_url=f"sqlite+aiosqlite:///{db_path}",
        redis_url="",
        bootstrap_demo=False,
        start_background_loops=False,
    )
    app.state.unihub = FakeUniHubClient()

    async with app.router.lifespan_context(app):
        import httpx

        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
            # User A (publisher) claims `tl-pje110-01`
            login_a = await client.post(
                "/api/v1/auth/unihub/device-exchange",
                json={
                    "unihub_access_token": "uh_dev_tok_publisher",
                    "device_id": "tl-pje110-01",
                    "model_name": "OnePlus PJE110",
                },
            )
            assert login_a.status_code == 200
            dev_a = login_a.json()["device"]
            assert dev_a["device_id"] == "tl-pje110-01"

            # User B (worker) signs in on the same phone sending the cached `tl-pje110-01`
            login_b1 = await client.post(
                "/api/v1/auth/unihub/device-exchange",
                json={
                    "unihub_access_token": "uh_dev_tok_worker",
                    "device_id": "tl-pje110-01",
                    "model_name": "OnePlus PJE110",
                },
            )
            assert login_b1.status_code == 200
            dev_b1 = login_b1.json()["device"]
            assert dev_b1["device_id"] != "tl-pje110-01"
            assert dev_b1["device_token"].startswith("devtok_")

            # User B logs in again sending the same stale `tl-pje110-01` -> reuses User B's own device
            login_b2 = await client.post(
                "/api/v1/auth/unihub/device-exchange",
                json={
                    "unihub_access_token": "uh_dev_tok_worker",
                    "device_id": "tl-pje110-01",
                    "model_name": "OnePlus PJE110",
                },
            )
            assert login_b2.status_code == 200
            assert login_b2.json()["device"]["device_id"] == dev_b1["device_id"]

            # User A still owns `tl-pje110-01` untouched
            login_a2 = await client.post(
                "/api/v1/auth/unihub/device-exchange",
                json={
                    "unihub_access_token": "uh_dev_tok_publisher",
                    "device_id": "tl-pje110-01",
                    "model_name": "OnePlus PJE110",
                },
            )
            assert login_a2.status_code == 200
            assert login_a2.json()["device"]["device_id"] == "tl-pje110-01"



@pytest.mark.asyncio
async def test_device_exchange_preserves_pool_and_parallel_owners(tmp_path):
    import asyncio
    from app.api.v1.auth_unihub import _ensure_user_device
    from app.db.models import Device, User

    app = create_app(database_url=f"sqlite+aiosqlite:///{tmp_path / 'owners.db'}",
                     redis_url="", bootstrap_demo=False, start_background_loops=False)
    async with app.router.lifespan_context(app):
        factory = app.state.db.session_factory
        async with factory() as db:
            db.add(Device(id="pool", token_hash="unchanged"))
            db.add_all(User(id=name, username=name) for name in ("one", "two", "three"))
            await db.commit()

        async def provision(name, preferred):
            async with factory() as db:
                result = await _ensure_user_device(
                    db, user=await db.get(User, name), preferred_device_id=preferred,
                )
                await db.commit()
                return result["device_id"]

        assert await provision("one", "pool") != "pool"
        ids = await asyncio.gather(provision("two", "phone"), provision("three", "phone"))
        assert "phone" in ids and len(set(ids)) == 2
        async with factory() as db:
            pool = await db.get(Device, "pool")
            assert pool.owner_user_id is None and pool.token_hash == "unchanged"
            for device_id, name in zip(ids, ("two", "three")):
                assert (await db.get(Device, device_id)).owner_user_id == name
