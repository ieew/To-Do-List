"""设备身份：公钥登记、挑战签发与持有证明。

设备在本地生成 Ed25519 密钥对，服务端只保存公钥。要执行重演轮次时，
设备先取一次性挑战并对 `"{device_id}:{nonce}"` 签名，服务端验签通过后
签发短期证明（`typ=device_proof`）。这样执行权不再依赖可伪造的自报 ID。
"""

from __future__ import annotations

import secrets
from typing import Any

import aiosqlite

from app.core_domain.errors import AppError
from app.features.device.port import ServicesPort as Services
from app.infra.clock import now_ms
from app.infra.ed25519 import verify
from app.infra.security import create_device_proof

CHALLENGE_TTL_MS = 5 * 60 * 1000
PROOF_TTL_MINUTES = 10


def _challenge_message(device_id: str, nonce: str) -> bytes:
    return f"{device_id}:{nonce}".encode()


async def _load_device(conn: aiosqlite.Connection, device_id: str) -> dict[str, Any] | None:
    cursor = await conn.execute(
        "SELECT device_id, user_id, revoked, public_key FROM dsh_devices WHERE device_id = ?",
        (device_id,),
    )
    row = await cursor.fetchone()
    await cursor.close()
    return None if row is None else dict(row)


async def register_key(
    services: Services, user_id: str, *, device_id: str, public_key: str
) -> dict[str, Any]:
    """登记或轮换设备公钥；设备必须属于当前账号且未吊销。"""
    if len(public_key) != 64:
        raise AppError("invalid_public_key")
    try:
        bytes.fromhex(public_key)
    except ValueError as error:
        raise AppError("invalid_public_key") from error

    at_ms = now_ms()

    async def txn(conn: aiosqlite.Connection) -> dict[str, Any]:
        device = await _load_device(conn, device_id)
        if device is None or int(device["revoked"]) != 0:
            raise AppError("device_not_found")
        if str(device["user_id"]) != user_id:
            raise AppError("forbidden")
        await conn.execute(
            "UPDATE dsh_devices SET public_key = ?, key_updated_at = ? WHERE device_id = ?",
            (public_key.lower(), at_ms, device_id),
        )
        return {"device_id": device_id, "public_key": public_key.lower(), "updated_at_ms": at_ms}

    return await services.writer.submit(txn)


async def issue_challenge(services: Services, user_id: str, *, device_id: str) -> dict[str, Any]:
    """签发一次性挑战（5 分钟内有效）。"""
    at_ms = now_ms()
    nonce = secrets.token_hex(32)

    async def txn(conn: aiosqlite.Connection) -> dict[str, Any]:
        device = await _load_device(conn, device_id)
        if device is None or int(device["revoked"]) != 0:
            raise AppError("device_not_found")
        if str(device["user_id"]) != user_id:
            raise AppError("forbidden")
        if not device.get("public_key"):
            raise AppError("device_key_missing")
        await conn.execute("DELETE FROM device_challenges WHERE expires_at <= ?", (at_ms,))
        await conn.execute(
            """
            INSERT INTO device_challenges (device_id, nonce, issued_at, expires_at)
            VALUES (?, ?, ?, ?)
            """,
            (device_id, nonce, at_ms, at_ms + CHALLENGE_TTL_MS),
        )
        return {"device_id": device_id, "nonce": nonce, "expires_at_ms": at_ms + CHALLENGE_TTL_MS}

    return await services.writer.submit(txn)


async def prove(
    services: Services, user_id: str, *, device_id: str, nonce: str, signature: str
) -> dict[str, Any]:
    """校验挑战签名并签发短期设备证明。挑战只能使用一次。"""
    at_ms = now_ms()
    proof_token, expires_at = create_device_proof(
        services.settings.jwt_secret,
        user_id,
        device_id,
        ttl_minutes=PROOF_TTL_MINUTES,
        now_ms=at_ms,
    )

    async def txn(conn: aiosqlite.Connection) -> dict[str, Any]:
        device = await _load_device(conn, device_id)
        if device is None or int(device["revoked"]) != 0:
            raise AppError("device_not_found")
        if str(device["user_id"]) != user_id:
            raise AppError("forbidden")
        public_key = device.get("public_key")
        if not public_key:
            raise AppError("device_key_missing")

        cursor = await conn.execute(
            "SELECT expires_at, used_at FROM device_challenges WHERE device_id = ? AND nonce = ?",
            (device_id, nonce),
        )
        row = await cursor.fetchone()
        await cursor.close()
        if row is None:
            raise AppError("challenge_not_found")
        if row["used_at"] is not None:
            raise AppError("challenge_used")
        if int(row["expires_at"]) <= at_ms:
            raise AppError("challenge_expired")
        if not verify(str(public_key), _challenge_message(device_id, nonce), signature):
            raise AppError("invalid_signature")

        await conn.execute(
            "UPDATE device_challenges SET used_at = ? WHERE device_id = ? AND nonce = ?",
            (at_ms, device_id, nonce),
        )
        return {
            "device_id": device_id,
            "proof_token": proof_token,
            "expires_at_ms": expires_at,
        }

    return await services.writer.submit(txn)
