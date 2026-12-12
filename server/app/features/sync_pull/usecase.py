"""增量拉取用例。"""

from __future__ import annotations

import aiosqlite

from app.core_domain.errors import AppError
from app.db import groups as groups_repo
from app.db import ops as ops_repo
from app.features.auth.reauth_support import encode, one, permission_epoch, record_baseline
from app.features.sync_pull.port import ServicesPort as Services

# 单组硬上限：复合命令本身有更小的上限（模板 2000 op、删除分支 500 op），
# 这里只防实现异常导致的超大组。硬上限内一律补齐，否则客户端永远装不上这一组。
GROUP_HARD_CAP = 10_000


async def _extend_to_group_boundary(conn, rows: list) -> list:
    """页尾落在原子组中间时补齐整组，避免客户端看到半组结果。"""
    if not rows:
        return rows
    last_seq = int(rows[-1]["seq"])
    cursor = await conn.execute(
        """
        SELECT end_seq FROM atomic_group
        WHERE start_seq <= ? AND end_seq > ?
        ORDER BY end_seq LIMIT 1
        """,
        (last_seq, last_seq),
    )
    row = await cursor.fetchone()
    await cursor.close()
    if row is None:
        return rows
    end_seq = int(row["end_seq"])
    if end_seq - last_seq > GROUP_HARD_CAP:
        raise AppError("atomic_group_too_large")
    cursor = await conn.execute(
        "SELECT * FROM op_log WHERE seq > ? AND seq <= ? ORDER BY seq",
        (last_seq, end_seq),
    )
    extra = await cursor.fetchall()
    await cursor.close()
    return [*rows, *extra]


async def pull(
    services: Services,
    user_id: str,
    *,
    workspace_id: str | None,
    since_seq: int,
    limit: int,
) -> dict:
    async def load(conn):
        accessible: list[str] | None = None
        if workspace_id is not None:
            await _require_membership(conn, workspace_id, user_id)
            rows = await _fetch_page(conn, workspace_id, since_seq, limit)
        else:
            accessible = await _accessible_workspaces(conn, user_id)
            rows = await _fetch_page_multi(conn, accessible, since_seq, limit)

        rows = await _extend_to_group_boundary(conn, rows)
        last_seq = int(rows[-1]["seq"]) if rows else since_seq
        # 补齐整组后一页可能多于 limit，因此 has_more 一律按「实际最后序号」重算。
        has_more = False
        if rows:
            has_more = await _has_more(conn, workspace_id, last_seq)
            if has_more is False and workspace_id is None:
                has_more = await _has_more_any(conn, user_id, last_seq)

        server_seq = await ops_repo.latest_seq(conn)
        server_hlc = await ops_repo.server_hlc_snapshot(conn)
        if workspace_id is None and rows:
            scope = await permission_epoch(conn, user_id)
            previous = await one(
                conn,
                "SELECT permission_epoch FROM reauth_pull_baselines WHERE user_id = ? AND seq = ?",
                (user_id, since_seq),
            )
            if since_seq == 0 or (previous and previous[0] == encode(scope)):
                await record_baseline(conn, user_id, last_seq, scope)
        visible = (
            accessible
            if accessible is not None
            else ([workspace_id] if workspace_id is not None else None)
        )
        groups = (
            await groups_repo.groups_between(
                conn, workspace_ids=visible, since_seq=since_seq, until_seq=last_seq
            )
            if rows
            else []
        )
        return rows, last_seq, has_more, server_seq, server_hlc, groups

    if workspace_id is None:
        rows, last_seq, has_more, server_seq, server_hlc, groups = await services.writer.submit(
            load
        )
    else:
        async with services.read.acquire() as conn:
            rows, last_seq, has_more, server_seq, server_hlc, groups = await load(conn)

    return {
        "ops": [ops_repo.row_to_op(row).to_wire() for row in rows],
        "next_seq": last_seq,
        "has_more": has_more,
        "server_seq": server_seq,
        "server_hlc": server_hlc.to_wire(),
        # 原子组边界：本页涉及到的组。v1 客户端可忽略，v2 客户端据此整组安装。
        "groups": groups,
    }


async def _require_membership(conn: aiosqlite.Connection, workspace_id: str, user_id: str) -> None:
    cursor = await conn.execute("SELECT 1 FROM workspaces WHERE workspace_id = ?", (workspace_id,))
    exists = await cursor.fetchone()
    await cursor.close()
    if exists is None:
        raise AppError("workspace_not_found")

    cursor = await conn.execute(
        "SELECT role, removed FROM memberships WHERE workspace_id = ? AND user_id = ?",
        (workspace_id, user_id),
    )
    row = await cursor.fetchone()
    await cursor.close()
    if row is None or row["removed"]:
        raise AppError("workspace_access_revoked")


async def _accessible_workspaces(conn: aiosqlite.Connection, user_id: str) -> list[str]:
    cursor = await conn.execute(
        "SELECT workspace_id FROM memberships WHERE user_id = ? AND removed = 0",
        (user_id,),
    )
    rows = await cursor.fetchall()
    await cursor.close()
    return [str(row[0]) for row in rows]


async def _fetch_page(
    conn: aiosqlite.Connection, workspace_id: str, since_seq: int, limit: int
) -> list[aiosqlite.Row]:
    cursor = await conn.execute(
        """
        SELECT * FROM op_log
        WHERE workspace_id = ? AND seq > ?
        ORDER BY seq
        LIMIT ?
        """,
        (workspace_id, since_seq, limit),
    )
    rows = await cursor.fetchall()
    await cursor.close()
    return list(rows)


async def _fetch_page_multi(
    conn: aiosqlite.Connection,
    workspace_ids: list[str],
    since_seq: int,
    limit: int,
) -> list[aiosqlite.Row]:
    if not workspace_ids:
        return []
    placeholders = ",".join("?" for _ in workspace_ids)
    # 占位符数量由工作区列表长度决定，值全部走参数绑定。
    cursor = await conn.execute(
        f"""
        SELECT * FROM op_log
        WHERE workspace_id IN ({placeholders}) AND seq > ?
        ORDER BY seq
        LIMIT ?
        """,  # noqa: S608
        (*workspace_ids, since_seq, limit),
    )
    rows = await cursor.fetchall()
    await cursor.close()
    return list(rows)


async def _has_more(conn: aiosqlite.Connection, workspace_id: str | None, last_seq: int) -> bool:
    if workspace_id is None:
        return False
    cursor = await conn.execute(
        "SELECT 1 FROM op_log WHERE workspace_id = ? AND seq > ? LIMIT 1",
        (workspace_id, last_seq),
    )
    row = await cursor.fetchone()
    await cursor.close()
    return row is not None


async def _has_more_any(conn: aiosqlite.Connection, user_id: str, last_seq: int) -> bool:
    cursor = await conn.execute(
        """
        SELECT 1 FROM op_log o
        JOIN memberships m ON m.workspace_id = o.workspace_id
        WHERE m.user_id = ? AND m.removed = 0 AND o.seq > ?
        LIMIT 1
        """,
        (user_id, last_seq),
    )
    row = await cursor.fetchone()
    await cursor.close()
    return row is not None
