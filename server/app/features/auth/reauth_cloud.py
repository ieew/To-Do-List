"""固定授权范围与日志上界的云端恢复。"""

import json

from app.core_domain.errors import AppError
from app.db import ops as repo
from app.features.auth import usecase as auth
from app.features.auth.reauth import _attempt, _credential, _from_token, _restricted, _success
from app.features.auth.reauth_support import digest, encode, permission_epoch, record_baseline


async def _cloud_state(conn, user_id):
    return {
        "scope": json.loads(encode(await permission_epoch(conn, user_id))),
        "workspaces": await auth.list_workspaces(conn, user_id),
        "server_seq": await repo.latest_seq(conn),
        "server_hlc": (await repo.server_hlc_snapshot(conn)).to_wire(),
        "frontier": 0,
        "complete": False,
    }


async def _check_scope(conn, attempt, snapshot):
    if json.loads(encode(await permission_epoch(conn, attempt["user_id"]))) != snapshot["scope"]:
        raise AppError("reauth_snapshot_stale")


async def _page(conn, services, attempt, state, after_seq, limit):
    snapshot = state["snapshot"]
    await _check_scope(conn, attempt, snapshot)
    if after_seq > snapshot["frontier"]:
        raise AppError("invalid_request")
    async with conn.execute(
        """SELECT o.* FROM op_log o
        JOIN memberships m ON m.workspace_id = o.workspace_id AND m.user_id = ? AND m.removed = 0
        JOIN workspaces w ON w.workspace_id = o.workspace_id AND w.deleted = 0
        WHERE o.seq > ? AND o.seq <= ? ORDER BY o.seq LIMIT ?""",
        (attempt["user_id"], after_seq, snapshot["server_seq"], limit + 1),
    ) as cursor:
        rows = await cursor.fetchall()
    page = rows[:limit]
    next_seq = page[-1]["seq"] if page else after_seq
    more = len(rows) > limit
    snapshot["frontier"] = max(next_seq, snapshot["frontier"])
    snapshot["complete"] = snapshot["complete"] or not more
    await conn.execute(
        "UPDATE reauth_attempts SET state_json = ? WHERE attempt_id = ?",
        (encode(state), attempt["attempt_id"]),
    )
    return {
        "snapshot_token": _restricted(services, attempt),
        "workspaces": snapshot["workspaces"],
        "server_seq": snapshot["server_seq"],
        "server_hlc": snapshot["server_hlc"],
        "ops": [repo.row_to_op(r).to_wire() for r in page],
        "next_after_seq": next_seq,
        "has_more": more,
    }


async def start(services, payload):
    row = await _credential(services, payload)

    async def txn(conn):
        attempt = await _attempt(conn, services, payload, row, "cloud", digest("cloud"), {})
        state = json.loads(attempt["state_json"])
        if "snapshot" not in state:
            state["snapshot"] = await _cloud_state(conn, row["user_id"])
        return await _page(conn, services, attempt, state, 0, payload.limit)

    return await services.writer.submit(txn)


async def page(services, payload):
    async def txn(conn):
        attempt, _ = await _from_token(conn, services, payload.snapshot_token, "cloud")
        return await _page(
            conn,
            services,
            attempt,
            json.loads(attempt["state_json"]),
            payload.after_seq,
            payload.limit,
        )

    return await services.writer.submit(txn)


async def activate(services, payload):
    async def txn(conn):
        attempt, row = await _from_token(conn, services, payload.snapshot_token, "cloud")
        state = json.loads(attempt["state_json"])
        snapshot = state["snapshot"]
        await _check_scope(conn, attempt, snapshot)
        if not snapshot["complete"]:
            raise AppError("reauth_snapshot_incomplete")
        await record_baseline(conn, row["user_id"], snapshot["server_seq"], snapshot["scope"])
        return await _success(conn, services, attempt, row, state, [], snapshot=snapshot)

    return await services.writer.submit(txn)
