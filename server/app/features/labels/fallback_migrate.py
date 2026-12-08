"""兜底分类迁移：让「失去全部分类」的老任务不再从投影里消失。

背景：旧版 `delete_list` 只给清单写墓碑、不迁移任务。投影规则是
「`category_ids` 为空且 `list_id` 不可用 → 丢弃任务」，于是那批任务在服务端
快照里凭空消失。新版删除分类会把任务转入兜底清单 `<workspace>-all`，
但历史上已经产生的孤儿任务需要在升级时补一次迁移。

约定与 `features/labels/migrate.py` 一致：
- 纯函数 `plan_migration` 负责算 op，便于单测；
- 每个工作区只跑一次，标记写进 `fallback_migrations`；
- 失败只记日志，不拖垮服务启动。
"""

from __future__ import annotations

import logging
from typing import Any

import aiosqlite

from app.core_domain.projection import FALLBACK_LIST_COLOR, FALLBACK_LIST_NAME, all_list_id
from app.core_domain.reducer import State
from app.db import ops as ops_repo
from app.features.seed.usecase import append_server_op
from app.infra.clock import now_iso, now_ms

logger = logging.getLogger(__name__)


async def _workspace_ids(conn: aiosqlite.Connection) -> list[str]:
    cursor = await conn.execute("SELECT DISTINCT workspace_id FROM op_log ORDER BY workspace_id")
    rows = await cursor.fetchall()
    await cursor.close()
    return [str(row[0]) for row in rows]


async def _migrated(conn: aiosqlite.Connection, workspace_id: str) -> bool:
    cursor = await conn.execute(
        "SELECT 1 FROM fallback_migrations WHERE workspace_id = ? LIMIT 1",
        (workspace_id,),
    )
    row = await cursor.fetchone()
    await cursor.close()
    return row is not None


def plan_migration(state: State, workspace_id: str) -> list[dict[str, Any]]:
    """算出需要追加的 op。

    只处理两类任务：
    1. 任务的 `list_id` 指向已删除/不存在的清单，且没有任何有效分类关联（孤儿任务）；
    2. `list_id` 本身有效但已被删除（墓碑清单）——同样落进第 1 类。

    已有有效分类关联的任务不动：投影还能正常读到它，没有迁移必要。
    """
    live_lists: dict[str, str] = {}
    for list_id in state.entities("list"):
        if state.deleted("list", list_id):
            continue
        owner = state.text("list", list_id, "workspace_id") or workspace_id
        if owner != workspace_id:
            continue
        live_lists[list_id] = owner

    fallback_id = all_list_id(workspace_id)
    has_fallback = fallback_id in live_lists
    orphans: list[str] = []
    for task_id in state.entities("task"):
        if state.deleted("task", task_id):
            continue
        list_id = state.text("task", task_id, "list_id") or ""
        # 任务可能属于别的工作区；用清单归属判断，而不是只看 list_id 是否在表里。
        if list_id and list_id in live_lists:
            continue
        if list_id and state.text("list", list_id, "workspace_id") not in (None, workspace_id):
            continue
        # 还有任何有效分类关联就不算孤儿。
        has_category = any(
            tag_id in live_lists for tag_id in state.elements("task", task_id, "__tag")
        )
        if has_category:
            continue
        orphans.append(task_id)

    if not orphans:
        return []

    planned: list[dict[str, Any]] = []
    if not has_fallback:
        created_at = now_iso()
        order = float(len(live_lists))
        for field, value in (
            ("__created", created_at),
            ("workspace_id", workspace_id),
            ("name", FALLBACK_LIST_NAME),
            ("color", FALLBACK_LIST_COLOR),
            ("order", order),
        ):
            planned.append(
                {
                    "entity_type": "list",
                    "entity_id": fallback_id,
                    "operation": "set",
                    "field": field,
                    "value": value,
                }
            )

    for task_id in orphans:
        planned.append(
            {
                "entity_type": "task",
                "entity_id": task_id,
                "operation": "set",
                "field": "list_id",
                "value": fallback_id,
            }
        )
    return planned


def _owner_of(state: State, workspace_id: str) -> str:
    for entity_id in state.entities("membership"):
        workspace_part, _, user_id = entity_id.partition(":")
        if workspace_part != workspace_id or not user_id:
            continue
        if state.text("membership", entity_id, "__role") == "owner":
            return user_id
    return "system"


async def migrate_fallback_categories(services: Any) -> int:
    """对每个工作区跑一次兜底迁移，返回迁移的工作区数量。"""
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
                    "INSERT OR REPLACE INTO fallback_migrations (workspace_id, migrated_at) "
                    "VALUES (?, ?)",
                    (workspace_id, stamp),
                )
                return len(planned)

            count = await services.writer.submit(txn)
            migrated += 1
            logger.info("兜底分类迁移完成：workspace=%s，追加 %s 条 op", workspace_id, count)
        except Exception:  # noqa: BLE001 - 迁移失败不应阻止服务启动
            logger.exception("兜底分类迁移失败：workspace=%s", workspace_id)
    return migrated
