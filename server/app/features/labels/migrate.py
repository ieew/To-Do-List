"""分类与标签体系升级：把与系统级分类同名的旧标签自动合并到分类。

升级后「分类」由清单派生（与清单共用 id，kind=category），但历史数据里仍存在
形如 `{workspace_id}-tag-work` 且与清单同名的标签。为了让「分类成为标签的一部分」，
对每个尚未迁移的工作区执行一次：

1. 找到 name 与某个非智能清单相同的标签；
2. 把引用该标签的任务改成引用对应分类（remove 旧标签、add 分类 id）；
3. 删除该旧标签（写 `__deleted=true`）；
4. 给还没有任何分类关联的任务补上 `list_id` 对应的分类；
5. 写入 `label_migrations` 标记，重启幂等。

只追加 op（append-only），不改写历史；失败只记录日志、不阻止服务启动。
"""

from __future__ import annotations

import logging
from typing import Any

import aiosqlite

from app.core_domain.reducer import State
from app.db import ops as ops_repo
from app.features.seed.usecase import append_server_op
from app.infra.clock import now_ms

logger = logging.getLogger(__name__)


def _is_smart_list(list_id: str) -> bool:
    return list_id == "today" or list_id.endswith("-today")


async def _workspace_ids(conn: aiosqlite.Connection) -> list[str]:
    cursor = await conn.execute("SELECT DISTINCT workspace_id FROM op_log ORDER BY workspace_id")
    rows = await cursor.fetchall()
    await cursor.close()
    return [str(row[0]) for row in rows]


async def _migrated(conn: aiosqlite.Connection, workspace_id: str) -> bool:
    cursor = await conn.execute(
        "SELECT 1 FROM label_migrations WHERE workspace_id = ? LIMIT 1",
        (workspace_id,),
    )
    row = await cursor.fetchone()
    await cursor.close()
    return row is not None


def plan_migration(state: State, workspace_id: str) -> list[dict[str, Any]]:
    """根据当前状态算出需要追加的 op；纯函数，便于单测。"""
    lists: dict[str, str] = {}
    for list_id in state.entities("list"):
        if state.deleted("list", list_id):
            continue
        owner = state.text("list", list_id, "workspace_id") or workspace_id
        if owner != workspace_id:
            continue
        name = (state.text("list", list_id, "name") or "").strip()
        if not name or _is_smart_list(list_id):
            continue
        lists[list_id] = name

    list_by_name: dict[str, str] = {}
    for list_id, name in lists.items():
        list_by_name.setdefault(name, list_id)

    tasks: dict[str, dict[str, Any]] = {}
    for task_id in state.entities("task"):
        if state.deleted("task", task_id):
            continue
        list_id = state.text("task", task_id, "list_id") or ""
        if list_id and list_id not in lists:
            # 任务归属另一个工作区（或已删除的清单），不参与。
            continue
        tasks[task_id] = {
            "list_id": list_id,
            "categories": [
                tag_id
                for tag_id in state.elements("task", task_id, "__tag")
                if tag_id in lists
            ],
            "tags": [
                tag_id
                for tag_id in state.elements("task", task_id, "__tag")
                if tag_id not in lists
            ],
        }

    planned: list[dict[str, Any]] = []
    merged_tag_ids: set[str] = set()
    for tag_id in state.entities("tag"):
        if state.deleted("tag", tag_id):
            continue
        owner = state.text("tag", tag_id, "workspace_id") or workspace_id
        if owner != workspace_id:
            continue
        name = (state.text("tag", tag_id, "name") or "").strip()
        target_list = list_by_name.get(name)
        if target_list is None:
            continue

        merged_tag_ids.add(tag_id)
        for task_id, task in tasks.items():
            if tag_id not in task["tags"]:
                continue
            planned.append(
                {
                    "entity_type": "task",
                    "entity_id": task_id,
                    "operation": "remove",
                    "field": "__tag",
                    "value": tag_id,
                }
            )
            if target_list not in task["categories"]:
                planned.append(
                    {
                        "entity_type": "task",
                        "entity_id": task_id,
                        "operation": "add",
                        "field": "__tag",
                        "value": target_list,
                    }
                )
        planned.append(
            {
                "entity_type": "tag",
                "entity_id": tag_id,
                "operation": "set",
                "field": "__deleted",
                "value": True,
            }
        )

    for task_id, task in tasks.items():
        if task["categories"]:
            continue
        list_id = task["list_id"]
        if not list_id:
            continue
        planned.append(
            {
                "entity_type": "task",
                "entity_id": task_id,
                "operation": "add",
                "field": "__tag",
                "value": list_id,
            }
        )

    return planned


async def migrate_legacy_labels(services: Any) -> int:
    """对每个工作区跑一次合并迁移，返回迁移的工作区数量。"""
    async with services.read.acquire() as conn:
        workspace_ids = await _workspace_ids(conn)

    migrated = 0
    for workspace_id in workspace_ids:
        try:
            async with services.read.acquire() as conn:
                if await _migrated(conn, workspace_id):
                    continue
                ops = await ops_repo.load_ops(conn, workspace_id=workspace_id)
            state = State()
            state.apply_all(ops)
            planned = plan_migration(state, workspace_id)

            actor_id = _owner_of(state, workspace_id)
            stamp = now_ms()

            async def txn(
                conn: aiosqlite.Connection,
                planned: list[dict[str, Any]] = planned,
                workspace_id: str = workspace_id,
                actor_id: str = actor_id,
                stamp: int = stamp,
            ) -> int:
                for item in planned:
                    await append_server_op(
                        conn,
                        workspace_id=workspace_id,
                        entity_type=item["entity_type"],
                        entity_id=item["entity_id"],
                        operation=item["operation"],
                        field_name=item["field"],
                        value=item["value"],
                        actor_id=actor_id,
                        now_ms=stamp,
                        source="system",
                    )
                await conn.execute(
                    "INSERT OR REPLACE INTO label_migrations (workspace_id, migrated_at) "
                    "VALUES (?, ?)",
                    (workspace_id, stamp),
                )
                return len(planned)

            count = await services.writer.submit(txn)
            migrated += 1
            logger.info(
                "分类/标签合并迁移完成：workspace=%s，追加 %s 条 op", workspace_id, count
            )
        except Exception:  # noqa: BLE001 - 迁移失败不应阻止服务启动
            logger.exception("分类/标签合并迁移失败：workspace=%s", workspace_id)
    return migrated


def _owner_of(state: State, workspace_id: str) -> str:
    for entity_id in state.entities("membership"):
        workspace_part, _, user_id = entity_id.partition(":")
        if workspace_part != workspace_id or not user_id:
            continue
        if state.text("membership", entity_id, "__role") == "owner":
            return user_id
    return "system"
