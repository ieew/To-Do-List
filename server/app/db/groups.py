"""原子组：一次复合命令写入的连续 op 区间。"""

from __future__ import annotations

import aiosqlite


async def record_group(
    conn: aiosqlite.Connection,
    *,
    group_id: str,
    workspace_id: str,
    kind: str,
    seqs: list[int],
    created_at_ms: int,
) -> None:
    """登记组边界；同一 group_id 重复登记按区间扩大（幂等重试）。"""
    if not seqs:
        return
    start = min(seqs)
    end = max(seqs)
    count = len(seqs)
    await conn.execute(
        """
        INSERT INTO atomic_group
          (group_id, workspace_id, kind, start_seq, end_seq, op_count, created_at_ms)
        VALUES (?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(group_id) DO UPDATE SET
          start_seq = MIN(atomic_group.start_seq, excluded.start_seq),
          end_seq   = MAX(atomic_group.end_seq, excluded.end_seq),
          op_count  = MAX(atomic_group.op_count, excluded.op_count)
        """,
        (group_id, workspace_id, kind, start, end, count, created_at_ms),
    )


async def groups_between(
    conn: aiosqlite.Connection,
    *,
    workspace_ids: list[str] | None,
    since_seq: int,
    until_seq: int,
) -> list[dict]:
    """返回与 (since_seq, until_seq] 有交叠、且调用者可见的组。

    `workspace_ids=None` 表示不限工作区（仅供内部工具使用）；pull 必须传入
    当前用户可访问的工作区列表，否则会把不可见工作区的组边界发给客户端，
    导致客户端等一个永远拉不到的组而停止同步。
    """
    if workspace_ids is not None and not workspace_ids:
        return []
    if workspace_ids is None:
        cursor = await conn.execute(
            """
            SELECT group_id, workspace_id, kind, start_seq, end_seq, op_count
            FROM atomic_group
            WHERE end_seq > ? AND start_seq <= ?
            ORDER BY start_seq
            """,
            (since_seq, until_seq),
        )
    else:
        placeholders = ",".join("?" for _ in workspace_ids)
        cursor = await conn.execute(
            f"""
            SELECT group_id, workspace_id, kind, start_seq, end_seq, op_count
            FROM atomic_group
            WHERE workspace_id IN ({placeholders}) AND end_seq > ? AND start_seq <= ?
            ORDER BY start_seq
            """,  # noqa: S608 - 占位符由常量拼接，值走参数绑定
            [*workspace_ids, since_seq, until_seq],
        )
    rows = [dict(row) for row in await cursor.fetchall()]
    await cursor.close()
    return rows


async def seq_mark(conn: aiosqlite.Connection) -> int:
    """当前最大 seq；复合命令用「写入前后」的差集登记组边界。"""
    cursor = await conn.execute("SELECT COALESCE(MAX(seq), 0) FROM op_log")
    row = await cursor.fetchone()
    await cursor.close()
    return int(row[0]) if row else 0


async def record_range(
    conn: aiosqlite.Connection,
    *,
    group_id: str,
    workspace_id: str,
    kind: str,
    before_seq: int,
    created_at_ms: int,
) -> None:
    """把 (before_seq, 当前最大 seq] 登记为一组；Writer 串行写入保证区间准确。"""
    after_seq = await seq_mark(conn)
    if after_seq <= before_seq:
        return
    await record_group(
        conn,
        group_id=group_id,
        workspace_id=workspace_id,
        kind=kind,
        seqs=list(range(before_seq + 1, after_seq + 1)),
        created_at_ms=created_at_ms,
    )
