"""重演计划：定义、控制记录、轮次提交与定时调度。

分工约定（实施手册 4.1）：

- 计划定义 `recurrence_plan` 走普通同步 op，多端可合并；
- 执行权、额度与调度水位只在服务端 `recurrence_control` 表里由 Writer 串行推进，
  客户端不能用普通 LWW 写入夺得执行权；
- 轮次 `recurrence_run` 与 `recurrence_run_key` 由执行方在提交事务内写入，
  唯一键跨执行版本保留，重复提交返回同一棵树。
"""

from __future__ import annotations

import asyncio
import hashlib
import logging
from datetime import UTC, datetime
from typing import Any, Literal

import aiosqlite

from app.core_domain.cron import CronError, load_timezone, next_after, parse_cron
from app.core_domain.errors import AppError
from app.core_domain.projection import project_state
from app.core_domain.reducer import State
from app.db import ops as ops_repo
from app.features.recurrence.port import ServicesPort as Services
from app.features.seed.usecase import append_server_op
from app.features.task_template.usecase import instantiate_tx, validate_definition
from app.features.workspace_member.usecase import require_role
from app.infra.clock import now_ms
from app.infra.security import decode_device_proof

logger = logging.getLogger("todo.recurrence")

_EDIT_ROLES = {"owner", "editor"}
_READ_ROLES: set[str] | None = None
MAX_RUNS_PER_TICK = 50

PlanSource = Literal["template", "snapshot", "inline"]
PlanTrigger = Literal["manual", "cron"]
ExecutorKind = Literal["server", "device"]

STATUS_ACTIVE = "active"
STATUS_PAUSE_REQUESTED = "pause_requested"
STATUS_PAUSED = "paused"
STATUS_EXHAUSTED = "exhausted"
STATUS_BLOCKED = "blocked"
STATUS_TRANSFERRING = "transferring"


def _rfc3339(ms: int) -> str:
    return datetime.fromtimestamp(ms / 1000).astimezone().isoformat(timespec="seconds")


def _parse_rfc3339(value: str | None) -> int | None:
    if not value:
        return None
    try:
        parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        return None
    return int(parsed.timestamp() * 1000)


def _run_id(plan_id: str, trigger_key: str) -> str:
    digest = hashlib.sha256(f"{plan_id}:{trigger_key}".encode()).hexdigest()
    return f"run{digest[:21]}"


def _plan_id(command_id: str) -> str:
    digest = hashlib.sha256(f"{command_id}:plan".encode()).hexdigest()
    return f"plan{digest[:20]}"


def _next_due(plan: dict[str, Any], after_ms: int) -> int | None:
    """按计划的 Cron 与恢复点求下一次触发；手动计划没有定时点。"""
    if plan.get("trigger") != "cron":
        return None
    expression = plan.get("cron")
    timezone_name = plan.get("timezone")
    if not expression or not timezone_name:
        return None
    try:
        spec = parse_cron(expression)
        timezone = load_timezone(timezone_name)
    except CronError:
        return None
    result = next_after(spec, timezone, datetime.fromtimestamp(after_ms / 1000, tz=UTC))
    return None if result is None else int(result.timestamp() * 1000)


async def preview_schedule(
    services: Services,
    user_id: str,
    *,
    workspace_id: str,
    cron: str,
    timezone: str,
    until_at: str | None,
    count_limit: int | None,
) -> dict[str, Any]:
    """预览未来的定时点。只读取权限，不创建计划或领取执行权。"""
    async with services.read.acquire() as conn:
        await require_role(conn, workspace_id, user_id, _READ_ROLES)
    try:
        spec = parse_cron(cron)
        zone = load_timezone(timezone)
    except CronError as error:
        raise AppError("invalid_cron", message=str(error)) from error

    limit = 5 if count_limit is None else min(5, count_limit)
    until = None
    if until_at is not None:
        try:
            until = datetime.fromisoformat(until_at.replace("Z", "+00:00"))
        except ValueError as error:
            raise AppError("invalid_request", message="截止时间格式不正确") from error
        if until.tzinfo is None:
            raise AppError("invalid_request", message="截止时间必须带时区")

    cursor = datetime.fromtimestamp(now_ms() / 1000, tz=UTC)
    occurrences: list[str] = []
    for _ in range(limit):
        next_time = next_after(spec, zone, cursor)
        if next_time is None or (until is not None and next_time >= until):
            break
        occurrences.append(next_time.astimezone(zone).isoformat(timespec="minutes"))
        cursor = next_time
    return {"timezone": timezone, "occurrences": occurrences}


def _plan_from_state(state: State, plan_id: str) -> dict[str, Any] | None:
    if state.deleted("recurrence_plan", plan_id):
        return None
    if state.text("recurrence_plan", plan_id, "__created") is None:
        return None

    def text(field: str) -> str | None:
        return state.text("recurrence_plan", plan_id, field)

    return {
        "plan_id": plan_id,
        "workspace_id": text("workspace_id"),
        "name": text("name") or "未命名计划",
        "source_kind": text("source_kind") or "inline",
        "source_id": text("source_id"),
        "list_id": text("list_id") or "",
        "mount_task_id": text("mount_task_id"),
        "trigger": text("trigger") or "manual",
        "cron": text("cron"),
        "timezone": text("timezone"),
        "count_limit": state.number("recurrence_plan", plan_id, "count_limit", -1.0),
        "until_at": text("until_at"),
        "skip_if_running": state.flag("recurrence_plan", plan_id, "skip_if_running"),
        "definition": state.raw("recurrence_plan", plan_id, "definition"),
        "executor_kind": text("executor_kind") or "server",
        "executor_id": text("executor_id"),
        "revision": int(state.number("recurrence_plan", plan_id, "revision", 1.0)),
    }


def _definition_for(plan: dict[str, Any], state: State, *, reference_ms: int) -> dict[str, Any]:
    """解析本轮使用的模板定义；模板来源取「该轮所读的模板修订」。"""
    kind = plan["source_kind"]
    if kind == "template":
        source_id = plan["source_id"]
        if not source_id:
            raise AppError("plan_source_missing", message="计划没有绑定模板")
        if state.deleted("task_template", source_id):
            raise AppError("plan_source_missing", message="模板已删除")
        definition = state.raw("task_template", source_id, "definition")
        if definition is None:
            raise AppError("plan_source_missing", message="模板不存在")
        return definition
    definition = plan["definition"]
    if not isinstance(definition, dict):
        raise AppError("plan_source_missing", message="计划缺少可用的任务定义")
    return definition


def _mount_available(state: State, workspace_id: str, mount_task_id: str | None) -> bool:
    if not mount_task_id:
        return True
    projection = project_state(state, workspace_id, "")
    for task in projection["tasks"]:
        if task["id"] == mount_task_id:
            return bool(task["effective_enabled"])
    return False


async def _notify_members(services: Services, workspace_id: str) -> None:
    """提交后按有权访问的成员逐个发送同步信号；失败不影响提交结果。"""
    runtime = getattr(services, "dsh", None)
    if runtime is None:
        return
    async with services.read.acquire() as conn:
        cursor = await conn.execute(
            "SELECT user_id FROM memberships WHERE workspace_id = ? AND removed = 0",
            (workspace_id,),
        )
        rows = await cursor.fetchall()
        await cursor.close()
    for row in rows:
        try:
            await runtime.publish_sync(user_id=str(row["user_id"]), workspaces=[workspace_id])
        except Exception:  # noqa: BLE001 - 通知是旁路
            logger.warning("重演提交广播失败 ws=%s", workspace_id, exc_info=True)


async def _load_control(conn: aiosqlite.Connection, plan_id: str) -> dict[str, Any] | None:
    cursor = await conn.execute("SELECT * FROM recurrence_control WHERE plan_id = ?", (plan_id,))
    row = await cursor.fetchone()
    await cursor.close()
    return None if row is None else dict(row)


async def _upsert_control(
    conn: aiosqlite.Connection,
    *,
    plan_id: str,
    workspace_id: str,
    at_ms: int,
    **fields: Any,
) -> None:
    existing = await _load_control(conn, plan_id)
    if existing is None:
        await conn.execute(
            """
            INSERT INTO recurrence_control
              (plan_id, workspace_id, status, executor_kind, executor_id,
               executor_epoch, config_revision, next_due_ms, count_used, updated_at_ms,
               pending_executor_kind, pending_executor_id)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                plan_id,
                workspace_id,
                fields.get("status", STATUS_ACTIVE),
                fields.get("executor_kind", "server"),
                fields.get("executor_id"),
                fields.get("executor_epoch", 1),
                fields.get("config_revision", 1),
                fields.get("next_due_ms"),
                fields.get("count_used", 0),
                at_ms,
                fields.get("pending_executor_kind"),
                fields.get("pending_executor_id"),
            ),
        )
        return
    allowed = {
        "status",
        "status_reason",
        "executor_kind",
        "executor_id",
        "executor_epoch",
        "config_revision",
        "paused_at_ms",
        "resumed_at_ms",
        "next_due_ms",
        "count_used",
        "pending_executor_kind",
        "pending_executor_id",
    }
    updates = {key: value for key, value in fields.items() if key in allowed}
    updates["updated_at_ms"] = at_ms
    assignments = ", ".join(f"{key} = ?" for key in updates)
    await conn.execute(
        f"UPDATE recurrence_control SET {assignments} WHERE plan_id = ?",  # noqa: S608 - 键来自白名单
        [*updates.values(), plan_id],
    )


async def _emit_control_op(
    conn: aiosqlite.Connection, *, plan_id: str, workspace_id: str, at_ms: int
) -> None:
    """把控制记录快照写进同步日志，让其他设备 pull 时就能看到状态与额度。"""
    control = await _load_control(conn, plan_id)
    if control is None:
        return
    fields: dict[str, Any] = {
        "workspace_id": workspace_id,
        "status": control["status"],
        "status_reason": control.get("status_reason"),
        "executor_kind": control["executor_kind"],
        "executor_id": control.get("executor_id"),
        "executor_epoch": float(control["executor_epoch"]),
        "config_revision": float(control["config_revision"]),
        "next_due_ms": None if control["next_due_ms"] is None else float(control["next_due_ms"]),
        "count_used": float(control["count_used"]),
        "pending_executor_kind": control.get("pending_executor_kind"),
        "pending_executor_id": control.get("pending_executor_id"),
    }
    for field_name, value in fields.items():
        await append_server_op(
            conn,
            workspace_id=workspace_id,
            entity_type="recurrence_control",
            entity_id=plan_id,
            operation="set",
            field_name=field_name,
            value=value,
            actor_id="srv",
            now_ms=at_ms,
            source="system",
        )


def _validate_schedule(trigger: str, cron: str | None, timezone: str | None) -> None:
    if trigger not in ("manual", "cron"):
        raise AppError("invalid_request", message="触发方式必须是 manual 或 cron")
    if trigger != "cron":
        return
    if not cron or not timezone:
        raise AppError("invalid_cron", message="定时计划必须同时提供 Cron 与时区")
    try:
        parse_cron(cron)
        load_timezone(timezone)
    except CronError as error:
        raise AppError("invalid_cron", message=str(error)) from error


def _snapshot_definition(
    state: State, workspace_id: str, source_task_id: str, *, reference_ms: int
) -> dict[str, Any]:
    """从一条已创建任务及其分支抓取配置快照。"""
    projection = project_state(state, workspace_id, "")
    tasks = {task["id"]: task for task in projection["tasks"]}
    root = tasks.get(source_task_id)
    if root is None:
        raise AppError("task_not_found")

    # 只保留以该任务为根的子树；清单步骤随父任务一起进快照。
    children: dict[str, list[str]] = {}
    for task in tasks.values():
        if task["parent_id"] is not None:
            children.setdefault(task["parent_id"], []).append(task["id"])
    scope: list[str] = []
    stack = [source_task_id]
    while stack:
        current = stack.pop()
        scope.append(current)
        stack.extend(sorted(children.get(current, [])))

    nodes: list[dict[str, Any]] = []
    for task_id in scope:
        task = tasks[task_id]
        node_id = f"n{len(nodes)}"
        nodes.append(
            {
                "node_id": node_id,
                "_task_id": task_id,
                "parent_node_id": None,
                "kind": "task",
                "title": task["title"],
                "branch_enabled": bool(task["branch_enabled"]),
                "branch_view_default": task["branch_view_default"],
                "tag_ids": task["tag_ids"],
                "fields": {
                    "notes": task["notes"],
                    "priority": task["priority"],
                    "start_at": {"kind": "absolute", "value": task["start_at"]}
                    if task["start_at"]
                    else {"kind": "unset"},
                    "due_at": {"kind": "absolute", "value": task["due_at"]}
                    if task["due_at"]
                    else {"kind": "unset"},
                    "remind_at": {"kind": "absolute", "value": task["remind_at"]}
                    if task["remind_at"]
                    else {"kind": "unset"},
                    "branch_order": float(task["branch_order"]),
                    "order": float(task["order"]),
                },
            }
        )
        for step in task["subtasks"]:
            nodes.append(
                {
                    "node_id": f"n{len(nodes)}",
                    "_task_id": task_id,
                    "parent_node_id": node_id,
                    "kind": "checklist",
                    "text": step["text"],
                    "done": bool(step["done"]),
                    "order": float(step["order"]),
                }
            )

    task_node_by_task = {
        node["_task_id"]: node["node_id"] for node in nodes if node["kind"] == "task"
    }
    for node in nodes:
        if node["kind"] != "task":
            continue
        task = tasks[node["_task_id"]]
        if task["parent_id"] in task_node_by_task:
            node["parent_node_id"] = task_node_by_task[task["parent_id"]]
    for node in nodes:
        node.pop("_task_id", None)
    return {"schema_version": 1, "root_id": "n0", "nodes": nodes}


async def create_plan(
    services: Services,
    user_id: str,
    *,
    workspace_id: str,
    name: str,
    source_kind: PlanSource,
    source_id: str | None,
    list_id: str,
    mount_task_id: str | None,
    trigger: PlanTrigger,
    cron: str | None,
    timezone: str | None,
    count_limit: int | None,
    until_at: str | None,
    skip_if_running: bool,
    definition: dict[str, Any] | None,
    executor_kind: ExecutorKind,
    executor_id: str | None,
    command_id: str,
) -> dict[str, Any]:
    """创建重演计划：写计划定义 op，并在控制表里初始化调度状态。"""
    at_ms = now_ms()

    async def txn(conn: aiosqlite.Connection) -> dict[str, Any]:
        await require_role(conn, workspace_id, user_id, _EDIT_ROLES)
        if not command_id:
            raise AppError("invalid_request", message="缺少命令 ID")
        _validate_schedule(trigger, cron, timezone)
        if source_kind not in ("template", "snapshot", "inline"):
            raise AppError("invalid_request", message="未知的计划来源")
        list_owner = await ops_repo.get_entity_workspace(conn, "list", list_id)
        if list_owner != workspace_id:
            raise AppError("unknown_list")

        state = State()
        state.apply_all(await ops_repo.load_ops(conn, workspace_id=workspace_id))
        if mount_task_id is not None:
            projection = project_state(state, workspace_id, "")
            if not any(task["id"] == mount_task_id for task in projection["tasks"]):
                raise AppError("task_not_found")

        resolved_definition = definition
        if source_kind == "template":
            if not source_id or state.deleted("task_template", source_id):
                raise AppError("template_not_found")
            if source_id not in state.entities("task_template"):
                raise AppError("template_not_found")
            resolved_definition = None
        elif source_kind == "snapshot":
            if not source_id:
                raise AppError("task_not_found")
            resolved_definition = _snapshot_definition(
                state, workspace_id, source_id, reference_ms=at_ms
            )
        if source_kind == "inline":
            if not isinstance(resolved_definition, dict):
                raise AppError("invalid_template", message="内联计划必须有任务定义")
            validate_definition(resolved_definition, reference_ms=at_ms)

        plan_id = _plan_id(command_id)
        existing = state.text("recurrence_plan", plan_id, "__created")
        if existing is not None and not state.deleted("recurrence_plan", plan_id):
            return {"plan_id": plan_id, "created": False}

        plan_fields: list[tuple[str, Any]] = [
            ("__created", _rfc3339(at_ms)),
            ("workspace_id", workspace_id),
            ("name", name),
            ("source_kind", source_kind),
            ("source_id", source_id),
            ("list_id", list_id),
            ("mount_task_id", mount_task_id),
            ("trigger", trigger),
            ("cron", cron),
            ("timezone", timezone),
            ("count_limit", None if count_limit is None else float(count_limit)),
            ("until_at", until_at),
            ("skip_if_running", skip_if_running),
            ("definition", resolved_definition),
            ("executor_kind", executor_kind),
            ("executor_id", executor_id),
            ("revision", 1.0),
        ]
        for field_name, value in plan_fields:
            await append_server_op(
                conn,
                workspace_id=workspace_id,
                entity_type="recurrence_plan",
                entity_id=plan_id,
                operation="set",
                field_name=field_name,
                value=value,
                actor_id=user_id,
                now_ms=at_ms,
                source="human",
            )

        plan = {
            "trigger": trigger,
            "cron": cron,
            "timezone": timezone,
        }
        await _upsert_control(
            conn,
            plan_id=plan_id,
            workspace_id=workspace_id,
            at_ms=at_ms,
            status=STATUS_ACTIVE,
            executor_kind=executor_kind,
            executor_id=executor_id,
            next_due_ms=_next_due(plan, at_ms),
        )
        await _emit_control_op(conn, plan_id=plan_id, workspace_id=workspace_id, at_ms=at_ms)
        return {"plan_id": plan_id, "created": True, "revision": 1}

    return await services.writer.submit(txn)


async def update_plan(
    services: Services,
    user_id: str,
    *,
    workspace_id: str,
    plan_id: str,
    expected_revision: int,
    **changes: Any,
) -> dict[str, Any]:
    """更新计划定义；会影响调度的改动以服务端生效修订为准。"""
    at_ms = now_ms()

    async def txn(conn: aiosqlite.Connection) -> dict[str, Any]:
        await require_role(conn, workspace_id, user_id, _EDIT_ROLES)
        state = State()
        state.apply_all(await ops_repo.load_ops(conn, workspace_id=workspace_id))
        plan = _plan_from_state(state, plan_id)
        if plan is None:
            raise AppError("plan_not_found")
        if plan["revision"] != expected_revision:
            raise AppError("revision_conflict")

        merged = {**plan, **{key: value for key, value in changes.items() if value is not None}}
        _validate_schedule(merged["trigger"], merged.get("cron"), merged.get("timezone"))
        if merged["source_kind"] == "inline":
            if not isinstance(merged.get("definition"), dict):
                raise AppError("invalid_template", message="内联计划必须有任务定义")
            validate_definition(merged["definition"], reference_ms=at_ms)

        revision = plan["revision"] + 1
        writable = (
            "name",
            "source_kind",
            "source_id",
            "list_id",
            "mount_task_id",
            "trigger",
            "cron",
            "timezone",
            "count_limit",
            "until_at",
            "skip_if_running",
            "definition",
            "executor_kind",
            "executor_id",
        )
        written = {key: merged.get(key) for key in writable}
        written["count_limit"] = (
            None if merged.get("count_limit") in (None, -1.0) else float(merged["count_limit"])
        )
        written["revision"] = float(revision)
        for field_name, value in written.items():
            await append_server_op(
                conn,
                workspace_id=workspace_id,
                entity_type="recurrence_plan",
                entity_id=plan_id,
                operation="set",
                field_name=field_name,
                value=value,
                actor_id=user_id,
                now_ms=at_ms,
                source="human",
            )

        control = await _load_control(conn, plan_id)
        status = str(control["status"]) if control else STATUS_ACTIVE
        count_used = int(control["count_used"]) if control else 0
        # 更新条件后如果其他停止原因仍存在，状态保持阻塞原因。
        count_limit = merged.get("count_limit")
        if count_limit is not None and count_limit >= 0 and count_used >= int(count_limit):
            status = STATUS_EXHAUSTED
        elif merged.get("until_at"):
            until_ms = _parse_rfc3339(merged["until_at"])
            if until_ms is not None and until_ms <= at_ms:
                status = STATUS_EXHAUSTED
        await _upsert_control(
            conn,
            plan_id=plan_id,
            workspace_id=workspace_id,
            at_ms=at_ms,
            status=status,
            config_revision=revision,
            next_due_ms=_next_due(merged, at_ms) if status == STATUS_ACTIVE else None,
        )
        await _emit_control_op(conn, plan_id=plan_id, workspace_id=workspace_id, at_ms=at_ms)
        return {"plan_id": plan_id, "revision": revision, "status": status}

    return await services.writer.submit(txn)


async def set_plan_status(
    services: Services,
    user_id: str,
    *,
    workspace_id: str,
    plan_id: str,
    action: Literal["pause", "resume", "ack_pause"],
) -> dict[str, Any]:
    """暂停或恢复计划。恢复本身不生成任务，只把下一次触发排在恢复点之后。

    设备执行的计划暂停要等执行方确认：先进入 `pause_requested`，确认后才 `paused`。
    """
    at_ms = now_ms()

    async def txn(conn: aiosqlite.Connection) -> dict[str, Any]:
        await require_role(conn, workspace_id, user_id, _EDIT_ROLES)
        state = State()
        state.apply_all(await ops_repo.load_ops(conn, workspace_id=workspace_id))
        plan = _plan_from_state(state, plan_id)
        if plan is None:
            raise AppError("plan_not_found")
        control = await _load_control(conn, plan_id)
        if control is None:
            raise AppError("plan_not_found")

        if action == "pause":
            executor_kind = str(control["executor_kind"])
            next_status = STATUS_PAUSE_REQUESTED if executor_kind == "device" else STATUS_PAUSED
            await _upsert_control(
                conn,
                plan_id=plan_id,
                workspace_id=workspace_id,
                at_ms=at_ms,
                status=next_status,
                status_reason="等待执行方确认暂停"
                if next_status == STATUS_PAUSE_REQUESTED
                else None,
                paused_at_ms=at_ms,
                next_due_ms=None,
            )
            await _emit_control_op(conn, plan_id=plan_id, workspace_id=workspace_id, at_ms=at_ms)
            return {"plan_id": plan_id, "status": next_status}

        if action == "ack_pause":
            if str(control["status"]) != STATUS_PAUSE_REQUESTED:
                raise AppError("pause_not_pending")
            await _upsert_control(
                conn,
                plan_id=plan_id,
                workspace_id=workspace_id,
                at_ms=at_ms,
                status=STATUS_PAUSED,
                status_reason=None,
                paused_at_ms=at_ms,
                next_due_ms=None,
            )
            await _emit_control_op(conn, plan_id=plan_id, workspace_id=workspace_id, at_ms=at_ms)
            return {"plan_id": plan_id, "status": STATUS_PAUSED}

        count_used = int(control["count_used"])
        limit = int(plan["count_limit"]) if plan["count_limit"] >= 0 else None
        if limit is not None and count_used >= limit:
            await _upsert_control(
                conn,
                plan_id=plan_id,
                workspace_id=workspace_id,
                at_ms=at_ms,
                status=STATUS_EXHAUSTED,
                status_reason="额度已用尽，请追加次数",
                next_due_ms=None,
            )
            raise AppError("plan_exhausted")
        until_ms = _parse_rfc3339(plan["until_at"])
        if until_ms is not None and until_ms <= at_ms:
            await _upsert_control(
                conn,
                plan_id=plan_id,
                workspace_id=workspace_id,
                at_ms=at_ms,
                status=STATUS_EXHAUSTED,
                status_reason="已到截止时间",
                next_due_ms=None,
            )
            raise AppError("plan_expired")
        await _upsert_control(
            conn,
            plan_id=plan_id,
            workspace_id=workspace_id,
            at_ms=at_ms,
            status=STATUS_ACTIVE,
            status_reason=None,
            resumed_at_ms=at_ms,
            next_due_ms=_next_due(plan, at_ms),
        )
        await _emit_control_op(conn, plan_id=plan_id, workspace_id=workspace_id, at_ms=at_ms)
        return {
            "plan_id": plan_id,
            "status": STATUS_ACTIVE,
            "next_due_ms": _next_due(plan, at_ms),
        }

    return await services.writer.submit(txn)


async def add_quota(
    services: Services,
    user_id: str,
    *,
    workspace_id: str,
    plan_id: str,
    extra: int,
    resume: bool,
) -> dict[str, Any]:
    """在历史累计量上追加额度；可选随操作一并恢复。"""
    if extra <= 0:
        raise AppError("invalid_request", message="追加次数必须是正整数")
    at_ms = now_ms()

    async def txn(conn: aiosqlite.Connection) -> dict[str, Any]:
        await require_role(conn, workspace_id, user_id, _EDIT_ROLES)
        state = State()
        state.apply_all(await ops_repo.load_ops(conn, workspace_id=workspace_id))
        plan = _plan_from_state(state, plan_id)
        if plan is None:
            raise AppError("plan_not_found")
        current_limit = plan["count_limit"]
        base = int(current_limit) if current_limit >= 0 else 0
        new_limit = base + extra
        await append_server_op(
            conn,
            workspace_id=workspace_id,
            entity_type="recurrence_plan",
            entity_id=plan_id,
            operation="set",
            field_name="count_limit",
            value=float(new_limit),
            actor_id=user_id,
            now_ms=at_ms,
            source="human",
        )
        control = await _load_control(conn, plan_id)
        status = str(control["status"]) if control else STATUS_ACTIVE
        if resume and status == STATUS_EXHAUSTED:
            status = STATUS_ACTIVE
        next_due = (
            _next_due({**plan, "count_limit": float(new_limit)}, at_ms)
            if status == STATUS_ACTIVE
            else None
        )
        await _upsert_control(
            conn,
            plan_id=plan_id,
            workspace_id=workspace_id,
            at_ms=at_ms,
            status=status,
            next_due_ms=next_due,
        )
        await _emit_control_op(conn, plan_id=plan_id, workspace_id=workspace_id, at_ms=at_ms)
        return {"plan_id": plan_id, "count_limit": new_limit, "status": status}

    return await services.writer.submit(txn)


async def delete_plan(
    services: Services, user_id: str, *, workspace_id: str, plan_id: str
) -> dict[str, Any]:
    at_ms = now_ms()

    async def txn(conn: aiosqlite.Connection) -> dict[str, Any]:
        await require_role(conn, workspace_id, user_id, _EDIT_ROLES)
        state = State()
        state.apply_all(await ops_repo.load_ops(conn, workspace_id=workspace_id))
        if _plan_from_state(state, plan_id) is None:
            raise AppError("plan_not_found")
        await append_server_op(
            conn,
            workspace_id=workspace_id,
            entity_type="recurrence_plan",
            entity_id=plan_id,
            operation="set",
            field_name="__deleted",
            value=True,
            actor_id=user_id,
            now_ms=at_ms,
            source="human",
        )
        await append_server_op(
            conn,
            workspace_id=workspace_id,
            entity_type="recurrence_control",
            entity_id=plan_id,
            operation="set",
            field_name="__deleted",
            value=True,
            actor_id="srv",
            now_ms=at_ms,
            source="system",
        )
        await conn.execute("DELETE FROM recurrence_control WHERE plan_id = ?", (plan_id,))
        return {"plan_id": plan_id, "deleted": True}

    return await services.writer.submit(txn)


async def list_plans(services: Services, user_id: str, *, workspace_id: str) -> dict[str, Any]:
    async with services.read.acquire() as conn:
        await require_role(conn, workspace_id, user_id, _READ_ROLES)
        state = State()
        state.apply_all(await ops_repo.load_ops(conn, workspace_id=workspace_id))
        cursor = await conn.execute(
            "SELECT * FROM recurrence_control WHERE workspace_id = ?", (workspace_id,)
        )
        control_rows = {str(row["plan_id"]): dict(row) for row in await cursor.fetchall()}
        await cursor.close()
        cursor = await conn.execute(
            "SELECT plan_id, COUNT(*) AS runs FROM recurrence_run_key GROUP BY plan_id"
        )
        run_counts = {str(row["plan_id"]): int(row["runs"]) for row in await cursor.fetchall()}
        await cursor.close()

    plans: list[dict[str, Any]] = []
    for plan_id in state.entities("recurrence_plan"):
        plan = _plan_from_state(state, plan_id)
        if plan is None:
            continue
        control = control_rows.get(plan_id)
        if control is None:
            # 备份/导入后可能只有计划定义、没有执行控制记录。此时必须显式停用，
            # 避免恢复出来的服务器与原执行设备同时生成。
            plans.append(
                {
                    "plan": plan,
                    "status": STATUS_PAUSED,
                    "status_reason": "等待重新授权（缺少执行控制记录）",
                    "executor_kind": plan["executor_kind"],
                    "executor_id": plan["executor_id"],
                    "executor_epoch": 0,
                    "next_due_ms": None,
                    "count_used": 0,
                    "runs": run_counts.get(plan_id, 0),
                    "paused_at_ms": None,
                    "resumed_at_ms": None,
                    "pending_executor_kind": None,
                    "pending_executor_id": None,
                }
            )
            continue
        plans.append(
            {
                "plan": plan,
                "status": control.get("status", STATUS_ACTIVE),
                "status_reason": control.get("status_reason"),
                "executor_kind": control.get("executor_kind", plan["executor_kind"]),
                "executor_id": control.get("executor_id", plan["executor_id"]),
                "executor_epoch": control.get("executor_epoch", 1),
                "next_due_ms": control.get("next_due_ms"),
                "count_used": control.get("count_used", 0),
                "runs": run_counts.get(plan_id, 0),
                "paused_at_ms": control.get("paused_at_ms"),
                "resumed_at_ms": control.get("resumed_at_ms"),
                "pending_executor_kind": control.get("pending_executor_kind"),
                "pending_executor_id": control.get("pending_executor_id"),
            }
        )
    plans.sort(key=lambda item: item["plan"]["plan_id"])
    return {"workspace_id": workspace_id, "plans": plans}


async def submit_run(
    services: Services,
    *,
    plan_id: str,
    trigger_kind: PlanTrigger,
    trigger_key: str,
    at_ms: int,
    actor_id: str,
    user_id: str | None = None,
    device_id: str | None = None,
    require_device: bool = False,
    candidates: dict[str, Any] | None = None,
    candidate_revision: float | None = None,
    id_map: dict[str, str] | None = None,
) -> dict[str, Any]:
    """提交一轮重演：校验状态与额度，生成整棵树，登记唯一键与轮次日志。

    `user_id` 非空表示这是一次用户发起的手动请求，需要先校验成员权限。
    """
    reference_ms = at_ms

    async def txn(conn: aiosqlite.Connection) -> dict[str, Any]:
        control = await _load_control(conn, plan_id)
        if control is None:
            raise AppError("plan_not_found")
        workspace_id = str(control["workspace_id"])
        if user_id is not None:
            await require_role(conn, workspace_id, user_id, _EDIT_ROLES)

        # 唯一键优先：同一请求重复提交返回原回执，不再生成第二棵树。
        cursor = await conn.execute(
            "SELECT run_id, root_task_id FROM recurrence_run_key "
            "WHERE plan_id = ? AND trigger_key = ?",
            (plan_id, trigger_key),
        )
        existing = await cursor.fetchone()
        await cursor.close()
        if existing is not None:
            return {
                "plan_id": plan_id,
                "run_id": str(existing["run_id"]),
                "root_task_id": existing["root_task_id"],
                "created": False,
                "status": "submitted",
            }

        status = str(control["status"])
        if status != STATUS_ACTIVE:
            # 拒绝要连同状态一起提交，因此在事务内返回而不是抛异常；
            # HTTP 层在事务外把 reason 映射成错误响应。
            reasons = {
                STATUS_PAUSE_REQUESTED: "plan_pause_pending",
                STATUS_PAUSED: "plan_paused",
                STATUS_EXHAUSTED: "plan_exhausted",
                STATUS_BLOCKED: "plan_blocked",
            }
            return {
                "plan_id": plan_id,
                "status": status,
                "reason": reasons.get(status, "plan_not_runnable"),
            }

        state = State()
        state.apply_all(await ops_repo.load_ops(conn, workspace_id=workspace_id))
        plan = _plan_from_state(state, plan_id)
        if plan is None:
            raise AppError("plan_not_found")

        count_used = int(control["count_used"])
        limit = int(plan["count_limit"]) if plan["count_limit"] >= 0 else None
        if limit is not None and count_used >= limit:
            await _upsert_control(
                conn,
                plan_id=plan_id,
                workspace_id=workspace_id,
                at_ms=at_ms,
                status=STATUS_EXHAUSTED,
                status_reason="达到重演上限",
                next_due_ms=None,
            )
            return {"plan_id": plan_id, "status": STATUS_EXHAUSTED, "reason": "plan_exhausted"}
        until_ms = _parse_rfc3339(plan["until_at"])
        if until_ms is not None and until_ms <= at_ms:
            await _upsert_control(
                conn,
                plan_id=plan_id,
                workspace_id=workspace_id,
                at_ms=at_ms,
                status=STATUS_EXHAUSTED,
                status_reason="已到截止时间",
                next_due_ms=None,
            )
            return {"plan_id": plan_id, "status": STATUS_EXHAUSTED, "reason": "plan_expired"}
        # 执行权以控制记录为准（定义里的 executor_kind 只是初始值）。
        current_kind = str(control["executor_kind"])
        current_executor = control.get("executor_id")
        if current_kind == "device":
            # 只有绑定的那台设备（且已完成持有证明）可以提交这一轮。
            if device_id is None or device_id != current_executor:
                return {
                    "plan_id": plan_id,
                    "status": "device_bound",
                    "reason": "plan_executor_unavailable",
                }
        elif require_device:
            return {
                "plan_id": plan_id,
                "status": "server_bound",
                "reason": "plan_executor_unavailable",
            }
        if not _mount_available(state, workspace_id, plan["mount_task_id"]):
            await _upsert_control(
                conn,
                plan_id=plan_id,
                workspace_id=workspace_id,
                at_ms=at_ms,
                status=STATUS_BLOCKED,
                status_reason="挂载的分支已关闭或已删除",
                next_due_ms=None,
            )
            return {
                "plan_id": plan_id,
                "status": STATUS_BLOCKED,
                "reason": "plan_target_unavailable",
            }

        if plan["skip_if_running"] and plan["source_kind"] == "template":
            # 上一轮仍未完成时的「跳过」策略：定时触发时检查，手动触发明确提示。
            if trigger_kind == "cron":
                previous_root = await _latest_run_root(conn, plan_id)
                if previous_root is not None:
                    cursor = await conn.execute(
                        "SELECT value_json FROM op_log WHERE workspace_id = ? "
                        "AND entity_type = 'task' AND entity_id = ? AND field = 'status' "
                        "ORDER BY physical_ms DESC, counter DESC, node_id DESC, op_id DESC LIMIT 1",
                        (workspace_id, previous_root),
                    )
                    row = await cursor.fetchone()
                    await cursor.close()
                    if row is not None and row[0] == '"todo"':
                        # 跳过本次：不消耗额度，继续排下一次。
                        await _upsert_control(
                            conn,
                            plan_id=plan_id,
                            workspace_id=workspace_id,
                            at_ms=at_ms,
                            next_due_ms=_next_due(plan, at_ms),
                        )
                        return {"plan_id": plan_id, "skipped": True, "status": STATUS_ACTIVE}

        template_revision = 0.0
        if plan["source_kind"] == "template" and plan["source_id"]:
            template_revision = state.number("task_template", plan["source_id"], "revision", 0.0)

        if candidates is not None:
            # 设备离线生成后提交：来源修订必须与服务端当前一致，否则要求重新生成。
            if plan["source_kind"] == "template" and candidate_revision is not None:
                if int(candidate_revision) != int(template_revision):
                    return {
                        "plan_id": plan_id,
                        "status": "stale_source",
                        "reason": "revision_conflict",
                    }
            try:
                nodes = validate_definition(candidates, reference_ms=reference_ms)
            except AppError:
                raise
        else:
            definition = _definition_for(plan, state, reference_ms=reference_ms)
            nodes = validate_definition(definition, reference_ms=reference_ms)

        if id_map:
            seen_ids: set[str] = set()
            for value in id_map.values():
                if not isinstance(value, str) or not 1 <= len(value) <= 64:
                    return {
                        "plan_id": plan_id,
                        "status": "candidate_conflict",
                        "reason": "candidate_conflict",
                    }
                if value in seen_ids:
                    return {
                        "plan_id": plan_id,
                        "status": "candidate_conflict",
                        "reason": "candidate_conflict",
                    }
                seen_ids.add(value)
                if await ops_repo.get_entity_workspace(conn, "task", value) is not None:
                    return {
                        "plan_id": plan_id,
                        "status": "candidate_conflict",
                        "reason": "candidate_conflict",
                    }

        run_id = _run_id(plan_id, trigger_key)
        result = await instantiate_tx(
            conn,
            workspace_id=workspace_id,
            nodes=nodes,
            list_id=plan["list_id"],
            command_id=f"run:{plan_id}:{trigger_key}",
            actor_id=actor_id,
            at_ms=at_ms,
            activate=True,
            id_map=id_map,
            group_id=f"recurrence-run:{run_id}",
            group_kind="recurrence_run",
        )
        root_task_id = result["root_task_id"]
        source_revision = template_revision
        # 生成位置：计划挂载在某条任务上时，新树的根挂到该任务之下（独立任务则留空）。
        if plan["mount_task_id"] and result.get("created"):
            await append_server_op(
                conn,
                workspace_id=workspace_id,
                entity_type="task",
                entity_id=root_task_id,
                operation="set",
                field_name="parent_task_id",
                value=plan["mount_task_id"],
                actor_id=actor_id,
                now_ms=at_ms,
                source="system",
            )

        run_fields = {
            "__created": _rfc3339(at_ms),
            "plan_id": plan_id,
            "trigger_kind": trigger_kind,
            "trigger_key": trigger_key,
            "scheduled_at_ms": float(at_ms),
            "source_revision": source_revision,
            "root_task_id": root_task_id,
            "status": "submitted",
            "submitted_at": _rfc3339(at_ms),
        }
        for field_name, value in run_fields.items():
            await append_server_op(
                conn,
                workspace_id=workspace_id,
                entity_type="recurrence_run",
                entity_id=run_id,
                operation="set",
                field_name=field_name,
                value=value,
                actor_id=actor_id,
                now_ms=at_ms,
                source="system",
            )
        await conn.execute(
            """
            INSERT OR REPLACE INTO recurrence_run_key
              (plan_id, trigger_key, run_id, root_task_id, created_at_ms)
            VALUES (?, ?, ?, ?, ?)
            """,
            (plan_id, trigger_key, run_id, root_task_id, at_ms),
        )
        if trigger_key.startswith("req:"):
            # 处理完的手动请求标记为已完成，避免执行方反复拉取。
            await conn.execute(
                "UPDATE recurrence_request SET status = 'handled', handled_at_ms = ?, run_id = ? "
                "WHERE plan_id = ? AND trigger_key = ? AND status = 'pending'",
                (at_ms, run_id, plan_id, trigger_key),
            )

        count_used += 1
        next_status = STATUS_ACTIVE
        if limit is not None and count_used >= limit:
            next_status = STATUS_EXHAUSTED
        next_due = _next_due(plan, at_ms) if next_status == STATUS_ACTIVE else None
        await _upsert_control(
            conn,
            plan_id=plan_id,
            workspace_id=workspace_id,
            at_ms=at_ms,
            status=next_status,
            count_used=count_used,
            next_due_ms=next_due,
        )
        await _emit_control_op(conn, plan_id=plan_id, workspace_id=workspace_id, at_ms=at_ms)
        return {
            "plan_id": plan_id,
            "run_id": run_id,
            "root_task_id": root_task_id,
            "created": True,
            "status": "submitted",
            "count_used": count_used,
            "next_due_ms": next_due,
            "workspace_id": workspace_id,
        }

    result = await services.writer.submit(txn)
    workspace_id = result.pop("workspace_id", None)
    if result.get("created") and workspace_id:
        await _notify_members(services, str(workspace_id))
    return result


async def _device_can_execute(
    conn: aiosqlite.Connection, workspace_id: str, device_id: str
) -> bool:
    """设备必须属于本工作区成员、未吊销，且已登记公钥。"""
    cursor = await conn.execute(
        """
        SELECT d.public_key AS public_key, d.user_id AS user_id
        FROM dsh_devices d
        JOIN memberships m
          ON m.user_id = d.user_id AND m.workspace_id = ? AND m.removed = 0
        WHERE d.device_id = ? AND d.revoked = 0
        """,
        (workspace_id, device_id),
    )
    row = await cursor.fetchone()
    await cursor.close()
    return row is not None and bool(row["public_key"])


async def set_executor(
    services: Services,
    user_id: str,
    *,
    workspace_id: str,
    plan_id: str,
    action: Literal["request", "confirm", "abort"],
    executor_kind: ExecutorKind,
    executor_id: str | None,
) -> dict[str, Any]:
    """执行方委派与移交：只允许工作区 owner，且要经过 request → confirm。

    原执行方离线或尚未确认时保持 `transferring`，不会自动切换。
    """
    at_ms = now_ms()

    async def txn(conn: aiosqlite.Connection) -> dict[str, Any]:
        await require_role(conn, workspace_id, user_id, {"owner"})
        control = await _load_control(conn, plan_id)
        if control is None:
            raise AppError("plan_not_found")
        state = State()
        state.apply_all(await ops_repo.load_ops(conn, workspace_id=workspace_id))
        plan = _plan_from_state(state, plan_id)
        if plan is None:
            raise AppError("plan_not_found")
        status = str(control["status"])

        if action == "request":
            if status == STATUS_TRANSFERRING:
                raise AppError("transfer_in_progress")
            if executor_kind == "device":
                if not executor_id:
                    raise AppError("invalid_request", message="设备执行必须指定设备 ID")
                if not await _device_can_execute(conn, workspace_id, executor_id):
                    raise AppError("device_not_found", message="设备未登记密钥或不属于该工作区")
            await _upsert_control(
                conn,
                plan_id=plan_id,
                workspace_id=workspace_id,
                at_ms=at_ms,
                status=STATUS_TRANSFERRING,
                pending_executor_kind=executor_kind,
                pending_executor_id=executor_id,
                next_due_ms=None,
                status_reason="等待执行方交接确认",
            )
            await _emit_control_op(conn, plan_id=plan_id, workspace_id=workspace_id, at_ms=at_ms)
            return {"plan_id": plan_id, "status": STATUS_TRANSFERRING}

        if action == "abort":
            if status != STATUS_TRANSFERRING:
                raise AppError("transfer_not_pending")
            await _upsert_control(
                conn,
                plan_id=plan_id,
                workspace_id=workspace_id,
                at_ms=at_ms,
                status=STATUS_ACTIVE,
                pending_executor_kind=None,
                pending_executor_id=None,
                status_reason=None,
                next_due_ms=_next_due(plan, at_ms),
            )
            await _emit_control_op(conn, plan_id=plan_id, workspace_id=workspace_id, at_ms=at_ms)
            return {"plan_id": plan_id, "status": STATUS_ACTIVE}

        pending_kind = control.get("pending_executor_kind")
        pending_id = control.get("pending_executor_id")
        if status != STATUS_TRANSFERRING or not pending_kind:
            raise AppError("transfer_not_pending")
        epoch = int(control["executor_epoch"]) + 1
        next_status = STATUS_ACTIVE
        limit = int(plan["count_limit"]) if plan["count_limit"] >= 0 else None
        if limit is not None and int(control["count_used"]) >= limit:
            next_status = STATUS_EXHAUSTED
        await _upsert_control(
            conn,
            plan_id=plan_id,
            workspace_id=workspace_id,
            at_ms=at_ms,
            status=next_status,
            executor_kind=str(pending_kind),
            executor_id=pending_id,
            executor_epoch=epoch,
            pending_executor_kind=None,
            pending_executor_id=None,
            status_reason=None,
            resumed_at_ms=at_ms,
            next_due_ms=_next_due(plan, at_ms) if next_status == STATUS_ACTIVE else None,
        )
        await _emit_control_op(conn, plan_id=plan_id, workspace_id=workspace_id, at_ms=at_ms)
        return {
            "plan_id": plan_id,
            "status": next_status,
            "executor_kind": pending_kind,
            "executor_id": pending_id,
            "executor_epoch": epoch,
        }

    return await services.writer.submit(txn)


async def submit_device_run(
    services: Services,
    user_id: str,
    *,
    proof_token: str,
    workspace_id: str,
    plan_id: str,
    trigger_kind: PlanTrigger,
    trigger_key: str,
    candidates: dict[str, Any] | None = None,
    candidate_revision: float | None = None,
    id_map: dict[str, str] | None = None,
) -> dict[str, Any]:
    """绑定设备提交一轮：先验持有证明，再校验执行权，最后整轮生成。

    `candidates` 非空表示这是设备离线生成的候选；服务端校验来源修订与结构后
    采纳其任务 ID（`id_map`），否则按计划来源在服务端展开。
    """
    subject, device_id = decode_device_proof(services.settings.jwt_secret, proof_token)
    if subject != user_id:
        raise AppError("invalid_access_token")
    if not trigger_key:
        raise AppError("invalid_request", message="缺少触发键")
    control = None
    async with services.read.acquire() as conn:
        control = await _load_control(conn, plan_id)
    if control is None:
        raise AppError("plan_not_found")
    if str(control["workspace_id"]) != workspace_id:
        raise AppError("workspace_not_found")
    if str(control["executor_kind"]) != "device" or str(control["executor_id"] or "") != device_id:
        raise AppError("plan_executor_unavailable", message="当前设备不是该计划的执行方")
    # 定时轮次只能用服务端算好的那个触发点，避免设备用旧键提前消耗额度。
    if trigger_kind == "cron":
        expected = control.get("next_due_ms")
        if expected is None or trigger_key != f"sched:{int(expected)}":
            raise AppError("plan_not_runnable", message="触发点与服务端不一致，请刷新计划后再提交")

    result = await submit_run(
        services,
        plan_id=plan_id,
        trigger_kind=trigger_kind,
        trigger_key=trigger_key,
        at_ms=now_ms(),
        actor_id=user_id,
        user_id=user_id,
        device_id=device_id,
        require_device=True,
        candidates=candidates,
        candidate_revision=candidate_revision,
        id_map=id_map,
    )
    reason = result.get("reason")
    if reason:
        raise AppError(str(reason))
    return result


async def _latest_run_root(conn: aiosqlite.Connection, plan_id: str) -> str | None:
    cursor = await conn.execute(
        "SELECT root_task_id FROM recurrence_run_key WHERE plan_id = ? "
        "ORDER BY created_at_ms DESC LIMIT 1",
        (plan_id,),
    )
    row = await cursor.fetchone()
    await cursor.close()
    return None if row is None else (row[0] if row[0] else None)


async def enqueue_manual_request(
    conn: aiosqlite.Connection,
    *,
    plan_id: str,
    workspace_id: str,
    user_id: str,
    request_id: str,
    at_ms: int,
) -> dict[str, Any]:
    """把手动请求排队，等唯一执行方处理。"""
    await conn.execute(
        """
        INSERT INTO recurrence_request
          (request_id, plan_id, workspace_id, requested_by, trigger_key, status, created_at_ms)
        VALUES (?, ?, ?, ?, ?, 'pending', ?)
        ON CONFLICT(request_id) DO UPDATE SET
          plan_id = excluded.plan_id
        """,
        (request_id, plan_id, workspace_id, user_id, f"req:{request_id}", at_ms),
    )
    return {
        "plan_id": plan_id,
        "request_id": request_id,
        "queued": True,
        "status": "pending",
        "message": "执行方不在线时会等待处理",
    }


async def list_requests(
    services: Services,
    user_id: str,
    *,
    workspace_id: str,
    plan_id: str,
    include_handled: bool = False,
) -> dict[str, Any]:
    """读取计划的手动请求；执行方用它发现待处理请求。"""
    async with services.read.acquire() as conn:
        await require_role(conn, workspace_id, user_id, _READ_ROLES)
        if include_handled:
            cursor = await conn.execute(
                "SELECT * FROM recurrence_request WHERE plan_id = ? "
                "ORDER BY created_at_ms DESC LIMIT 50",
                (plan_id,),
            )
        else:
            cursor = await conn.execute(
                "SELECT * FROM recurrence_request WHERE plan_id = ? AND status = 'pending' "
                "ORDER BY created_at_ms LIMIT 50",
                (plan_id,),
            )
        rows = [dict(row) for row in await cursor.fetchall()]
        await cursor.close()
    return {"plan_id": plan_id, "requests": rows}


async def list_workspace_requests(
    services: Services,
    user_id: str,
    *,
    workspace_id: str,
    include_handled: bool = False,
) -> dict[str, Any]:
    """一次取回整个工作区的手动请求，按计划分组。

    客户端计划列表此前要为每个计划各发一次请求（N+1），这个端点把它们合并成一次。
    """
    async with services.read.acquire() as conn:
        await require_role(conn, workspace_id, user_id, _READ_ROLES)
        if include_handled:
            query = (
                "SELECT * FROM recurrence_request WHERE workspace_id = ? "
                "ORDER BY created_at_ms DESC LIMIT 200"
            )
        else:
            query = (
                "SELECT * FROM recurrence_request WHERE workspace_id = ? AND status = 'pending' "
                "ORDER BY created_at_ms DESC LIMIT 200"
            )
        cursor = await conn.execute(query, (workspace_id,))
        rows = [dict(row) for row in await cursor.fetchall()]
        await cursor.close()
    grouped: dict[str, list[dict[str, Any]]] = {}
    for row in rows:
        grouped.setdefault(str(row["plan_id"]), []).append(row)
    return {"workspace_id": workspace_id, "requests": grouped}


async def cancel_request(
    services: Services, user_id: str, *, workspace_id: str, plan_id: str, request_id: str
) -> dict[str, Any]:
    """请求等待期间可以取消；只有发起者或 owner 能取消。"""
    at_ms = now_ms()

    async def txn(conn: aiosqlite.Connection) -> dict[str, Any]:
        role = await require_role(conn, workspace_id, user_id, _READ_ROLES)
        cursor = await conn.execute(
            "SELECT * FROM recurrence_request WHERE request_id = ? AND plan_id = ?",
            (request_id, plan_id),
        )
        row = await cursor.fetchone()
        await cursor.close()
        if row is None:
            raise AppError("request_not_found")
        if str(row["status"]) != "pending":
            return {"request_id": request_id, "status": str(row["status"]), "cancelled": False}
        if str(row["requested_by"]) != user_id and role not in ("owner", "editor"):
            raise AppError("forbidden")
        await conn.execute(
            "UPDATE recurrence_request SET status = 'cancelled', handled_at_ms = ? "
            "WHERE request_id = ?",
            (at_ms, request_id),
        )
        return {"request_id": request_id, "status": "cancelled", "cancelled": True}

    return await services.writer.submit(txn)


async def request_manual_run(
    services: Services,
    user_id: str,
    *,
    workspace_id: str,
    plan_id: str,
    request_id: str,
) -> dict[str, Any]:
    """手动触发一轮；手动与定时成功生成都计入额度。"""
    if not request_id:
        raise AppError("invalid_request", message="缺少请求 ID")

    # 设备执行的计划：请求排进队列，由唯一执行方处理（执行方离线就等待）。
    async with services.read.acquire() as conn:
        control = await _load_control(conn, plan_id)
    if control is None:
        raise AppError("plan_not_found")
    if str(control["workspace_id"]) != workspace_id:
        raise AppError("workspace_not_found")
    if str(control["executor_kind"]) == "device":

        async def enqueue(txn_conn: aiosqlite.Connection) -> dict[str, Any]:
            await require_role(txn_conn, workspace_id, user_id, _EDIT_ROLES)
            return await enqueue_manual_request(
                txn_conn,
                plan_id=plan_id,
                workspace_id=workspace_id,
                user_id=user_id,
                request_id=request_id,
                at_ms=now_ms(),
            )

        return await services.writer.submit(enqueue)

    result = await submit_run(
        services,
        plan_id=plan_id,
        trigger_kind="manual",
        trigger_key=f"req:{request_id}",
        at_ms=now_ms(),
        actor_id=user_id,
        user_id=user_id,
    )
    reason = result.get("reason")
    if reason:
        raise AppError(str(reason))
    return result


async def scheduler_tick(services: Services, *, now: int) -> int:
    """处理所有到点的定时计划，返回本轮提交的轮次数。"""
    async with services.read.acquire() as conn:
        cursor = await conn.execute(
            """
            SELECT * FROM recurrence_control
            WHERE status = 'active' AND next_due_ms IS NOT NULL AND next_due_ms <= ?
            ORDER BY next_due_ms LIMIT ?
            """,
            (now, MAX_RUNS_PER_TICK),
        )
        rows = [dict(row) for row in await cursor.fetchall()]
        await cursor.close()

    submitted = 0
    for row in rows:
        plan_id = str(row["plan_id"])
        due_ms = int(row["next_due_ms"])
        try:
            result = await submit_run(
                services,
                plan_id=plan_id,
                trigger_kind="cron",
                trigger_key=f"sched:{due_ms}",
                at_ms=now,
                actor_id="srv",
            )
            if result.get("status") == "submitted" and result.get("created"):
                submitted += 1
            elif result.get("reason"):
                logger.info("重演跳过 plan=%s due=%s reason=%s", plan_id, due_ms, result["reason"])
        except AppError as error:
            # 业务拒绝：把原因落到控制记录上，避免每轮重复尝试。
            logger.info("重演跳过 plan=%s due=%s code=%s", plan_id, due_ms, error.code)
            await _mark_skipped(services, plan_id=plan_id, due_ms=due_ms, now=now, code=error.code)
        except Exception:  # noqa: BLE001 - 单个计划失败不影响其他计划
            logger.exception("重演提交异常 plan=%s", plan_id)
    return submitted


async def _mark_skipped(
    services: Services, *, plan_id: str, due_ms: int, now: int, code: str
) -> None:
    async def txn(conn: aiosqlite.Connection) -> None:
        control = await _load_control(conn, plan_id)
        if control is None:
            return
        next_due = int(control["next_due_ms"] or due_ms)
        if next_due != due_ms:
            return  # 已被其他路径推进，不覆盖
        await _upsert_control(
            conn,
            plan_id=plan_id,
            workspace_id=str(control["workspace_id"]),
            at_ms=now,
            status_reason=f"跳过：{code}",
            next_due_ms=due_ms + 60_000,
        )
        await _emit_control_op(
            conn, plan_id=plan_id, workspace_id=str(control["workspace_id"]), at_ms=now
        )

    try:
        await services.writer.submit(txn)
    except Exception:  # noqa: BLE001 - 兜底记录失败不影响调度循环
        logger.warning("重演跳过记录失败 plan=%s", plan_id, exc_info=True)


async def run_scheduler(services: Services, *, interval_s: float = 30.0) -> None:
    """后台调度循环：每 interval_s 秒扫描一次到点计划。"""
    while True:
        try:
            await scheduler_tick(services, now=now_ms())
        except asyncio.CancelledError:
            raise
        except Exception:  # noqa: BLE001 - 调度循环必须自愈
            logger.exception("重演调度循环异常")
        await asyncio.sleep(interval_s)


async def list_runs(
    services: Services,
    user_id: str,
    *,
    workspace_id: str,
    plan_id: str,
    limit: int = 50,
) -> dict[str, Any]:
    """读取某个计划的历次轮次（新的在前）。"""
    async with services.read.acquire() as conn:
        await require_role(conn, workspace_id, user_id, _READ_ROLES)
        state = State()
        state.apply_all(await ops_repo.load_ops(conn, workspace_id=workspace_id))

    runs: list[dict[str, Any]] = []
    for run_id in state.entities("recurrence_run"):
        if state.text("recurrence_run", run_id, "plan_id") != plan_id:
            continue
        runs.append(
            {
                "run_id": run_id,
                "plan_id": plan_id,
                "trigger_kind": state.text("recurrence_run", run_id, "trigger_kind"),
                "trigger_key": state.text("recurrence_run", run_id, "trigger_key"),
                "scheduled_at_ms": int(
                    state.number("recurrence_run", run_id, "scheduled_at_ms", 0.0)
                ),
                "source_revision": state.number("recurrence_run", run_id, "source_revision", 0.0),
                "root_task_id": state.text("recurrence_run", run_id, "root_task_id"),
                "status": state.text("recurrence_run", run_id, "status"),
                "submitted_at": state.text("recurrence_run", run_id, "submitted_at"),
            }
        )
    runs.sort(key=lambda item: (item["scheduled_at_ms"], item["run_id"]), reverse=True)
    return {"plan_id": plan_id, "runs": runs[: max(1, min(limit, 200))]}


BRANCH_CLOSED_REASON = "挂载分支已关闭"
BRANCH_MISSING_REASON = "挂载的分支已关闭或已删除"


async def reconcile_after_tree_change(services: Services, *, workspace_id: str, at_ms: int) -> int:
    """任务树变更后对齐挂载计划：分支关闭则暂停，重新启用则按新生效时间恢复。

    由普通 push 在树相关 op 落库后调用；状态写入仍在 Writer 事务内串行推进。
    """

    async def txn(conn: aiosqlite.Connection) -> int:
        cursor = await conn.execute(
            "SELECT * FROM recurrence_control WHERE workspace_id = ? AND status IN (?, ?, ?)",
            (workspace_id, STATUS_ACTIVE, STATUS_PAUSED, STATUS_BLOCKED),
        )
        rows = [dict(row) for row in await cursor.fetchall()]
        await cursor.close()
        if not rows:
            return 0

        state = State()
        state.apply_all(await ops_repo.load_ops(conn, workspace_id=workspace_id))
        changed = 0
        for row in rows:
            plan_id = str(row["plan_id"])
            plan = _plan_from_state(state, plan_id)
            if plan is None:
                continue
            available = _mount_available(state, workspace_id, plan["mount_task_id"])
            status = str(row["status"])
            reason = row.get("status_reason")
            if not available and status == STATUS_ACTIVE:
                await _upsert_control(
                    conn,
                    plan_id=plan_id,
                    workspace_id=workspace_id,
                    at_ms=at_ms,
                    status=STATUS_PAUSED,
                    status_reason=BRANCH_CLOSED_REASON,
                    next_due_ms=None,
                )
                await _emit_control_op(
                    conn, plan_id=plan_id, workspace_id=workspace_id, at_ms=at_ms
                )
                changed += 1
                continue
            if available and status in (STATUS_PAUSED, STATUS_BLOCKED):
                if status == STATUS_BLOCKED and reason != BRANCH_MISSING_REASON:
                    continue
                if status == STATUS_PAUSED and reason != BRANCH_CLOSED_REASON:
                    continue  # 用户主动暂停的计划不自动恢复
                limit = int(plan["count_limit"]) if plan["count_limit"] >= 0 else None
                if limit is not None and int(row["count_used"]) >= limit:
                    continue
                until_ms = _parse_rfc3339(plan["until_at"])
                if until_ms is not None and until_ms <= at_ms:
                    continue
                await _upsert_control(
                    conn,
                    plan_id=plan_id,
                    workspace_id=workspace_id,
                    at_ms=at_ms,
                    status=STATUS_ACTIVE,
                    status_reason=None,
                    resumed_at_ms=at_ms,
                    next_due_ms=_next_due(plan, at_ms),
                )
                await _emit_control_op(
                    conn, plan_id=plan_id, workspace_id=workspace_id, at_ms=at_ms
                )
                changed += 1
        return changed

    return await services.writer.submit(txn)
