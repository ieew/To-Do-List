"""工作区投影读接口：服务端重放 op_log 后直接返回该用户可见的投影。

客户端（Web 面板）在线模式使用：每次刷新都拿一份完整投影，不做增量合并。
已完成任务默认只返回最近 `completed_limit` 个，其余按 offset 分页取。
"""

from __future__ import annotations

from typing import Any

from app.core_domain.projection import build_projection
from app.core_domain.errors import AppError
from app.db import ops as ops_repo
from app.features.auth.port import ServicesPort as Services
from app.features.projections.schemas import (
    DEFAULT_COMPLETED_LIMIT,
    MAX_COMPLETED_LIMIT,
)


async def get_projection(
    services: Services,
    user_id: str,
    workspace_id: str,
    *,
    completed_limit: int = DEFAULT_COMPLETED_LIMIT,
    completed_offset: int = 0,
) -> dict[str, Any]:
    if not 1 <= completed_limit <= MAX_COMPLETED_LIMIT:
        raise AppError("invalid_request", message="completed_limit 超出范围")
    if completed_offset < 0:
        raise AppError("invalid_request", message="completed_offset 不能为负")

    async with services.read.acquire() as conn:
        cursor = await conn.execute(
            "SELECT role FROM memberships WHERE workspace_id = ? AND user_id = ? AND removed = 0",
            (workspace_id, user_id),
        )
        role_row = await cursor.fetchone()
        await cursor.close()
        # 不区分“工作区不存在”与“不是成员”，避免泄漏其他工作区是否存在。
        if role_row is None:
            raise AppError("workspace_not_found")
        role = str(role_row["role"])

        cursor = await conn.execute(
            "SELECT name FROM workspaces WHERE workspace_id = ? AND deleted = 0",
            (workspace_id,),
        )
        name_row = await cursor.fetchone()
        await cursor.close()
        if name_row is None:
            raise AppError("workspace_not_found")
        name = str(name_row["name"] or "未命名空间")

        ops = await ops_repo.load_ops(conn, workspace_id=workspace_id)
        server_seq = await ops_repo.latest_seq(conn)

    projection = build_projection(ops, workspace_id, user_id)
    tasks = projection["tasks"]
    active = [task for task in tasks if task["status"] != "done"]
    completed = [task for task in tasks if task["status"] == "done"]
    completed.sort(key=lambda task: (task["completed_at"] or "", task["id"]), reverse=True)
    page = completed[completed_offset : completed_offset + completed_limit]

    return {
        "workspace_id": workspace_id,
        "name": name,
        "role": role,
        "lists": projection["lists"],
        "tags": projection["tags"],
        "members": projection["members"],
        "tasks": [*active, *page],
        "completed_total": len(completed),
        "completed_limit": completed_limit,
        "completed_offset": completed_offset,
        "server_seq": server_seq,
    }
