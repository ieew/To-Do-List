"""应用推送凭证（§13 Q4）。

设计取舍：**应用持 token 即可代表所属用户推送**，不做「应用 → 用户」的逐项授权，
也不做配额。理由是这个服务本身就是单用户自建的通知渠道，授权流程只会增加一层
不会有人维护的界面；真正需要隔离时，用「一个应用一个 token」直接撤销更干脆。

token 只在创建时返回一次，库里只留 sha256：
- 每次请求都要校验，用 argon2 会显著拖慢推送路径；
- sha256 足够，因为 token 本身是 32 字节随机数，没有离线爆破空间。

scope 限制 token 能做什么：`notify`（只能发通知）、`clipboard`（只能发剪贴板）、
`both`（默认）。校验放在 `push` 的入口，不在存储层。
"""

from __future__ import annotations

import logging
import secrets
import time
from typing import Any, Literal

from app.core_domain.errors import AppError
from app.infra.security import new_id, sha256_hex

logger = logging.getLogger("todo.dsh")

APP_PREFIX = "dshapp_"
SCOPES = frozenset({"notify", "clipboard", "both"})
Scope = Literal["notify", "clipboard", "both"]


def hash_token(token: str) -> str:
    return sha256_hex(token)


def looks_like_app_token(token: str) -> bool:
    return token.startswith(APP_PREFIX)


def _check_name(name: str) -> str:
    name = (name or "").strip()
    if not 1 <= len(name) <= 64:
        raise AppError("invalid_request", message="应用名需要 1–64 个字符")
    return name


def _check_scope(scope: str | None) -> str:
    value = (scope or "both").strip()
    if value not in SCOPES:
        raise AppError("invalid_request", message="scope 只能是 notify / clipboard / both")
    return value


async def create(services: Any, *, user_id: str, name: str, scope: str = "both") -> dict[str, Any]:
    """创建应用凭证，返回一次性的明文 token。"""
    name = _check_name(name)
    scope = _check_scope(scope)
    token = APP_PREFIX + secrets.token_hex(16)
    app_id = new_id("app")
    at = int(time.time() * 1000)

    async def txn(conn) -> int:
        await conn.execute(
            """
            INSERT INTO dsh_apps
              (app_id, user_id, name, token_hash, scope, token_prefix, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """,
            (app_id, user_id, name, hash_token(token), scope, token[:12], at),
        )
        return 1

    await services.writer.submit(txn)
    return {
        "app_id": app_id,
        "name": name,
        "scope": scope,
        "token_prefix": token[:12],
        "created_at": at,
        "token": token,
    }


async def resolve(services: Any, token: str) -> str | None:
    """token → user_id；无效或已撤销返回 None。"""
    found = await resolve_scoped(services, token)
    return found[0] if found else None


async def resolve_scoped(services: Any, token: str) -> tuple[str, str] | None:
    """token → (user_id, scope)；无效或已撤销返回 None。"""
    if not looks_like_app_token(token):
        return None
    async with services.read.acquire() as conn:
        cursor = await conn.execute(
            "SELECT app_id, user_id, scope, revoked_at FROM dsh_apps WHERE token_hash = ?",
            (hash_token(token),),
        )
        row = await cursor.fetchone()
        await cursor.close()
    if row is None or row["revoked_at"] is not None:
        return None
    return str(row["user_id"]), str(row["scope"] or "both")


async def touch(services: Any, token: str) -> None:
    """记录最近使用时间。失败不影响推送——这是纯运维信息。"""
    try:
        at = int(time.time() * 1000)
        digest = hash_token(token)

        async def txn(conn) -> int:
            await conn.execute(
                "UPDATE dsh_apps SET last_used_at = ? WHERE token_hash = ?", (at, digest)
            )
            return 1

        await services.writer.submit(txn)
    except Exception:  # noqa: BLE001 - 统计信息写失败不该让推送失败
        logger.debug("写入 dsh_apps.last_used_at 失败，忽略", exc_info=True)


async def list_for_user(services: Any, user_id: str) -> list[dict[str, Any]]:
    async with services.read.acquire() as conn:
        cursor = await conn.execute(
            """
            SELECT app_id, name, scope, token_prefix, created_at, last_used_at, revoked_at
            FROM dsh_apps WHERE user_id = ? ORDER BY created_at DESC
            """,
            (user_id,),
        )
        rows = await cursor.fetchall()
        await cursor.close()
    return [
        {
            "app_id": row["app_id"],
            "name": row["name"],
            "scope": row["scope"] or "both",
            "token_prefix": row["token_prefix"],
            "created_at": row["created_at"],
            "last_used_at": row["last_used_at"],
            "revoked": row["revoked_at"] is not None,
        }
        for row in rows
    ]


async def rename(services: Any, *, user_id: str, app_id: str, name: str) -> dict[str, Any] | None:
    name = _check_name(name)

    async def txn(conn) -> int:
        cursor = await conn.execute(
            "UPDATE dsh_apps SET name = ? WHERE app_id = ? AND user_id = ? AND revoked_at IS NULL",
            (name, app_id, user_id),
        )
        changed = cursor.rowcount
        await cursor.close()
        return changed

    if not await services.writer.submit(txn):
        return None
    return {"app_id": app_id, "name": name}


async def revoke(services: Any, *, user_id: str, app_id: str) -> bool:
    at = int(time.time() * 1000)

    async def txn(conn) -> int:
        cursor = await conn.execute(
            """
            UPDATE dsh_apps SET revoked_at = ?
            WHERE app_id = ? AND user_id = ? AND revoked_at IS NULL
            """,
            (at, app_id, user_id),
        )
        changed = cursor.rowcount
        await cursor.close()
        return changed

    return bool(await services.writer.submit(txn))


async def create_app(
    services: Any, *, user_id: str, name: str, scope: str = "both"
) -> dict[str, Any]:
    return await create(services, user_id=user_id, name=name, scope=scope)
