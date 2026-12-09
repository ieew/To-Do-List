"""恢复请求使用的授权范围与已发出的拉取基线。"""

import hashlib
import json


def encode(value) -> str:
    return json.dumps(
        value, ensure_ascii=True, sort_keys=True, separators=(",", ":"), allow_nan=False
    )


def digest(value) -> str:
    return hashlib.sha256(encode(value).encode()).hexdigest()


async def one(conn, sql, args=()):
    async with conn.execute(sql, args) as cursor:
        return await cursor.fetchone()


async def permission_epoch(conn, user_id):
    # 包含角色与移除历史版本，降权后再提权也不可继续使用旧快照。
    async with conn.execute(
        """SELECT m.workspace_id, m.role,
          COALESCE((SELECT MAX(o.seq) FROM op_log o
            WHERE o.entity_type = 'membership'
              AND o.entity_id = m.workspace_id || ':' || m.user_id), 0),
          COALESCE((SELECT MAX(o.seq) FROM op_log o WHERE o.workspace_id = m.workspace_id
            AND o.entity_type = 'workspace' AND o.field = '__deleted'), 0)
          FROM memberships m JOIN workspaces w ON w.workspace_id = m.workspace_id
          WHERE m.user_id = ? AND m.removed = 0 AND w.deleted = 0 ORDER BY m.workspace_id""",
        (user_id,),
    ) as cursor:
        rows = await cursor.fetchall()
    return {r[0]: (r[1], digest(list(r))) for r in rows}


async def record_baseline(conn, user_id, seq, scope):
    await conn.execute(
        """INSERT INTO reauth_pull_baselines (user_id, seq, permission_epoch) VALUES (?, ?, ?)
        ON CONFLICT(user_id, seq) DO NOTHING""",
        (user_id, seq, encode(scope)),
    )
