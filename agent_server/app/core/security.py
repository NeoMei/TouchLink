from __future__ import annotations

import hashlib
import hmac
import secrets


def hash_secret(raw: str) -> str:
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def generate_token(prefix: str) -> str:
    return f"{prefix}_{secrets.token_urlsafe(24)}"


def sign_webhook(secret: str, body: bytes) -> str:
    mac = hmac.new(secret.encode("utf-8"), body, hashlib.sha256).hexdigest()
    return f"sha256={mac}"


def message_fingerprint(platform: str, conversation: str, content: str, time_label: str = "") -> str:
    normalized = f"{platform.strip().lower()}|{conversation.strip()}|{content.strip()}|{time_label.strip()}"
    return hashlib.sha256(normalized.encode("utf-8")).hexdigest()[:32]
