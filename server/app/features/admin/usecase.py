"""管理员用例：总览、用户管理、邀请码管理。

管理员身份只存在 `users.is_admin`（不放进 JWT）：降权/禁用即时生效，
不需要等 access token 过期。
"""

from __future__ import annotations

from datetime import datetime
from typing import Any

import aiosqlite

from app.core_domain.errors import AppError
from app.features.admin.schemas import CreateInviteRequest, PatchUserRequest
from app.features.auth.port import ServicesPort as Services
from app.infra.clock import now_ms
from app.infra.security import new_id, new_invite_code

SHORT_INVITE_TTL_MS = 6 * 3600 * 1000


def _iso_from_ms(ms: int) -> str:
    return datetime.fromtimestamp(ms / 1000).astimezone().isoformat(timespec="seconds")


async def _fetch_admin(conn: aiosqlite.Connection, user_id: str) -> aiosqlite.Row:
    cursor = await conn.execute("SELECT * FROM users WHERE user_id = ?", (user_id,))
    row = await cursor.fetchone()
    await cursor.close()
    if row is None or int(row["is_admin"]) == 0 or int(row["disabled"]) != 0:
        raise AppError("forbidden")
    return row


async def require_admin(services: Services, user_id: str) -> None:
    async with services.read.acquire() as conn:
        await _fetch_admin(conn, user_id)


async def overview(services: Services, user_id: str) -> dict[str, Any]:
    await require_admin(services, user_id)
    at = now_ms()
    async with services.read.acquire() as conn:
        async def one(sql: str, params: tuple = ()) -> int:
            cursor = await conn.execute(sql, params)
            row = await cursor.fetchone()
            await cursor.close()
            return int(row[0]) if row else 0

        users_total = await one("SELECT COUNT(*) FROM users")
        users_disabled = await one("SELECT COUNT(*) FROM users WHERE disabled = 1")
        users_admins = await one("SELECT COUNT(*) FROM users WHERE is_admin = 1")
        workspaces_total = await one("SELECT COUNT(*) FROM workspaces WHERE deleted = 0")
        ops_total = await one("SELECT COALESCE(MAX(seq), 0) FROM op_log")
        invite_long = await one(
            "SELECT COUNT(*) FROM invite_codes "
            "WHERE kind = 'long' AND used_at IS NULL AND revoked_at IS NULL"
        )
        invite_short = await one(
            "SELECT COUNT(*) FROM invite_codes "
            "WHERE kind = 'short' AND used_at IS NULL AND revoked_at IS NULL "
            "AND expires_at > ?",
            (at,),
        )
        invite_used = await one("SELECT COUNT(*) FROM invite_codes WHERE used_at IS NOT NULL")
        invite_total = await one("SELECT COUNT(*) FROM invite_codes")
    return {
        "users": {
            "total": users_total,
            "active": users_total - users_disabled,
            "disabled": users_disabled,
            "admins": users_admins,
        },
        "workspaces": {"total": workspaces_total},
        "ops": {"total": ops_total},
        "invites": {
            "long_active": invite_long,
            "short_active": invite_short,
            "used": invite_used,
            "total": invite_total,
        },
        "server": {
            "protocol_version": services.settings.protocol_version,
            "uptime_seconds": 0,
        },
    }


def _admin_user_out(row: aiosqlite.Row) -> dict[str, Any]:
    return {
        "user_id": row["user_id"],
        "username": row["username"],
        "display_name": row["display_name"],
        "email": row["email"],
        "is_admin": int(row["is_admin"]) != 0,
        "disabled": int(row["disabled"]) != 0,
        "created_at": _iso_from_ms(int(row["created_at"])),
        "workspace_count": int(row["workspace_count"]),
    }


_USER_SELECT = """
SELECT u.*,
       (SELECT COUNT(*) FROM memberships m
        WHERE m.user_id = u.user_id AND m.removed = 0) AS workspace_count
FROM users u
"""


async def list_users(
    services: Services,
    user_id: str,
    *,
    query: str = "",
    limit: int = 50,
    offset: int = 0,
) -> dict[str, Any]:
    await require_admin(services, user_id)
    limit = max(1, min(limit, 200))
    offset = max(0, offset)
    pattern = f"%{query.strip()}%"
    async with services.read.acquire() as conn:
        if query.strip():
            where = (
                " WHERE u.username LIKE ? OR u.display_name LIKE ? "
                "OR COALESCE(u.email, '') LIKE ?"
            )
            params: tuple = (pattern, pattern, pattern)
        else:
            where = ""
            params = ()
        cursor = await conn.execute(
            f"{_USER_SELECT}{where} ORDER BY u.created_at DESC, u.user_id LIMIT ? OFFSET ?",  # noqa: S608
            (*params, limit, offset),
        )
        rows = await cursor.fetchall()
        await cursor.close()
        cursor = await conn.execute(f"SELECT COUNT(*) FROM users u{where}", params)  # noqa: S608
        row = await cursor.fetchone()
        await cursor.close()
        total = int(row[0]) if row else 0
    return {"users": [_admin_user_out(row) for row in rows], "total": total}


async def patch_user(
    services: Services, actor_id: str, target_id: str, payload: PatchUserRequest
) -> dict[str, Any]:
    at = now_ms()
    if payload.is_admin is None and payload.disabled is None:
        raise AppError("invalid_request", message="没有需要修改的字段")

    async def txn(conn: aiosqlite.Connection) -> dict[str, Any]:
        await _fetch_admin(conn, actor_id)
        cursor = await conn.execute("SELECT * FROM users WHERE user_id = ?", (target_id,))
        target = await cursor.fetchone()
        await cursor.close()
        if target is None:
            raise AppError("account_not_found")

        if payload.disabled is True and target_id == actor_id:
            raise AppError("cannot_disable_self")

        active_admins = 0
        if int(target["is_admin"]) != 0 and int(target["disabled"]) == 0:
            cursor = await conn.execute(
                "SELECT COUNT(*) FROM users WHERE is_admin = 1 AND disabled = 0"
            )
            row = await cursor.fetchone()
            await cursor.close()
            active_admins = int(row[0]) if row else 0

        losing_admin = int(target["is_admin"]) != 0 and (
            payload.is_admin is False or payload.disabled is True
        )
        if losing_admin and active_admins <= 1:
            raise AppError("last_admin")

        new_is_admin = int(target["is_admin"]) != 0
        if payload.is_admin is not None:
            new_is_admin = 1 if payload.is_admin else 0
        new_disabled = int(target["disabled"]) != 0
        if payload.disabled is not None:
            new_disabled = 1 if payload.disabled else 0
        await conn.execute(
            "UPDATE users SET is_admin = ?, disabled = ? WHERE user_id = ?",
            (new_is_admin, new_disabled, target_id),
        )

        cursor = await conn.execute(f"{_USER_SELECT} WHERE u.user_id = ?", (target_id,))  # noqa: S608
        updated = await cursor.fetchone()
        await cursor.close()
        assert updated is not None
        return _admin_user_out(updated)

    return await services.writer.submit(txn)


def _invite_out(row: aiosqlite.Row, at: int) -> dict[str, Any]:
    expires_at = row["expires_at"]
    expires = int(expires_at) if expires_at is not None else None
    active = (
        row["used_at"] is None
        and row["revoked_at"] is None
        and (expires is None or expires > at)
    )
    return {
        "code_id": row["code_id"],
        "code": row["code"],
        "kind": row["kind"],
        "created_at": _iso_from_ms(int(row["created_at"])),
        "expires_at": _iso_from_ms(expires) if expires is not None else None,
        "used_by": row["used_by"],
        "used_by_name": row["used_by_name"] if "used_by_name" in row.keys() else None,
        "used_at": _iso_from_ms(int(row["used_at"])) if row["used_at"] is not None else None,
        "revoked_at": (
            _iso_from_ms(int(row["revoked_at"])) if row["revoked_at"] is not None else None
        ),
        "active": active,
    }


async def list_invites(services: Services, user_id: str) -> dict[str, Any]:
    await require_admin(services, user_id)
    at = now_ms()
    async with services.read.acquire() as conn:
        cursor = await conn.execute(
            """
            SELECT i.*, u.display_name AS used_by_name
            FROM invite_codes i
            LEFT JOIN users u ON u.user_id = i.used_by
            ORDER BY i.created_at DESC
            LIMIT 200
            """
        )
        rows = await cursor.fetchall()
        await cursor.close()
    return {"invites": [_invite_out(row, at) for row in rows]}


async def create_invite(
    services: Services, user_id: str, payload: CreateInviteRequest
) -> dict[str, Any]:
    at = now_ms()

    async def txn(conn: aiosqlite.Connection) -> dict[str, Any]:
        await _fetch_admin(conn, user_id)
        code = new_invite_code()
        code_id = new_id("inv")
        expires_at = at + SHORT_INVITE_TTL_MS if payload.kind == "short" else None
        await conn.execute(
            """
            INSERT INTO invite_codes (code_id, code, kind, created_by, created_at, expires_at)
            VALUES (?, ?, ?, ?, ?, ?)
            """,
            (code_id, code, payload.kind, user_id, at, expires_at),
        )
        cursor = await conn.execute("SELECT * FROM invite_codes WHERE code_id = ?", (code_id,))
        row = await cursor.fetchone()
        await cursor.close()
        assert row is not None
        return _invite_out(row, at)

    return await services.writer.submit(txn)


async def revoke_invite(services: Services, user_id: str, code_id: str) -> None:
    at = now_ms()

    async def txn(conn: aiosqlite.Connection) -> None:
        await _fetch_admin(conn, user_id)
        cursor = await conn.execute(
            "SELECT used_at, revoked_at FROM invite_codes WHERE code_id = ?", (code_id,)
        )
        row = await cursor.fetchone()
        await cursor.close()
        if row is None:
            raise AppError("invite_not_found")
        if row["used_at"] is not None:
            raise AppError("invite_already_used")
        if row["revoked_at"] is not None:
            return
        await conn.execute(
            "UPDATE invite_codes SET revoked_at = ? WHERE code_id = ?", (at, code_id)
        )

    await services.writer.submit(txn)
