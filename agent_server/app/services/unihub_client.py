from __future__ import annotations

import base64
import re
from dataclasses import dataclass
from typing import Any
from urllib.parse import urlencode

import httpx

from app.config import settings

_UNIHUB_URL_RE = re.compile(
    r"https?://[A-Za-z0-9._~:/?#\[\]@!$&'()*+,;=%-]*uni[ ._-]*hub[A-Za-z0-9._~:/?#\[\]@!$&'()*+,;=%-]*",
    re.IGNORECASE,
)
_UNIHUB_GUIVI_RE = re.compile(r"归一\s*[（(]?\s*uni[ ._-]*hub\s*[）)]?", re.IGNORECASE)
_UNIHUB_WORD_RE = re.compile(r"uni[ ._-]*hub(?:\.[a-z0-9.-]+)*", re.IGNORECASE)
_CONFIG_ERR_RE = re.compile(
    r"not configured|credentials missing|unihub_not_configured|unihub_origin|unihub_app_id|unihub_client_secret",
    re.IGNORECASE,
)
_CODE_PREFIX_RE = re.compile(r"^([A-Za-z][A-Za-z0-9_]{2,})\s*[:：\-]\s*(.+)$")
_SNAKE_CODE_RE = re.compile(r"\b[A-Za-z0-9]+_[A-Za-z0-9_]+\b")

_ERROR_CODE_FALLBACKS: list[tuple[re.Pattern[str], str]] = [
    (re.compile(r"auth_expired|token_expired|expired_token|session_expired|unauthorized|invalid_token", re.I), "登录状态已过期，请重新登录"),
    (re.compile(r"insufficient_credits|insufficient_balance|balance_insufficient|quota_exceeded", re.I), "账户余额不足，请先充值"),
    (re.compile(r"invalid_credentials|wrong_password|bad_credentials", re.I), "账号或密码错误，请核对后重试"),
    (re.compile(r"code_expired|verification_expired", re.I), "验证码已过期，请重新获取"),
    (re.compile(r"invalid_code|code_invalid|wrong_code", re.I), "验证码错误，请核对后重试"),
    (re.compile(r"rate_limited|too_many_requests", re.I), "请求过于频繁，请稍后重试"),
    (re.compile(r"mfa_required", re.I), "该账号开启了两步验证，请使用验证码或网页完成验证"),
    (re.compile(r"account_required", re.I), "请确认个人账号后重试登录"),
    (re.compile(r"config_missing|not_configured", re.I), "灵指账号服务暂未就绪，请联系管理员"),
    (re.compile(r"user_not_found|account_not_found", re.I), "账号不存在，请检查后重试"),
]


def format_auth_status_error(status: str | None) -> str:
    """Map upstream auth/verification status to a safe, user-facing Chinese message without raw status codes."""
    st = (status or "").strip().lower()
    if st == "mfa_required":
        return "该账号开启了两步验证，请使用验证码或网页完成验证"
    if st == "account_required":
        return "请确认个人账号后重试登录"
    if st in ("code_expired", "expired"):
        return "验证码已过期，请重新获取"
    if st in ("invalid_code", "code_invalid"):
        return "验证码错误，请核对后重试"
    if st in ("locked", "disabled", "suspended"):
        return "账号状态受限，请联系管理员"
    if st in ("pending", "challenge_required"):
        return "登录尚未完成，请按提示完成验证后重试"
    return "灵指登录未完成，请检查账号状态后重试"


def sanitize_upstream_message(raw: str | None, fallback: str = "") -> str:
    """Strip upstream UniHub/归一 branding and raw error codes while keeping actionable hints."""
    msg = (raw or "").strip()
    if not msg:
        msg = (fallback or "").strip()
    if not msg:
        return ""
    lower = msg.lower()
    if _CONFIG_ERR_RE.search(msg):
        return "灵指账号服务暂未就绪，请联系管理员"
    if "token does not match current touchlink user" in lower:
        return "当前登录凭证与 TouchLink 账号不匹配，请重新登录"
    if "device session missing user.id" in lower or "exchange response missing userid" in lower:
        return "登录会话校验失败，请重新登录"
    if "invalid or expired" in lower and "login state" in lower:
        return "登录状态无效或已过期，请重试"
    if "dev-topup is disabled in prod" in lower:
        return "生产环境不支持演示充值，请在灵指商城完成支付"

    def _replace_url(match: re.Match[str]) -> str:
        text = match.group(0)
        trailing = re.search(r"[:,.;!?]+$", text)
        return f"灵指账号服务{trailing.group(0) if trailing else ''}"

    msg = _UNIHUB_URL_RE.sub(_replace_url, msg)

    prefix_match = _CODE_PREFIX_RE.match(msg)
    if prefix_match and "_" in prefix_match.group(1):
        code, rest = prefix_match.group(1), prefix_match.group(2).strip()
        if rest and not re.fullmatch(r"[A-Za-z0-9_]+", rest):
            msg = rest
        else:
            for pattern, mapped in _ERROR_CODE_FALLBACKS:
                if pattern.search(code) or pattern.search(rest):
                    return mapped
            return "灵指账号服务请求失败，请稍后重试"
    elif re.fullmatch(r"[A-Za-z][A-Za-z0-9_]+", msg) and "_" in msg:
        for pattern, mapped in _ERROR_CODE_FALLBACKS:
            if pattern.search(msg):
                return mapped
        return "灵指账号服务请求失败，请稍后重试"

    msg = _SNAKE_CODE_RE.sub("", msg).strip()
    msg = _UNIHUB_GUIVI_RE.sub("灵指账号", msg)
    msg = _UNIHUB_WORD_RE.sub("灵指账号", msg)
    msg = msg.replace("归一", "灵指")
    msg = re.sub(r"^[:：\-\s]+", "", msg)
    msg = re.sub(r"\s{2,}", " ", msg).strip()
    return msg or "灵指账号服务请求失败，请稍后重试"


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
            raise UniHubError(503, "unihub_not_configured", "灵指账号服务暂未就绪，请联系管理员")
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
            raise UniHubError(503, "unihub_not_configured", "灵指账号服务暂未就绪，请联系管理员")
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

    async def _send_json(
        self,
        client: httpx.AsyncClient,
        method: str,
        url: str,
        **kwargs: Any,
    ) -> dict[str, Any]:
        try:
            if method == "GET":
                resp = await client.get(url, **kwargs)
            elif method == "POST":
                resp = await client.post(url, **kwargs)
            else:
                resp = await client.request(method, url, **kwargs)
        except httpx.TimeoutException as exc:
            raise UniHubError(504, "unihub_timeout", "灵指账号服务响应超时，请稍后重试") from exc
        except httpx.HTTPError as exc:
            raise UniHubError(502, "unihub_unreachable", "灵指账号服务暂时不可达，请稍后重试") from exc
        return self._parse_json_response(resp)

    async def exchange_web_code(self, code: str, redirect_uri: str | None = None) -> dict[str, Any]:
        if not self.is_web_sso_configured:
            raise UniHubError(503, "unihub_not_configured", "灵指网页授权登录暂未就绪")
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
            return await self._send_json(
                client, "POST", f"{self.origin}/api/apps/login/exchange", headers=headers, json=payload
            )

    async def get_device_session(self, device_bearer: str) -> UniHubDeviceSession:
        if not self.is_configured:
            raise UniHubError(503, "unihub_not_configured", "灵指账号服务暂未就绪，请联系管理员")
        headers = {"Authorization": f"Bearer {device_bearer.strip()}"}
        async with httpx.AsyncClient(timeout=self.timeout_sec) as client:
            data = await self._send_json(
                client,
                "GET",
                f"{self.origin}/api/device/session",
                headers=headers,
                params={"appId": self.app_id},
            )
        if data.get("appId") != self.app_id:
            raise UniHubError(403, "invalid_app", "请使用 TouchLink 重新登录")
        user = data.get("user") if isinstance(data.get("user"), dict) else {}
        uid = str(user.get("id") or "").strip()
        if not uid:
            raise UniHubError(401, "invalid_token", "登录会话校验失败，请重新登录")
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
            raise UniHubError(403, "invalid_user", "当前登录凭证与 TouchLink 账号不匹配，请重新登录")

    async def get_device_store(self, device_bearer: str) -> dict[str, Any]:
        if not self.is_configured:
            raise UniHubError(503, "unihub_not_configured", "灵指账号服务暂未就绪，请联系管理员")
        headers = {"Authorization": f"Bearer {device_bearer.strip()}"}
        async with httpx.AsyncClient(timeout=self.timeout_sec) as client:
            return await self._send_json(client, "GET", f"{self.origin}/api/device/store", headers=headers)

    async def create_device_topup(
        self,
        *,
        device_bearer: str,
        provider: str,
        amount_minor: int,
        idempotency_key: str,
    ) -> dict[str, Any]:
        if not self.is_configured:
            raise UniHubError(503, "unihub_not_configured", "灵指账号服务暂未就绪，请联系管理员")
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
            return await self._send_json(
                client, "POST", f"{self.origin}/api/device/topups", headers=headers, json=payload
            )

    async def get_device_topup(self, *, device_bearer: str, topup_id: str) -> dict[str, Any]:
        if not self.is_configured:
            raise UniHubError(503, "unihub_not_configured", "灵指账号服务暂未就绪，请联系管理员")
        headers = {"Authorization": f"Bearer {device_bearer.strip()}"}
        async with httpx.AsyncClient(timeout=self.timeout_sec) as client:
            return await self._send_json(
                client, "GET", f"{self.origin}/api/device/topups/{topup_id}", headers=headers
            )

    async def native_password_login(
        self,
        *,
        identifier_type: str,
        identifier: str,
        password: str,
    ) -> dict[str, Any]:
        if not self.is_configured:
            raise UniHubError(503, "unihub_not_configured", "灵指账号服务暂未就绪，请联系管理员")
        payload = {
            "appId": self.app_id,
            "identifierType": identifier_type,
            "identifier": identifier.strip(),
            "password": password,
        }
        async with httpx.AsyncClient(timeout=self.timeout_sec) as client:
            data = await self._send_json(client, "POST", f"{self.origin}/api/device/native/login", json=payload)
            if data.get("status") == "account_required":
                accounts = data.get("accounts") or []
                picked = ""
                for acc in accounts:
                    if isinstance(acc, dict) and acc.get("kind") == "personal":
                        picked = str(acc.get("id") or "")
                        break
                if not picked and accounts and isinstance(accounts[0], dict):
                    picked = str(accounts[0].get("id") or "")
                return await self._send_json(
                    client,
                    "POST",
                    f"{self.origin}/api/device/native/authorize",
                    json={
                        "appId": self.app_id,
                        "authorizationId": data.get("authorizationId"),
                        "accountId": picked,
                        "shareProfile": True,
                    },
                )
            return data

    async def native_get_methods(self) -> dict[str, Any]:
        if not self.is_configured:
            raise UniHubError(503, "unihub_not_configured", "灵指账号服务暂未就绪，请联系管理员")
        async with httpx.AsyncClient(timeout=self.timeout_sec) as client:
            return await self._send_json(
                client,
                "GET",
                f"{self.origin}/api/device/native/methods",
                params={"appId": self.app_id},
            )

    async def native_send_code(
        self,
        *,
        intent: str,
        identifier_type: str,
        identifier: str,
    ) -> dict[str, Any]:
        if not self.is_configured:
            raise UniHubError(503, "unihub_not_configured", "灵指账号服务暂未就绪，请联系管理员")
        async with httpx.AsyncClient(timeout=self.timeout_sec) as client:
            return await self._send_json(
                client,
                "POST",
                f"{self.origin}/api/device/native/code/send",
                json={
                    "appId": self.app_id,
                    "intent": intent,
                    "identifierType": identifier_type,
                    "identifier": identifier.strip(),
                },
            )

    async def native_resend_code(
        self,
        *,
        verification_id: str,
    ) -> dict[str, Any]:
        if not self.is_configured:
            raise UniHubError(503, "unihub_not_configured", "灵指账号服务暂未就绪，请联系管理员")
        async with httpx.AsyncClient(timeout=self.timeout_sec) as client:
            return await self._send_json(
                client,
                "POST",
                f"{self.origin}/api/device/native/code/resend",
                json={
                    "appId": self.app_id,
                    "verificationId": verification_id.strip(),
                },
            )

    async def native_verify_code(
        self,
        *,
        verification_id: str,
        code: str,
        password: str = "",
    ) -> dict[str, Any]:
        if not self.is_configured:
            raise UniHubError(503, "unihub_not_configured", "灵指账号服务暂未就绪，请联系管理员")
        body: dict[str, Any] = {
            "appId": self.app_id,
            "verificationId": verification_id.strip(),
            "code": code.strip(),
        }
        if password:
            body["password"] = password
        async with httpx.AsyncClient(timeout=self.timeout_sec) as client:
            data = await self._send_json(client, "POST", f"{self.origin}/api/device/native/code/verify", json=body)
            if data.get("status") == "account_required":
                accounts = data.get("accounts") or []
                picked = ""
                for acc in accounts:
                    if isinstance(acc, dict) and acc.get("kind") == "personal":
                        picked = str(acc.get("id") or "")
                        break
                if not picked and accounts and isinstance(accounts[0], dict):
                    picked = str(accounts[0].get("id") or "")
                return await self._send_json(
                    client,
                    "POST",
                    f"{self.origin}/api/device/native/authorize",
                    json={
                        "appId": self.app_id,
                        "authorizationId": data.get("authorizationId"),
                        "accountId": picked,
                        "shareProfile": True,
                    },
                )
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
            raise UniHubError(resp.status_code, err, sanitize_upstream_message(msg, fallback=err))
        return body if isinstance(body, dict) else {}
