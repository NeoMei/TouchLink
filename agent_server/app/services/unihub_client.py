from __future__ import annotations

import base64
from dataclasses import dataclass
from typing import Any
from urllib.parse import urlencode

import httpx

from app.config import settings


class UniHubError(RuntimeError):
    def __init__(self, status_code: int, error_code: str, detail: str = "") -> None:
        super().__init__(detail or error_code)
        self.status_code = status_code
        self.error_code = error_code
        self.detail = detail or error_code


@dataclass
class UniHubDeviceSession:
    user_id: str
    name: str
    email: str
    phone: str
    account_id: str
    access_tier: str
    usage_mode: str
    expires_at: str


class UniHubClient:
    """
    Production client implementing the official UniHub App Integration Protocol:
      - Web SSO: GET /login -> POST /api/apps/login/exchange (HTTP Basic appId:clientSecret)
      - Web Billing Handoff: GET /handoff?action=recharge|checkout
      - Native Device Session: GET /api/device/session (Bearer <device_access_token>)
      - Native Device Store & Topups: GET /api/device/store, POST /api/device/topups, GET /api/device/topups/:id
    """

    def __init__(
        self,
        origin: str | None = None,
        app_id: str | None = None,
        client_secret: str | None = None,
        timeout_sec: float = 15.0,
    ) -> None:
        self.origin = (origin if origin is not None else settings.unihub_origin).strip().rstrip("/")
        self.app_id = (app_id if app_id is not None else settings.unihub_app_id).strip()
        self.client_secret = (client_secret if client_secret is not None else settings.unihub_client_secret).strip()
        self.timeout_sec = timeout_sec

    @property
    def is_configured(self) -> bool:
        return bool(self.origin and self.app_id)

    @property
    def is_web_sso_configured(self) -> bool:
        return bool(self.origin and self.app_id and self.client_secret)

    def build_web_login_url(
        self,
        *,
        state: str,
        redirect_uri: str | None = None,
        intent: str = "login",
        ref: str = "",
    ) -> str:
        if not self.is_configured:
            raise UniHubError(503, "unihub_not_configured", "UNIHUB_ORIGIN / UNIHUB_APP_ID not configured")
        path = "/register" if intent == "register" else "/login"
        params: dict[str, str] = {
            "app_id": self.app_id,
            "redirect_uri": (redirect_uri or settings.unihub_web_callback_url).strip(),
            "state": state,
        }
        if ref.strip():
            params["ref"] = ref.strip()
        return f"{self.origin}{path}?{urlencode(params)}"

    def build_handoff_url(
        self,
        *,
        action: str,
        state: str,
        redirect_uri: str | None = None,
        sku_id: str = "",
        tier_id: str = "",
        ref: str = "",
    ) -> str:
        if not self.is_configured:
            raise UniHubError(503, "unihub_not_configured", "UNIHUB_ORIGIN / UNIHUB_APP_ID not configured")
        if action not in ("checkout", "recharge", "issue_key", "models"):
            raise UniHubError(400, "invalid_handoff_action", f"Unsupported handoff action: {action}")
        params: dict[str, str] = {
            "app_id": self.app_id,
            "redirect_uri": (redirect_uri or settings.unihub_billing_return_url).strip(),
            "action": action,
            "state": state,
        }
        if sku_id.strip():
            params["sku_id"] = sku_id.strip()
        if tier_id.strip():
            params["tier_id"] = tier_id.strip()
        if ref.strip():
            params["ref"] = ref.strip()
        return f"{self.origin}/handoff?{urlencode(params)}"

    async def exchange_web_code(self, code: str, redirect_uri: str | None = None) -> dict[str, Any]:
        if not self.is_web_sso_configured:
            raise UniHubError(503, "unihub_not_configured", "UniHub Web SSO credentials missing")
        raw_basic = f"{self.app_id}:{self.client_secret}".encode("utf-8")
        headers = {
            "Authorization": f"Basic {base64.b64encode(raw_basic).decode('ascii')}",
            "Content-Type": "application/json",
        }
        payload = {
            "code": code,
            "redirectUri": (redirect_uri or settings.unihub_web_callback_url).strip(),
        }
        async with httpx.AsyncClient(timeout=self.timeout_sec) as client:
            resp = await client.post(f"{self.origin}/api/apps/login/exchange", headers=headers, json=payload)
        return self._parse_json_response(resp)

    async def get_device_session(self, device_bearer: str) -> UniHubDeviceSession:
        if not self.is_configured:
            raise UniHubError(503, "unihub_not_configured", "UNIHUB_ORIGIN / UNIHUB_APP_ID not configured")
        headers = {"Authorization": f"Bearer {device_bearer.strip()}"}
        async with httpx.AsyncClient(timeout=self.timeout_sec) as client:
            resp = await client.get(
                f"{self.origin}/api/device/session", headers=headers, params={"appId": self.app_id},
            )
        data = self._parse_json_response(resp)
        if data.get("appId") != self.app_id:
            raise UniHubError(403, "invalid_app", "请使用 TouchLink 重新登录 UniHub")
        user = data.get("user") if isinstance(data.get("user"), dict) else {}
        uid = str(user.get("id") or "").strip()
        if not uid:
            raise UniHubError(401, "invalid_token", "UniHub device session missing user.id")
        return UniHubDeviceSession(
            user_id=uid,
            name=str(user.get("name") or "").strip(),
            email=str(user.get("email") or "").strip(),
            phone=str(user.get("phone") or "").strip(),
            account_id=str(data.get("accountId") or "").strip(),
            access_tier=str(data.get("accessTier") or "paid").strip(),
            usage_mode=str(data.get("usageMode") or "paid").strip(),
            expires_at=str(data.get("expiresAt") or "").strip(),
        )

    async def require_device_owner(self, device_bearer: str, user_id: str | None) -> None:
        session = await self.get_device_session(device_bearer)
        if not user_id or user_id != session.user_id:
            raise UniHubError(403, "invalid_user", "UniHub token does not match current TouchLink user")

    async def get_device_store(self, device_bearer: str) -> dict[str, Any]:
        if not self.is_configured:
            raise UniHubError(503, "unihub_not_configured", "UNIHUB_ORIGIN / UNIHUB_APP_ID not configured")
        headers = {"Authorization": f"Bearer {device_bearer.strip()}"}
        async with httpx.AsyncClient(timeout=self.timeout_sec) as client:
            resp = await client.get(f"{self.origin}/api/device/store", headers=headers)
        return self._parse_json_response(resp)

    async def create_device_topup(
        self,
        *,
        device_bearer: str,
        provider: str,
        amount_minor: int,
        idempotency_key: str,
    ) -> dict[str, Any]:
        if not self.is_configured:
            raise UniHubError(503, "unihub_not_configured", "UNIHUB_ORIGIN / UNIHUB_APP_ID not configured")
        headers = {
            "Authorization": f"Bearer {device_bearer.strip()}",
            "Content-Type": "application/json",
        }
        payload = {
            "provider": provider,
            "amountMinor": str(int(amount_minor)),
            "idempotencyKey": idempotency_key,
        }
        async with httpx.AsyncClient(timeout=self.timeout_sec) as client:
            resp = await client.post(f"{self.origin}/api/device/topups", headers=headers, json=payload)
        return self._parse_json_response(resp)

    async def get_device_topup(self, *, device_bearer: str, topup_id: str) -> dict[str, Any]:
        if not self.is_configured:
            raise UniHubError(503, "unihub_not_configured", "UNIHUB_ORIGIN / UNIHUB_APP_ID not configured")
        headers = {"Authorization": f"Bearer {device_bearer.strip()}"}
        async with httpx.AsyncClient(timeout=self.timeout_sec) as client:
            resp = await client.get(f"{self.origin}/api/device/topups/{topup_id}", headers=headers)
        return self._parse_json_response(resp)

    async def native_password_login(
        self,
        *,
        identifier_type: str,
        identifier: str,
        password: str,
    ) -> dict[str, Any]:
        if not self.is_configured:
            raise UniHubError(503, "unihub_not_configured", "UNIHUB_ORIGIN / UNIHUB_APP_ID not configured")
        payload = {
            "appId": self.app_id,
            "identifierType": identifier_type,
            "identifier": identifier.strip(),
            "password": password,
        }
        async with httpx.AsyncClient(timeout=self.timeout_sec) as client:
            resp = await client.post(f"{self.origin}/api/device/native/login", json=payload)
            data = self._parse_json_response(resp)
            if data.get("status") == "account_required":
                accounts = data.get("accounts") or []
                picked = ""
                for acc in accounts:
                    if isinstance(acc, dict) and acc.get("kind") == "personal":
                        picked = str(acc.get("id") or "")
                        break
                if not picked and accounts and isinstance(accounts[0], dict):
                    picked = str(accounts[0].get("id") or "")
                auth_resp = await client.post(
                    f"{self.origin}/api/device/native/authorize",
                    json={
                        "appId": self.app_id,
                        "authorizationId": data.get("authorizationId"),
                        "accountId": picked,
                        "shareProfile": True,
                    },
                )
                return self._parse_json_response(auth_resp)
            return data

    async def native_send_code(
        self,
        *,
        intent: str,
        identifier_type: str,
        identifier: str,
    ) -> dict[str, Any]:
        if not self.is_configured:
            raise UniHubError(503, "unihub_not_configured", "UNIHUB_ORIGIN / UNIHUB_APP_ID not configured")
        async with httpx.AsyncClient(timeout=self.timeout_sec) as client:
            resp = await client.post(
                f"{self.origin}/api/device/native/code/send",
                json={
                    "appId": self.app_id,
                    "intent": intent,
                    "identifierType": identifier_type,
                    "identifier": identifier.strip(),
                },
            )
        return self._parse_json_response(resp)

    async def native_verify_code(
        self,
        *,
        verification_id: str,
        code: str,
        password: str = "",
    ) -> dict[str, Any]:
        if not self.is_configured:
            raise UniHubError(503, "unihub_not_configured", "UNIHUB_ORIGIN / UNIHUB_APP_ID not configured")
        body: dict[str, Any] = {
            "appId": self.app_id,
            "verificationId": verification_id.strip(),
            "code": code.strip(),
        }
        if password:
            body["password"] = password
        async with httpx.AsyncClient(timeout=self.timeout_sec) as client:
            resp = await client.post(f"{self.origin}/api/device/native/code/verify", json=body)
            data = self._parse_json_response(resp)
            if data.get("status") == "account_required":
                accounts = data.get("accounts") or []
                picked = ""
                for acc in accounts:
                    if isinstance(acc, dict) and acc.get("kind") == "personal":
                        picked = str(acc.get("id") or "")
                        break
                if not picked and accounts and isinstance(accounts[0], dict):
                    picked = str(accounts[0].get("id") or "")
                auth_resp = await client.post(
                    f"{self.origin}/api/device/native/authorize",
                    json={
                        "appId": self.app_id,
                        "authorizationId": data.get("authorizationId"),
                        "accountId": picked,
                        "shareProfile": True,
                    },
                )
                return self._parse_json_response(auth_resp)
            return data

    @staticmethod
    def _parse_json_response(resp: httpx.Response) -> dict[str, Any]:
        try:
            body = resp.json()
        except Exception:
            body = {}
        if resp.status_code >= 400:
            err = str(body.get("error") or f"http_{resp.status_code}") if isinstance(body, dict) else f"http_{resp.status_code}"
            msg = str(body.get("message") or err) if isinstance(body, dict) else err
            raise UniHubError(resp.status_code, err, msg)
        return body if isinstance(body, dict) else {}
