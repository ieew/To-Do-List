"""工作区能力协商：告诉客户端这个工作区现在支持什么。

客户端连接旧服务端或旧客户端连接新服务端时，都要能安全降级为普通待办，
因此能力清单是**服务端权威**的只读结果，客户端不得自行假设。

写入拦截默认关闭：只有工作区显式开启严格模式（`workspace_feature.strict`）时，
服务端才会按客户端声明的协议版本拒绝写入。
"""

from __future__ import annotations

import aiosqlite

from app.core_domain.errors import AppError
from app.features.workspace_capability.port import ServicesPort as Services
from app.features.workspace_member.usecase import require_role
from app.infra.clock import now_ms

# 当前实现已提供的增强能力；工作区表里没有记录时按这里的默认值。
DEFAULT_FEATURES = {
    "task_tree": True,
    "task_template": True,
    "recurrence_plan": True,
    "recurrence_device_execution": True,
    "tree_deletion_modes": True,
}

MIN_CLIENT_PROTOCOL = "1.1"
SERVER_PROTOCOL = "1.1"
LEGACY_PROTOCOL = "1.0"


def _parse_version(raw: str | None) -> tuple[int, int]:
    if not raw:
        return (1, 0)
    parts = raw.strip().split(".")
    try:
        major = int(parts[0])
        minor = int(parts[1]) if len(parts) > 1 else 0
    except (ValueError, IndexError):
        return (1, 0)
    return (major, minor)


async def _feature_rows(conn: aiosqlite.Connection, workspace_id: str) -> dict[str, dict]:
    cursor = await conn.execute(
        "SELECT feature_key, enabled, strict FROM workspace_feature WHERE workspace_id = ?",
        (workspace_id,),
    )
    rows = {str(row["feature_key"]): dict(row) for row in await cursor.fetchall()}
    await cursor.close()
    return rows


async def capabilities(services: Services, user_id: str, *, workspace_id: str) -> dict:
    """返回工作区能力；调用者必须是该工作区成员。"""
    async with services.read.acquire() as conn:
        await require_role(conn, workspace_id, user_id, None)
        rows = await _feature_rows(conn, workspace_id)

    features = dict(DEFAULT_FEATURES)
    strict = False
    for key, row in rows.items():
        features[key] = bool(row["enabled"])
        strict = strict or bool(row["strict"])
    return {
        "workspace_id": workspace_id,
        "protocol": SERVER_PROTOCOL,
        "min_client_protocol": MIN_CLIENT_PROTOCOL if strict else LEGACY_PROTOCOL,
        "features": features,
        "enforces_client_protocol": strict,
    }


async def set_feature(
    services: Services,
    user_id: str,
    *,
    workspace_id: str,
    feature_key: str,
    enabled: bool,
    strict: bool,
) -> dict:
    """调整工作区功能开关与严格模式；仅 owner。"""
    at_ms = now_ms()

    async def txn(conn: aiosqlite.Connection) -> dict:
        await require_role(conn, workspace_id, user_id, {"owner"})
        await conn.execute(
            """
            INSERT INTO workspace_feature (workspace_id, feature_key, enabled, strict, updated_at)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(workspace_id, feature_key) DO UPDATE SET
              enabled = excluded.enabled,
              strict = excluded.strict,
              updated_at = excluded.updated_at
            """,
            (workspace_id, feature_key, int(enabled), int(strict), at_ms),
        )
        return {"workspace_id": workspace_id, "feature_key": feature_key}

    return await services.writer.submit(txn)


async def enforce_client_protocol(
    services: Services, workspace_id: str, protocol_version: str | None
) -> None:
    """严格模式下拒绝旧客户端写入；默认（非严格）直接放行。"""
    async with services.read.acquire() as conn:
        cursor = await conn.execute(
            "SELECT 1 FROM workspace_feature WHERE workspace_id = ? AND strict = 1 LIMIT 1",
            (workspace_id,),
        )
        row = await cursor.fetchone()
        await cursor.close()
    if row is None:
        return
    if _parse_version(protocol_version) < _parse_version(MIN_CLIENT_PROTOCOL):
        raise AppError("client_upgrade_required")
