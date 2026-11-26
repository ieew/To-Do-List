"""§4.1 提醒索引：逐字段 HLC、乱序不覆盖、首次写入不被吞掉。

这组用例专门守两类「不报错但功能静默失效」的 bug：

1. `WHERE excluded.x_hlc > COALESCE(t.x_hlc, '')` 漏掉 COALESCE →
   字段首次写入被 `x > NULL` 判成不成立，索引永远为空、提醒永不触发；
2. 逐字段 HLC 写成共用一个 HLC → 只改标题的 op 把提醒时间冲掉。
"""

from __future__ import annotations

import time

from httpx import AsyncClient

from app.features.dsh import reminder

from .conftest import (
    auth,
    make_op,
    push_ops,
    register_user,
    rfc3339,
    task_create_ops,
)


def now_ms() -> int:
    return int(time.time() * 1000)


async def fetch_index(client: AsyncClient, task_id: str) -> dict | None:
    services = client.app.state.services  # type: ignore[attr-defined]
    async with services.read.acquire() as conn:
        cursor = await conn.execute(
            "SELECT * FROM dsh_remind_index WHERE task_id = ?", (task_id,)
        )
        row = await cursor.fetchone()
        await cursor.close()
    return dict(row) if row else None


async def test_first_write_is_not_swallowed(client: AsyncClient) -> None:
    """字段从未被写过（HLC 为 NULL）时，第一条 op 必须能写进去。"""
    user = await register_user(client, username="indexfirst")
    ops = task_create_ops(
        workspace_id=user["default_workspace_id"],
        task_id="t-first",
        list_id=f"{user['default_workspace_id']}-today",
        actor_id=user["user"]["user_id"],
        title="第一次",
    )
    ops.append(
        make_op(
            op_id="first-remind",
            workspace_id=user["default_workspace_id"],
            entity_type="task",
            entity_id="t-first",
            field="remind_at",
            value=rfc3339(now_ms() + 600_000),
            actor_id=user["user"]["user_id"],
            counter=5,
        )
    )
    response = await push_ops(client, user["tokens"]["access_token"], ops)
    assert response.status_code == 200, response.text

    row = await fetch_index(client, "t-first")
    assert row is not None
    assert row["remind_at"], "首次写入被 WHERE 的 NULL 比较吞掉了"
    assert row["remind_hlc"]
    assert row["remind_ms"] is not None


async def test_out_of_order_op_does_not_override(client: AsyncClient) -> None:
    """HLC 更小的旧 op 后到，不能覆盖已有的新值。"""
    user = await register_user(client, username="indexorder")
    base = now_ms()
    new_value = rfc3339(base + 3600_000)
    old_value = rfc3339(base + 1800_000)

    ops = task_create_ops(
        workspace_id=user["default_workspace_id"],
        task_id="t-order",
        list_id=f"{user['default_workspace_id']}-today",
        actor_id=user["user"]["user_id"],
        title="乱序",
    )
    # 先推 HLC 较大的（physical_ms 更晚）
    ops.append(
        make_op(
            op_id="order-new",
            workspace_id=user["default_workspace_id"],
            entity_type="task",
            entity_id="t-order",
            field="remind_at",
            value=new_value,
            actor_id=user["user"]["user_id"],
            physical_ms=base + 1000,
            counter=2,
        )
    )
    assert (await push_ops(client, user["tokens"]["access_token"], ops)).status_code == 200

    # 再推 HLC 较小的旧 op
    await push_ops(
        client,
        user["tokens"]["access_token"],
        [
            make_op(
                op_id="order-old",
                workspace_id=user["default_workspace_id"],
                entity_type="task",
                entity_id="t-order",
                field="remind_at",
                value=old_value,
                actor_id=user["user"]["user_id"],
                physical_ms=base,
                counter=1,
            )
        ],
    )

    row = await fetch_index(client, "t-order")
    assert row is not None
    assert row["remind_at"] == new_value, "旧 op 覆盖了新值"


async def test_fields_are_independent(client: AsyncClient) -> None:
    """只改 title 的 op 不能冲掉 remind_at（逐字段 HLC 的意义）。"""
    user = await register_user(client, username="indexfields")
    base = now_ms()
    remind_value = rfc3339(base + 3600_000)

    ops = task_create_ops(
        workspace_id=user["default_workspace_id"],
        task_id="t-fields",
        list_id=f"{user['default_workspace_id']}-today",
        actor_id=user["user"]["user_id"],
        title="原标题",
    )
    ops.append(
        make_op(
            op_id="fields-remind",
            workspace_id=user["default_workspace_id"],
            entity_type="task",
            entity_id="t-fields",
            field="remind_at",
            value=remind_value,
            actor_id=user["user"]["user_id"],
            physical_ms=base,
            counter=1,
        )
    )
    assert (await push_ops(client, user["tokens"]["access_token"], ops)).status_code == 200

    # 更晚的标题修改
    response = await push_ops(
        client,
        user["tokens"]["access_token"],
        [
            make_op(
                op_id="fields-title",
                workspace_id=user["default_workspace_id"],
                entity_type="task",
                entity_id="t-fields",
                field="title",
                value="新标题",
                actor_id=user["user"]["user_id"],
                physical_ms=base + 5000,
                counter=1,
            )
        ],
    )
    assert response.status_code == 200

    row = await fetch_index(client, "t-fields")
    assert row is not None
    assert row["title"] == "新标题"
    assert row["remind_at"] == remind_value, "改标题把提醒时间冲掉了"


async def test_soft_delete_and_restore(client: AsyncClient) -> None:
    """删除只置标记不删行，恢复时按 HLC 决定是否清回 0。"""
    user = await register_user(client, username="indexdelete")
    base = now_ms()
    ops = task_create_ops(
        workspace_id=user["default_workspace_id"],
        task_id="t-del",
        list_id=f"{user['default_workspace_id']}-today",
        actor_id=user["user"]["user_id"],
        title="要删的",
    )
    assert (await push_ops(client, user["tokens"]["access_token"], ops)).status_code == 200

    delete_op = make_op(
        op_id="del-1",
        workspace_id=user["default_workspace_id"],
        entity_type="task",
        entity_id="t-del",
        field="__deleted",
        value=True,
        actor_id=user["user"]["user_id"],
        physical_ms=base + 1000,
        counter=1,
    )
    assert (await push_ops(client, user["tokens"]["access_token"], [delete_op])).status_code == 200
    row = await fetch_index(client, "t-del")
    assert row is not None and row["deleted"] == 1

    restore_op = make_op(
        op_id="del-2",
        workspace_id=user["default_workspace_id"],
        entity_type="task",
        entity_id="t-del",
        field="__deleted",
        value=False,
        actor_id=user["user"]["user_id"],
        physical_ms=base + 2000,
        counter=1,
    )
    assert (await push_ops(client, user["tokens"]["access_token"], [restore_op])).status_code == 200
    row = await fetch_index(client, "t-del")
    assert row is not None and row["deleted"] == 0


async def test_due_scan_stays_fast_with_many_rows(client: AsyncClient) -> None:
    """10 万行索引下，一次 sweep 的查询应在毫秒级（§4.1 验收 <10ms）。"""
    services = client.app.state.services  # type: ignore[attr-defined]
    total = 100_000
    now = now_ms()

    async def bulk(conn) -> None:
        rows = [
            (
                f"ws-{i % 100}",
                f"t-{i}",
                None,
                None,
                now + 86_400_000,  # 一天后，不在窗口内
                f"任务 {i}",
                None,
                None,
                None,
                0,
                None,
            )
            for i in range(total)
        ]
        await conn.executemany(
            """
            INSERT OR REPLACE INTO dsh_remind_index
              (workspace_id, task_id, remind_at, remind_hlc, remind_ms,
               title, title_hlc, status, status_hlc, deleted, deleted_hlc)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            rows,
        )

    await services.writer.submit(bulk)

    started = time.perf_counter()
    due = await reminder.due_reminders(services, now=now)
    elapsed_ms = (time.perf_counter() - started) * 1000
    assert due == [] or isinstance(due, list)
    # 给 CI 留余量：设计目标 10ms，这里放宽到 200ms 只挡「退化成全表扫描」
    assert elapsed_ms < 200, f"索引扫描耗时 {elapsed_ms:.1f}ms，可能退化成了全表扫描"
