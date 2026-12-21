from __future__ import annotations

import re

import httpx
import pytest
from httpx import ASGITransport, AsyncClient

from app.main import create_app
from app.services.unihub_client import UniHubClient, UniHubDeviceSession, UniHubError, sanitize_upstream_message


def test_sanitize_upstream_message_strips_platform_branding():
    assert sanitize_upstream_message("UNIHUB_ORIGIN / UNIHUB_APP_ID not configured") == "灵指账号服务暂未就绪，请联系管理员"
    assert sanitize_upstream_message("UNIHUB_CONFIG_MISSING: not configured") == "灵指账号服务暂未就绪，请联系管理员"
    assert sanitize_upstream_message("UniHub token does not match current TouchLink user") == "当前登录凭证与 TouchLink 账号不匹配，请重新登录"

    for text, wanted in [
        ("UNIHUB_AUTH_EXPIRED: 请重新登录", "重新登录"),
        ("UNIHUB_INSUFFICIENT_CREDITS: 账户余额不足", "余额不足"),
        ("https://unihub.example.invalid/v1/auth：验证码已过期", "验证码已过期"),
        ("UniHub 支付失败，请换个方式重试", "支付失败"),
        ("UNIHUB_AUTH_EXPIRED", "重新登录"),
        ("UNIHUB_INSUFFICIENT_CREDITS", "余额不足"),
    ]:
        cleaned = sanitize_upstream_message(text)
        assert wanted in cleaned
        assert not re.search(r"uni[ ._-]*hub|归一|_[A-Z]", cleaned, re.I)

    pw_cleaned = sanitize_upstream_message("请求 https://unihub.quukk.com/api/device/native/login 失败：密码错误，还可尝试 3 次")
    assert not re.search(r"uni[ ._-]*hub|归一|_[A-Z]", pw_cleaned, re.I)
    assert "密码错误，还可尝试 3 次" in pw_cleaned


@pytest.mark.asyncio
async def test_unihub_client_sanitizes_upstream_http_errors(monkeypatch):
    async def post(client, url, **kwargs):
        return httpx.Response(
            401,
            json={"error": "invalid_credentials", "message": "UniHub 账号或密码错误，请重试"},
        )

    monkeypatch.setattr(httpx.AsyncClient, "post", post)
    uh = UniHubClient(origin="https://unihub.test", app_id="app-1")
    with pytest.raises(UniHubError) as exc_info:
        await uh.native_password_login(identifier_type="email", identifier="a@b.com", password="bad")
    assert exc_info.value.error_code == "invalid_credentials"
    assert "unihub" not in exc_info.value.detail.lower()
    assert "账号或密码错误，请重试" in exc_info.value.detail


class _FailingOrMinimalFakeUniHub(UniHubClient):
    def __init__(self, *, configured: bool = True) -> None:
        super().__init__(
            origin="https://unihub.test" if configured else "",
            app_id="app-test-id" if configured else "",
            client_secret="",
        )

    async def native_password_login(self, *, identifier_type: str, identifier: str, password: str) -> dict:
        raise UniHubError(401, "invalid_credentials", "UniHub 登录失败：密码不正确")

    async def native_send_code(self, *, intent: str, identifier_type: str, identifier: str) -> dict:
        raise UniHubError(429, "rate_limited", "请求 https://unihub.quukk.com 太频繁，请 60 秒后再试")

    async def native_verify_code(self, *, verification_id: str, code: str, password: str = "") -> dict:
        return {"status": "code_expired"}

    async def get_device_session(self, device_bearer: str) -> UniHubDeviceSession:
        return UniHubDeviceSession(
            user_id="uh-user-pub-001",
            name="Alice",
            email="alice@example.com",
            phone="",
            account_id="acc-1",
            access_tier="paid",
            usage_mode="paid",
            expires_at="2026-12-31T00:00:00Z",
        )

    async def get_device_store(self, device_bearer: str) -> dict:
        return {
            "wallet": {"availableMinor": "2000"},
            "topups": [{"id": "tp_1", "status": "paid", "provider": "unihub", "amountMinor": "2000"}],
            "orders": [{"id": "ord_1", "orderNo": "TL001", "status": "fulfilled", "tierId": "touchlink_bounty_50", "paidMinor": "5000"}],
        }


@pytest.mark.asyncio
async def test_auth_wallet_store_and_ledger_hide_unihub_branding(tmp_path):
    db_path = tmp_path / "copy_guard.db"
    app = create_app(
        database_url=f"sqlite+aiosqlite:///{db_path}",
        redis_url="",
        bootstrap_demo=True,
        start_background_loops=False,
    )
    app.state.unihub = _FailingOrMinimalFakeUniHub(configured=True)

    async with app.router.lifespan_context(app):
        transport = ASGITransport(app=app)
        async with AsyncClient(transport=transport, base_url="http://test") as client:
            # 1. Auth error responses sanitize upstream UniHub branding while keeping actionable hints
            r_login = await client.post(
                "/api/v1/auth/unihub/native-login",
                json={"identifier_type": "email", "identifier": "a@b.com", "password": "wrong"},
            )
            assert r_login.status_code == 401
            assert "unihub" not in r_login.json()["detail"].lower()
            assert "密码不正确" in r_login.json()["detail"]

            r_send = await client.post(
                "/api/v1/auth/unihub/native-code/send",
                json={"intent": "login", "identifier_type": "phone", "identifier": "13800138000"},
            )
            assert r_send.status_code == 429
            assert "unihub" not in r_send.json()["detail"].lower()
            assert "60 秒" in r_send.json()["detail"]

            r_verify = await client.post(
                "/api/v1/auth/unihub/native-code/verify",
                json={"verification_id": "verif-123456", "code": "123456"},
            )
            assert r_verify.status_code == 400
            verify_detail = r_verify.json()["detail"]
            assert "unihub" not in verify_detail.lower()
            assert "code_expired" not in verify_detail
            assert "已过期" in verify_detail

            r_sso = await client.get("/api/v1/auth/unihub/login-url")
            assert r_sso.status_code == 503
            assert "unihub" not in r_sso.json()["detail"].lower()

            r_cb = await client.get("/api/v1/auth/unihub/callback")
            assert r_cb.status_code == 400
            assert "unihub" not in r_cb.json()["detail"].lower()

            # 2. Bootstrap demo admin ledger memo has no UniHub branding
            admin_login = await client.post("/api/v1/auth/dev-login", json={"username": "demo_admin", "role": "admin"})
            admin_headers = {"Authorization": f"Bearer {admin_login.json()['access_token']}"}
            admin_wallet = (await client.get("/api/v1/wallet", headers=admin_headers)).json()
            for entry in admin_wallet["ledger"]:
                assert "unihub" not in entry["memo"].lower()
                assert "归一" not in entry["memo"]

            # 3. Device exchange + wallet sync produce clean user-facing memos
            ex = await client.post(
                "/api/v1/auth/unihub/device-exchange",
                json={"unihub_access_token": "tok_pub_12345678", "auto_provision_device": False},
            )
            assert ex.status_code == 200
            pub_headers = {"Authorization": f"Bearer {ex.json()['access_token']}"}

            sync = await client.post(
                "/api/v1/wallet/unihub/sync",
                headers=pub_headers,
                json={"unihub_access_token": "tok_pub_12345678"},
            )
            assert sync.status_code == 200
            wallet_res = (await client.get("/api/v1/wallet", headers=pub_headers)).json()
            assert len(wallet_res["ledger"]) == 2
            for entry in wallet_res["ledger"]:
                assert "unihub" not in entry["memo"].lower()
                assert "归一" not in entry["memo"]
