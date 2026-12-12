"""口令哈希、JWT 与刷新令牌工具。"""

from __future__ import annotations

import hashlib
import hmac
import secrets
from typing import Any

import jwt
from argon2 import PasswordHasher
from argon2.exceptions import InvalidHashError, VerificationError, VerifyMismatchError

from app.core_domain.errors import AppError

_hasher = PasswordHasher(time_cost=3, memory_cost=65_536, parallelism=4)


def hash_password(raw: str) -> str:
    return _hasher.hash(raw)


def verify_password(raw: str, stored: str) -> bool:
    try:
        return _hasher.verify(stored, raw)
    except (VerifyMismatchError, VerificationError, InvalidHashError):
        return False


def new_opaque_token() -> str:
    return secrets.token_urlsafe(32)


_INVITE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"  # 去掉易混的 I O 0 1


def new_invite_code() -> str:
    """邀请码明文：`INV-XXXX-XXXX-XXXX-XXXX`（16 位 32 进制 ≈ 80 bit）。

    明文存库是刻意的：管理员需要在面板里再次查看、口头转达。
    """
    raw = "".join(secrets.choice(_INVITE_ALPHABET) for _ in range(16))
    return "INV-" + "-".join(raw[i : i + 4] for i in range(0, 16, 4))


def normalize_invite_code(raw: str) -> str:
    """用户输入的容错：去空白、统一大写。"""
    return (raw or "").strip().upper()


def new_id(prefix: str, size: int = 8) -> str:
    """生成 `<prefix>-<hex>` 形式的短 id，与客户端 id 风格一致。"""
    return f"{prefix}-{secrets.token_hex(max(1, size // 2))}"


def sha256_hex(raw: str) -> str:
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def new_device_credential() -> str:
    """设备级凭证明文：只在签发/续期响应里出现一次，服务端只存 sha256。"""
    return "dshcred-" + secrets.token_urlsafe(32)


def constant_time_equals(left: str, right: str) -> bool:
    return hmac.compare_digest(left.encode("utf-8"), right.encode("utf-8"))


def create_access_token(
    secret: str, user_id: str, *, ttl_minutes: int, now_ms: int
) -> tuple[str, int]:
    expires_at = now_ms + ttl_minutes * 60 * 1000
    payload: dict[str, Any] = {
        "sub": user_id,
        "typ": "access",
        "iat": now_ms // 1000,
        "exp": expires_at // 1000,
        "jti": secrets.token_hex(8),
    }
    token = jwt.encode(payload, secret, algorithm="HS256")
    return token, expires_at


def decode_access_token(secret: str, token: str) -> str:
    try:
        payload = jwt.decode(
            token,
            secret,
            algorithms=["HS256"],
            options={"require": ["exp", "sub"]},
        )
    except jwt.ExpiredSignatureError as exc:
        raise AppError("token_expired") from exc
    except jwt.InvalidTokenError as exc:
        raise AppError("invalid_access_token") from exc
    if payload.get("typ") != "access":
        raise AppError("invalid_access_token")
    subject = payload.get("sub")
    if not isinstance(subject, str) or not subject:
        raise AppError("invalid_access_token")
    return subject


def create_device_proof(
    secret: str,
    user_id: str,
    device_id: str,
    *,
    ttl_minutes: int,
    now_ms: int,
) -> tuple[str, int]:
    """签发短期设备持有证明：证明「该账号的这台设备刚刚完成过私钥签名」。"""
    expires_at = now_ms + ttl_minutes * 60 * 1000
    payload: dict[str, Any] = {
        "sub": user_id,
        "did": device_id,
        "typ": "device_proof",
        "iat": now_ms // 1000,
        "exp": expires_at // 1000,
        "jti": secrets.token_hex(8),
    }
    return jwt.encode(payload, secret, algorithm="HS256"), expires_at


def decode_device_proof(secret: str, token: str) -> tuple[str, str]:
    """校验设备证明，返回 `(user_id, device_id)`。"""
    try:
        payload = jwt.decode(
            token,
            secret,
            algorithms=["HS256"],
            options={"require": ["exp", "sub", "did"]},
        )
    except jwt.ExpiredSignatureError as exc:
        raise AppError("token_expired") from exc
    except jwt.InvalidTokenError as exc:
        raise AppError("invalid_access_token") from exc
    if payload.get("typ") != "device_proof":
        raise AppError("invalid_access_token")
    subject = payload.get("sub")
    device_id = payload.get("did")
    if not isinstance(subject, str) or not subject:
        raise AppError("invalid_access_token")
    if not isinstance(device_id, str) or not device_id:
        raise AppError("invalid_access_token")
    return subject, device_id
