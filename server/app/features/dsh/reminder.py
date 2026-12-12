"""服务端提醒：把待办任务上的 `remind_at` 变成一次推送。

**账号体系不另起一套**：提醒归属完全走待办自己的 `users` / `memberships`，
推送只是「这个账号有设备在线就送到」——没有 dsh 专用账号，也没有第二套登录。

规则（与客户端提醒口径对齐，见 docs/reminder-and-tag-model.md）：

- 任务的当前 `remind_at` 取 op_log 里该字段的 LWW 最新值；`__deleted=true` 或
  `status=done` 的任务不提醒。
- 生效时刻 = `remind_at - dsh_reminder_lead_s`；只在 `dsh_reminder_window_s`
  以内补发（服务停机久了不轰炸）。
- 同一条 `(workspace_id, task_id, remind_at)` 对同一个用户只推一次，记在
  `dsh_reminder_fires`；改了 `remind_at` 就是新记录，会再提醒。
- 收件人 = 该工作区未移除的成员（每人一条，按各自设备投递）。
"""

from __future__ import annotations

import hashlib
import json
import logging
import time
from collections import defaultdict
from dataclasses import dataclass
from datetime import UTC, datetime
from typing import Any

import aiosqlite

from app.features.dsh import metrics as dsh_metrics
from app.features.dsh import usecase
from app.features.dsh.port import ServicesPort as Services
from app.features.dsh.schemas import PushRequest
from app.infra.clock import now_ms as clock_now_ms

logger = logging.getLogger("todo.dsh")

_TASK_FIELDS = ("remind_at", "__deleted", "status", "title")


@dataclass(frozen=True, slots=True)
class Reminder:
    workspace_id: str
    task_id: str
    remind_at_ms: int
    remind_at_raw: str
    title: str


def parse_rfc3339(value: Any) -> int | None:
    """RFC 3339 → 毫秒；解析不了返回 None（脏值不提醒，也不报错）。"""
    if not isinstance(value, str) or not value.strip():
        return None
    text = value.strip()
    if text.endswith(("Z", "z")):
        text = text[:-1] + "+00:00"
    try:
        moment = datetime.fromisoformat(text)
    except ValueError:
        return None
    if moment.tzinfo is None:
        moment = moment.replace(tzinfo=UTC)
    return int(moment.timestamp() * 1000)


def hlc_key(physical_ms: int, counter: int, node_id: str, op_id: str) -> str:
    """HLC 全序的字符串编码（字典序 = 全序），与 op_log 的 LWW 规则完全一致。

    补零是为了让「位数不同」不影响字典序：13 位毫秒到 2286 年都不会溢出，
    6 位 counter 足以覆盖同一毫秒内的连续编辑。
    """
    return f"{int(physical_ms):013d}:{int(counter):06d}:{node_id}:{op_id}"


_INDEX_FIELDS = ("remind_at", "title", "status", "__deleted")


async def apply_op_index(conn: aiosqlite.Connection, op: Any) -> None:
    """把一条已接受的 task op 写进提醒索引（§4.1）。

    **逐字段独立比较**：每个字段带自己的 HLC，只改 title 的 op 不会覆盖 remind_at。

    这里的 `COALESCE(..., '')` 不能省：字段从未被写过时 HLC 是 NULL，而 SQL 里
    `x > NULL` 求值为 NULL（既不真也不假），`WHERE` 不成立 —— 首次写入会被静默吞掉，
    索引永远为空、提醒永不触发，而且不报任何错。
    """
    if op.entity_type != "task" or op.field not in _INDEX_FIELDS:
        return
    key = hlc_key(op.physical_ms, op.counter, op.node_id, op.op_id)
    ws, tid = str(op.workspace_id), str(op.entity_id)

    if op.field == "remind_at":
        raw = op.value if isinstance(op.value, str) and op.value.strip() else None
        ms = parse_rfc3339(raw)
        await conn.execute(
            """
            INSERT INTO dsh_remind_index (workspace_id, task_id, remind_at, remind_hlc, remind_ms)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(workspace_id, task_id) DO UPDATE SET
              remind_at  = excluded.remind_at,
              remind_hlc = excluded.remind_hlc,
              remind_ms  = excluded.remind_ms
            WHERE excluded.remind_hlc > COALESCE(dsh_remind_index.remind_hlc, '')
            """,
            (ws, tid, raw, key, ms),
        )
    elif op.field == "title":
        title = op.value if isinstance(op.value, str) else None
        await conn.execute(
            """
            INSERT INTO dsh_remind_index (workspace_id, task_id, title, title_hlc)
            VALUES (?, ?, ?, ?)
            ON CONFLICT(workspace_id, task_id) DO UPDATE SET
              title     = excluded.title,
              title_hlc = excluded.title_hlc
            WHERE excluded.title_hlc > COALESCE(dsh_remind_index.title_hlc, '')
            """,
            (ws, tid, title, key),
        )
    elif op.field == "status":
        status = op.value if isinstance(op.value, str) else None
        await conn.execute(
            """
            INSERT INTO dsh_remind_index (workspace_id, task_id, status, status_hlc)
            VALUES (?, ?, ?, ?)
            ON CONFLICT(workspace_id, task_id) DO UPDATE SET
              status     = excluded.status,
              status_hlc = excluded.status_hlc
            WHERE excluded.status_hlc > COALESCE(dsh_remind_index.status_hlc, '')
            """,
            (ws, tid, status, key),
        )
    else:  # __deleted
        # 软删除：只置标记，不删行——否则同一 task 之后被恢复时没有行可更新。
        deleted = 1 if op.value is True else 0
        await conn.execute(
            """
            INSERT INTO dsh_remind_index (workspace_id, task_id, deleted, deleted_hlc)
            VALUES (?, ?, ?, ?)
            ON CONFLICT(workspace_id, task_id) DO UPDATE SET
              deleted     = excluded.deleted,
              deleted_hlc = excluded.deleted_hlc
            WHERE excluded.deleted_hlc > COALESCE(dsh_remind_index.deleted_hlc, '')
            """,
            (ws, tid, deleted, key),
        )


async def backfill_index(services: Services) -> int:
    """首次启动时从 `op_log` 回填一次（索引非空就跳过，所以重启是幂等的）。

    只跑一次，之后索引靠 `apply_op_index` 增量维护，不再碰 `op_log`。
    分批写（每批 500 个 task）是为了不让一个长事务卡住写入——
    回填期间客户端仍然可以正常 push。
    """
    async with services.read.acquire() as conn:
        cursor = await conn.execute("SELECT COUNT(*) AS n FROM dsh_remind_index")
        existing = await cursor.fetchone()
        await cursor.close()
        if existing and int(existing["n"]) > 0:
            return 0
        cursor = await conn.execute(
            """
            WITH ranked AS (
              SELECT workspace_id, entity_id, field, value_json,
                     printf('%013d:%06d:%s:%s', physical_ms, counter, node_id, op_id) AS hlc,
                     ROW_NUMBER() OVER (
                       PARTITION BY workspace_id, entity_id, field
                       ORDER BY physical_ms DESC, counter DESC, node_id DESC, op_id DESC
                     ) AS rn
              FROM op_log
              WHERE entity_type = 'task' AND field IN ('remind_at', 'title', 'status', '__deleted')
            )
            SELECT workspace_id, entity_id, field, value_json, hlc FROM ranked WHERE rn = 1
            """
        )
        rows = await cursor.fetchall()
        await cursor.close()

    if not rows:
        return 0

    import json

    tasks: dict[tuple[str, str], dict[str, Any]] = {}
    for row in rows:
        key = (str(row["workspace_id"]), str(row["entity_id"]))
        item = tasks.setdefault(
            key,
            {
                "workspace_id": key[0],
                "task_id": key[1],
                "remind_at": None,
                "remind_hlc": None,
                "remind_ms": None,
                "title": None,
                "title_hlc": None,
                "status": None,
                "status_hlc": None,
                "deleted": 0,
                "deleted_hlc": None,
            },
        )
        field = str(row["field"])
        try:
            value = json.loads(row["value_json"])
        except (TypeError, ValueError):
            continue
        if field == "remind_at":
            item["remind_at"] = value if isinstance(value, str) and value.strip() else None
            item["remind_ms"] = parse_rfc3339(item["remind_at"])
            item["remind_hlc"] = row["hlc"]
        elif field == "title":
            item["title"] = value if isinstance(value, str) else None
            item["title_hlc"] = row["hlc"]
        elif field == "status":
            item["status"] = value if isinstance(value, str) else None
            item["status_hlc"] = row["hlc"]
        elif field == "__deleted":
            item["deleted"] = 1 if value is True else 0
            item["deleted_hlc"] = row["hlc"]

    items = list(tasks.values())

    async def txn(conn: aiosqlite.Connection) -> int:
        for start in range(0, len(items), 500):
            chunk = items[start : start + 500]
            await conn.executemany(
                """
                INSERT OR REPLACE INTO dsh_remind_index
                  (workspace_id, task_id, remind_at, remind_hlc, remind_ms,
                   title, title_hlc, status, status_hlc, deleted, deleted_hlc)
                VALUES (:workspace_id, :task_id, :remind_at, :remind_hlc, :remind_ms,
                        :title, :title_hlc, :status, :status_hlc, :deleted, :deleted_hlc)
                """,
                chunk,
            )
        return len(items)

    count = await services.writer.submit(txn)
    logger.info("提醒索引回填完成：%s 个 task", count)
    return int(count)


async def workspace_members(
    conn: aiosqlite.Connection, workspace_ids: list[str]
) -> dict[str, list[str]]:
    if not workspace_ids:
        return {}
    placeholders = ",".join("?" for _ in workspace_ids)
    cursor = await conn.execute(
        f"""
        SELECT workspace_id, user_id FROM memberships
        WHERE workspace_id IN ({placeholders}) AND removed = 0
        """,  # noqa: S608 - placeholders 由列表长度决定
        tuple(workspace_ids),
    )
    rows = await cursor.fetchall()
    await cursor.close()
    out: dict[str, list[str]] = defaultdict(list)
    for row in rows:
        out[str(row["workspace_id"])].append(str(row["user_id"]))
    return out


async def _load_branch_state(
    conn: aiosqlite.Connection, workspace_ids: list[str]
) -> tuple[dict[tuple[str, str], str | None], dict[tuple[str, str], bool], set[tuple[str, str]]]:
    """加载若干工作区任务的最新父引用与分支开关，用于判断有效启用状态。

    只取增量索引需要的最新单元格：与投影使用同一套字段级 LWW 全序。
    """
    if not workspace_ids:
        return {}, {}, set()
    placeholders = ",".join("?" for _ in workspace_ids)
    cursor = await conn.execute(
        f"""
        SELECT workspace_id, entity_id, field, value_json FROM (
          SELECT workspace_id, entity_id, field, value_json,
                 ROW_NUMBER() OVER (
                   PARTITION BY workspace_id, entity_id, field
                   ORDER BY physical_ms DESC, counter DESC, node_id DESC, op_id DESC
                 ) AS rn
          FROM op_log
          WHERE workspace_id IN ({placeholders}) AND entity_type = 'task'
            AND field IN ('parent_task_id', 'branch_enabled', '__deleted')
        ) WHERE rn = 1
        """,  # noqa: S608 - 占位符由常量拼接产生，值仍走参数绑定
        workspace_ids,
    )
    rows = await cursor.fetchall()
    cursor = await conn.execute(
        f"""
        SELECT DISTINCT workspace_id, entity_id FROM op_log
        WHERE workspace_id IN ({placeholders}) AND entity_type = 'task'
        """,  # noqa: S608 - 同上，占位符是常量
        workspace_ids,
    )
    known_rows = await cursor.fetchall()
    await cursor.close()

    parent_of: dict[tuple[str, str], str | None] = {}
    enabled_of: dict[tuple[str, str], bool] = {}
    alive: set[tuple[str, str]] = set()
    deleted: set[tuple[str, str]] = set()
    for row in rows:
        key = (str(row["workspace_id"]), str(row["entity_id"]))
        try:
            value = json.loads(row["value_json"])
        except (TypeError, ValueError):
            continue
        if row["field"] == "parent_task_id":
            parent_of[key] = value if isinstance(value, str) and value else None
        elif row["field"] == "branch_enabled":
            enabled_of[key] = value is True
        elif row["field"] == "__deleted" and value is True:
            deleted.add(key)
    # 所有出现过的任务都算存活；只有显式墓碑过的才剔除。
    for row in known_rows:
        alive.add((str(row["workspace_id"]), str(row["entity_id"])))
    alive -= deleted
    return parent_of, enabled_of, alive


def _effectively_enabled(
    key: tuple[str, str],
    parent_of: dict[tuple[str, str], str | None],
    enabled_of: dict[tuple[str, str], bool],
    alive: set[tuple[str, str]],
) -> bool:
    """沿父链上溯：任一祖先（含自身）分支关闭、或父链断开，则该任务不参与提醒。"""
    seen: set[tuple[str, str]] = set()
    current: tuple[str, str] | None = key
    while current is not None:
        if current in seen:
            return True  # 并发边成环：投影会拆环，这里保守视为可用
        seen.add(current)
        if current not in alive:
            return False
        if not enabled_of.get(current, True):
            return False
        parent_id = parent_of.get(current)
        if parent_id is None:
            return True
        current = (current[0], parent_id)
    return True


async def due_reminders(services: Services, *, now: int) -> list[Reminder]:
    settings = services.settings
    lead_ms = max(0, settings.dsh_reminder_lead_s) * 1000
    window_ms = max(0, settings.dsh_reminder_window_s) * 1000

    # §4.1：不再对 op_log 做全表 ROW_NUMBER()，直接查增量维护的小表。
    # lead 在查询时减（不预存），所以改配置不需要重建索引。
    async with services.read.acquire() as conn:
        cursor = await conn.execute(
            """
            SELECT workspace_id, task_id, remind_at, remind_ms, title
            FROM dsh_remind_index
            WHERE deleted = 0
              AND (status IS NULL OR status <> 'done')
              AND remind_ms IS NOT NULL
              AND remind_ms - :lead <= :now
              AND (:window <= 0 OR remind_ms - :lead > :now - :window)
            """,
            {"lead": lead_ms, "now": now, "window": window_ms},
        )
        rows = await cursor.fetchall()
        workspace_ids = sorted({str(row["workspace_id"]) for row in rows})
        parent_of, enabled_of, alive = await _load_branch_state(conn, workspace_ids)
        await cursor.close()

    due: list[Reminder] = []
    for row in rows:
        key = (str(row["workspace_id"]), str(row["task_id"]))
        # 关闭分支期间不提醒；恢复后按现有补发窗口与去重账本处理。
        if not _effectively_enabled(key, parent_of, enabled_of, alive):
            continue
        due.append(
            Reminder(
                workspace_id=str(row["workspace_id"]),
                task_id=str(row["task_id"]),
                remind_at_ms=int(row["remind_ms"]),
                remind_at_raw=str(row["remind_at"] or ""),
                title=str(row["title"]) if row["title"] else "未命名任务",
            )
        )
    return due


def reminder_msg_id(reminder: Reminder) -> str:
    digest = hashlib.sha256(
        f"{reminder.workspace_id}|{reminder.task_id}|{reminder.remind_at_ms}".encode()
    ).hexdigest()[:24]
    return f"remind-{digest}"


async def _mark_fired(services: Services, reminder: Reminder, user_id: str, now: int) -> bool:
    """记一条触发记录；已经记过返回 False。"""

    async def txn(conn: aiosqlite.Connection) -> bool:
        cursor = await conn.execute(
            """
            INSERT OR IGNORE INTO dsh_reminder_fires
                (workspace_id, task_id, remind_at, user_id, fired_at)
            VALUES (?, ?, ?, ?, ?)
            """,
            (
                reminder.workspace_id,
                reminder.task_id,
                reminder.remind_at_ms,
                user_id,
                now,
            ),
        )
        inserted = cursor.rowcount
        await cursor.close()
        return bool(inserted)

    return bool(await services.writer.submit(txn))


async def _still_deliverable(services: Services, reminder: Reminder) -> bool:
    """投递前再确认：任务仍存活、未完成、提醒时间未变、且有效启用。

    完成候选查询与真正推送之间可能刚好关闭分支或改期，这里用最新状态兜底。
    """
    async with services.read.acquire() as conn:
        cursor = await conn.execute(
            """
            SELECT deleted, status, remind_ms, remind_at
            FROM dsh_remind_index WHERE workspace_id = ? AND task_id = ?
            """,
            (reminder.workspace_id, reminder.task_id),
        )
        row = await cursor.fetchone()
        if row is None:
            await cursor.close()
            return False
        deleted = int(row["deleted"]) != 0
        status = row["status"]
        remind_ms = row["remind_ms"]
        await cursor.close()
        if deleted or status == "done":
            return False
        if remind_ms is None or int(remind_ms) != reminder.remind_at_ms:
            return False
        parent_of, enabled_of, alive = await _load_branch_state(conn, [reminder.workspace_id])
    return _effectively_enabled(
        (reminder.workspace_id, reminder.task_id), parent_of, enabled_of, alive
    )


async def sweep(services: Services, *, now: int | None = None) -> int:
    """扫一遍到点提醒，返回本次新推送的条数（按用户计）。"""
    settings = services.settings
    if not settings.dsh_reminders_enabled:
        return 0
    at = now if now is not None else clock_now_ms()
    started = time.perf_counter()
    due = await due_reminders(services, now=at)
    if not due:
        dsh_metrics.METRICS.note_sweep(fired=0, elapsed_ms=(time.perf_counter() - started) * 1000)
        return 0

    async with services.read.acquire() as conn:
        members = await workspace_members(conn, sorted({r.workspace_id for r in due}))

    fired = 0
    for reminder in due:
        if not await _still_deliverable(services, reminder):
            continue
        for user_id in members.get(reminder.workspace_id, []):
            payload = PushRequest(
                kind="notify",
                level=settings.dsh_reminder_level,
                msg_id=reminder_msg_id(reminder),
                payload={
                    "title": reminder.title,
                    "body": "任务到期提醒",
                    "type": "reminder",
                    "task_id": reminder.task_id,
                    "workspace_id": reminder.workspace_id,
                    "remind_at": reminder.remind_at_raw,
                },
            )
            try:
                await usecase.push(
                    services,
                    user_id=user_id,
                    payload=payload,
                    skip_rate_limit=True,
                    source_kind="reminder",
                )
            except Exception:  # noqa: BLE001 - 单条失败不影响其它提醒
                logger.warning(
                    "提醒推送失败 task=%s user=%s", reminder.task_id, user_id, exc_info=True
                )
                continue
            if await _mark_fired(services, reminder, user_id, at):
                fired += 1
    dsh_metrics.METRICS.note_sweep(fired=fired, elapsed_ms=(time.perf_counter() - started) * 1000)
    return fired
