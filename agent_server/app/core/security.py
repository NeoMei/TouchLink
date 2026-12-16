from __future__ import annotations

import hashlib
import hmac
import ipaddress
import secrets
import socket
from urllib.parse import urlparse


def hash_secret(raw: str) -> str:
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def constant_time_equals(a: str, b: str) -> bool:
    return hmac.compare_digest(a.encode("utf-8"), b.encode("utf-8"))


def generate_token(prefix: str) -> str:
    return f"{prefix}_{secrets.token_urlsafe(24)}"


def sign_webhook(secret: str, body: bytes) -> str:
    mac = hmac.new(secret.encode("utf-8"), body, hashlib.sha256).hexdigest()
    return f"sha256={mac}"


def sign_webhook_v2(secret: str, timestamp: str, event_id: str, body: bytes) -> str:
    """Replay-resistant HMAC signature binding timestamp, event_id, and raw body."""
    signed_payload = f"{timestamp}.{event_id}.".encode("utf-8") + body
    mac = hmac.new(secret.encode("utf-8"), signed_payload, hashlib.sha256).hexdigest()
    return f"v2=sha256={mac}"


def _is_forbidden_ip(ip_str: str) -> bool:
    try:
        ip = ipaddress.ip_address(ip_str)
    except ValueError:
        return True
    return (
        ip.is_private
        or ip.is_loopback
        or ip.is_link_local
        or ip.is_multicast
        or ip.is_reserved
        or ip.is_unspecified
    )


def validate_webhook_url(url: str, *, allow_private: bool = False) -> None:
    """
    Validates a tenant webhook URL against SSRF targets (cloud metadata, loopback, RFC1918).
    Allows `memory://` scheme for unit tests.
    """
    raw = url.strip()
    if raw.startswith("memory://"):
        return
    parsed = urlparse(raw)
    if parsed.scheme not in ("http", "https"):
        raise ValueError(f"Unsupported webhook scheme: {parsed.scheme or 'none'}")
    host = (parsed.hostname or "").strip().lower()
    if not host:
        raise ValueError("Webhook URL missing hostname")
    if allow_private:
        return
    if host in ("localhost", "localhost.localdomain") or host.endswith(".local") or host.endswith(".internal"):
        raise ValueError(f"Webhook target host blocked: {host}")

    # Direct IP literal check
    try:
        ipaddress.ip_address(host)
        if _is_forbidden_ip(host):
            raise ValueError(f"Webhook target IP blocked: {host}")
        return
    except ValueError as exc:
        if "blocked" in str(exc):
            raise

    # Resolve DNS and ensure no resolved address points to private/metadata space
    try:
        infos = socket.getaddrinfo(host, parsed.port or (443 if parsed.scheme == "https" else 80), type=socket.SOCK_STREAM)
    except OSError as exc:
        raise ValueError(f"Webhook hostname resolution failed: {host}") from exc
    if not infos:
        raise ValueError(f"Webhook hostname resolved to no addresses: {host}")
    for info in infos:
        resolved_ip = str(info[4][0])
        if _is_forbidden_ip(resolved_ip):
            raise ValueError(f"Webhook hostname {host} resolved to forbidden IP {resolved_ip}")


def message_fingerprint(platform: str, conversation: str, content: str, time_label: str = "") -> str:
    normalized = f"{platform.strip().lower()}|{conversation.strip()}|{content.strip()}|{time_label.strip()}"
    return hashlib.sha256(normalized.encode("utf-8")).hexdigest()[:32]
