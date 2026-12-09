"""账号永久删除。

三条硬约束，改动前务必理解：

1. **独占工作区（自己是 owner 且没有其他有效成员）连数据一起物理删除**——这是「永久」的实质。
   op_log / entities / snapshots / 提醒索引 / 工作区行全部清掉，事后无从恢复。
2. **共享工作区只移除成员关系，绝不删 op**。那里的 op 包含该用户建的任务与清单，
   其他成员还在用；删掉会让他们的投影失去 `__created` 依据，数据直接错乱。
   为了让成员列表不再显示他，补一条 `membership.__removed` 服务端 op（与 `remove()` 同一写法）。
3. **历史 op 里的 actor_id 原样保留**。已删用户查不回用户名，改由读取路径降级显示为
   「匿名」——不回溯改写历史，避免为一次注销付出全量更新的代价。

两道安全闸在预检和执行时各查一次（预检到执行之间可能有人加入工作区）：`delete_blocked`
与「最后一名管理员」。密码校验通过后只签发一次性令牌，密码不会在最终那次请求里再传一遍。
"""

from __future__ import annotations

import asyncio
from typing import Any

import aiosqlite

from app.core_domain.errors import AppError
from app.features.auth.port import ServicesPort as Services
from app.infra.clock import now_ms
from app.infra.security import new_opaque_token, sha256_hex, verify_password

# 确认令牌有效期。够用户读完最终确认页，又不至于让一把「可删号」的钥匙长期有效。
TOKEN_TTL_MS = 5 * 60 * 1000


async def preflight(services: Services, user_id: str) -> dict[str, Any]:
    """删除前预览：能不能删、被什么挡住、将删掉多少。"""
    async with services.read.acquire() as conn:
        info = await _inspect(conn, user_id)
    return _public(info)


async def prepare(services: Services, user_id: str, password: str) -> dict[str, Any]:
    """校验密码并签发一次性确认令牌。"""
    at = now_ms()
    async with services.read.acquire() as conn:
        cursor = await conn.execute(
            "SELECT password_hash, disabled FROM users WHERE user_id = ?", (user_id,)
        )
        row = await cursor.fetchone()
        await cursor.close()
    if row is None:
        raise AppError("account_not_found")
    if int(row["disabled"]) != 0:
        raise AppError("account_disabled")
    # bcrypt 是 CPU 密集的，放线程池里算，别在事件循环上阻塞其他请求。
    if not await asyncio.to_thread(verify_password, password, row["password_hash"]):
        raise AppError("invalid_credentials")

    token = new_opaque_token()
    digest = sha256_hex(token)
    expires_at = at + TOKEN_TTL_MS

    async def txn(conn: aiosqlite.Connection) -> dict[str, Any]:
        info = await _inspect(conn, user_id)
        _reject_if_blocked(info)
        await _guard_last_admin(conn, user_id)
        await conn.execute(
            "INSERT INTO account_delete_tokens (token_hash, user_id, issued_at, expires_at) "
            "VALUES (?, ?, ?, ?)",
            (digest, user_id, at, expires_at),
        )
        return {"token": token, "expires_at": expires_at, "summary": _public(info)}

    return await services.writer.submit(txn)


async def delete_account(services: Services, user_id: str, token: str) -> dict[str, Any]:
    """消费令牌并执行删除。整个过程在同一个写事务里，任一步失败全部回滚。"""
    at = now_ms()
    digest = sha256_hex(token)

    async def txn(conn: aiosqlite.Connection) -> dict[str, Any]:
        await _consume_token(conn, digest, user_id, at)
        info = await _inspect(conn, user_id)
        _reject_if_blocked(info)
        await _guard_last_admin(conn, user_id)

        for workspace_id in info["shared"]:
            await _leave_workspace(conn, workspace_id, user_id, at)
        deleted_ops = 0
        for workspace_id in info["owned"]:
            deleted_ops += await _purge_workspace(conn, workspace_id)
        account = await _purge_account(conn, user_id, at)
        await conn.execute("DELETE FROM users WHERE user_id = ?", (user_id,))
        return {
            "owned_workspaces": len(info["owned"]),
            "left_workspaces": len(info["shared"]),
            "deleted_ops": deleted_ops,
            **account,
        }

    return await services.writer.submit(txn)


async def _inspect(conn: aiosqlite.Connection, user_id: str) -> dict[str, Any]:
    cursor = await conn.execute(
        """
        SELECT m.workspace_id, m.role, w.name, w.deleted,
               (SELECT COUNT(*) FROM memberships m2
                 WHERE m2.workspace_id = m.workspace_id
                   AND m2.removed = 0 AND m2.user_id <> m.user_id) AS others
          FROM memberships m
          JOIN workspaces w ON w.workspace_id = m.workspace_id
         WHERE m.user_id = ? AND m.removed = 0
        """,
        (user_id,),
    )
    rows = await cursor.fetchall()
    await cursor.close()

    owned: list[str] = []
    shared: list[str] = []
    blocked: list[dict[str, Any]] = []
    for row in rows:
        others = int(row["others"])
        # 已删除的工作区不再算「独占」：数据早已不可见，按共享处理（只摘成员关系）。
        is_owner = row["role"] == "owner" and int(row["deleted"]) == 0
        if not is_owner:
            shared.append(row["workspace_id"])
        elif others > 0:
            blocked.append(
                {
                    "workspace_id": row["workspace_id"],
                    "name": row["name"] or "未命名工作区",
                    "member_count": others,
                }
            )
        else:
            owned.append(row["workspace_id"])

    counts = {
        "tasks": await _count_entities(conn, owned, "task"),
        "lists": await _count_entities(conn, owned, "list"),
        "tags": await _count_entities(conn, owned, "tag"),
    }
    return {
        "owned": owned,
        "shared": shared,
        "blocked": blocked,
        "counts": counts,
        "last_admin": await _is_last_admin(conn, user_id),
    }


def _public(info: dict[str, Any]) -> dict[str, Any]:
    return {
        # 唯一管理员也删不掉自己，所以要一并算进 can_delete：
        # 预检阶段就告诉用户，别让他等完 8 秒、输完密码才被拒。
        "can_delete": not info["blocked"] and not info["last_admin"],
        "blocked": info["blocked"],
        "last_admin": info["last_admin"],
        "counts": info["counts"],
        "owned_workspaces": len(info["owned"]),
        "shared_workspaces": len(info["shared"]),
    }


def _reject_if_blocked(info: dict[str, Any]) -> None:
    blocked = info["blocked"]
    if not blocked:
        return
    names = "、".join(str(item["name"]) for item in blocked)
    raise AppError(
        "delete_blocked",
        message=f"这些工作区还有其他人：{names}。请先转让所有权，或移除全部成员。",
        details={"blocked": blocked},
    )


async def _is_last_admin(conn: aiosqlite.Connection, user_id: str) -> bool:
    """该账号是不是唯一还能用的管理员。

    删掉它会让管理面板再也无人可进。预检与执行都看这一个判断：
    预检用来提前告知，执行用来兜底（预检到执行之间可能刚册封了别人）。
    """
    cursor = await conn.execute(
        "SELECT is_admin, disabled FROM users WHERE user_id = ?", (user_id,)
    )
    row = await cursor.fetchone()
    await cursor.close()
    if row is None or int(row["is_admin"]) == 0:
        return False
    cursor = await conn.execute(
        "SELECT COUNT(*) FROM users WHERE is_admin = 1 AND disabled = 0 AND user_id <> ?",
        (user_id,),
    )
    others = await cursor.fetchone()
    await cursor.close()
    return others is not None and int(others[0]) == 0


async def _guard_last_admin(conn: aiosqlite.Connection, user_id: str) -> None:
    if await _is_last_admin(conn, user_id):
        raise AppError("last_admin")


async def _consume_token(
    conn: aiosqlite.Connection, digest: str, user_id: str, at: int
) -> None:
    cursor = await conn.execute(
        "SELECT user_id, expires_at, used_at FROM account_delete_tokens WHERE token_hash = ?",
        (digest,),
    )
    row = await cursor.fetchone()
    await cursor.close()
    if row is None or row["user_id"] != user_id:
        raise AppError("delete_token_invalid")
    if row["used_at"] is not None:
        raise AppError("delete_token_used")
    if int(row["expires_at"]) <= at:
        raise AppError("delete_token_expired")
    await conn.execute(
        "UPDATE account_delete_tokens SET used_at = ? WHERE token_hash = ?", (at, digest)
    )


async def _count_entities(
    conn: aiosqlite.Connection, workspace_ids: list[str], entity_type: str
) -> int:
    if not workspace_ids:
        return 0
    placeholders = ",".join("?" for _ in workspace_ids)
    # 占位符数量由列表长度决定，值全部走参数绑定。
    cursor = await conn.execute(
        f"SELECT COUNT(DISTINCT entity_id) FROM op_log "  # noqa: S608
        f"WHERE entity_type = ? AND field = '__created' "
        f"AND workspace_id IN ({placeholders})",
        (entity_type, *workspace_ids),
    )
    row = await cursor.fetchone()
    await cursor.close()
    return int(row[0]) if row and row[0] is not None else 0


async def _leave_workspace(
    conn: aiosqlite.Connection, workspace_id: str, user_id: str, at: int
) -> None:
    """共享工作区：只写一条「已移除」，op 与数据一概不动。"""
    from app.features.seed.usecase import append_server_op

    await append_server_op(
        conn,
        workspace_id=workspace_id,
        entity_type="membership",
        entity_id=f"{workspace_id}:{user_id}",
        operation="set",
        field_name="__removed",
        value=True,
        actor_id=user_id,
        now_ms=at,
        source="system",
    )


async def _purge_workspace(conn: aiosqlite.Connection, workspace_id: str) -> int:
    """独占工作区：连 op_log 一起清空，返回删掉的 op 条数。"""
    cursor = await conn.execute(
        "SELECT COUNT(*) FROM op_log WHERE workspace_id = ?", (workspace_id,)
    )
    row = await cursor.fetchone()
    await cursor.close()
    ops = int(row[0]) if row else 0
    for statement in (
        "DELETE FROM dsh_remind_index WHERE workspace_id = ?",
        "DELETE FROM op_log WHERE workspace_id = ?",
        "DELETE FROM entities WHERE workspace_id = ?",
        "DELETE FROM snapshots WHERE workspace_id = ?",
        "DELETE FROM label_migrations WHERE workspace_id = ?",
        "DELETE FROM fallback_migrations WHERE workspace_id = ?",
        "DELETE FROM memberships WHERE workspace_id = ?",
        "DELETE FROM workspaces WHERE workspace_id = ?",
    ):
        await conn.execute(statement, (workspace_id,))
    return ops


async def _purge_account(
    conn: aiosqlite.Connection, user_id: str, at: int
) -> dict[str, int]:
    """账号级数据：设备、令牌、应用凭证、DSH 消息与提醒投递记录。"""
    # dsh_acks.seq 外键引用 dsh_messages.seq，必须先删应答再删消息。
    await conn.execute(
        "DELETE FROM dsh_acks WHERE seq IN (SELECT seq FROM dsh_messages WHERE user_id = ?)",
        (user_id,),
    )
    for statement in (
        "DELETE FROM dsh_messages WHERE user_id = ?",
        "DELETE FROM dsh_reminder_fires WHERE user_id = ?",
    ):
        await conn.execute(statement, (user_id,))

    async def count_delete(statement: str) -> int:
        cursor = await conn.execute(statement, (user_id,))
        changed = cursor.rowcount if cursor.rowcount is not None and cursor.rowcount > 0 else 0
        await cursor.close()
        return changed

    apps = await count_delete("DELETE FROM dsh_apps WHERE user_id = ?")
    devices = await count_delete("DELETE FROM dsh_devices WHERE user_id = ?")
    tokens = await count_delete("DELETE FROM refresh_tokens WHERE user_id = ?")
    for statement in (
        "DELETE FROM reauth_op_receipts WHERE user_id = ?",
        "DELETE FROM reauth_pull_baselines WHERE user_id = ?",
        "DELETE FROM reauth_attempts WHERE user_id = ?",
        "DELETE FROM account_delete_tokens WHERE user_id = ?",
        "DELETE FROM memberships WHERE user_id = ?",
    ):
        await conn.execute(statement, (user_id,))
    # 他签发的、尚未使用的邀请码一并作废：账号没了却还能拉人进来是说不通的。
    await conn.execute(
        "UPDATE invite_codes SET revoked_at = ? "
        "WHERE created_by = ? AND used_at IS NULL AND revoked_at IS NULL",
        (at, user_id),
    )
    return {"revoked_tokens": tokens, "revoked_devices": devices, "revoked_apps": apps}
