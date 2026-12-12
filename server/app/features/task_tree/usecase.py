"""任务树复合命令：提升清单步骤、按选项删除任务分支。

所有写入都在 Writer 的单个事务里完成，并且经 `append_server_op` 生成标准 op
进入同一同步日志：客户端只需要正常 pull 就能拿到结果，不需要新的数据通道。
"""

from __future__ import annotations

import hashlib
from datetime import datetime
from typing import Any, Literal

import aiosqlite

from app.core_domain.errors import AppError
from app.core_domain.reducer import State
from app.core_domain.tree import build_task_tree
from app.db import groups as groups_repo
from app.db import ops as ops_repo
from app.features.seed.usecase import append_server_op
from app.features.task_tree.port import ServicesPort as Services
from app.features.workspace_member.usecase import require_role
from app.infra.clock import now_ms

_EDIT_ROLES = {"owner", "editor"}
# 单次删除分支的节点上限，避免一个请求生成无界 op。
MAX_BRANCH_NODES = 500

DeleteMode = Literal["promote", "cascade"]


def _rfc3339(ms: int) -> str:
    return datetime.fromtimestamp(ms / 1000).astimezone().isoformat(timespec="seconds")


def _deterministic_id(command_id: str, scope: str) -> str:
    """命令 ID 与作用域派生的稳定实体 ID，重试同一命令得到同一结果。"""
    digest = hashlib.sha256(f"{command_id}:{scope}".encode()).hexdigest()
    return f"cmd{digest[:24]}"


async def _load_state(conn: aiosqlite.Connection, workspace_id: str) -> State:
    state = State()
    state.apply_all(await ops_repo.load_ops(conn, workspace_id=workspace_id))
    return state


def _alive_tasks(state: State) -> list[str]:
    return [task_id for task_id in state.entities("task") if not state.deleted("task", task_id)]


def _task_tree(state: State, workspace_id: str) -> dict[str, Any]:
    # 父引用只允许同一工作区，因此这里不需要额外的工作区映射。
    return build_task_tree(
        state,
        task_ids=_alive_tasks(state),
        task_workspace={},
        workspace_id=workspace_id,
    )


async def _append(
    conn: aiosqlite.Connection,
    *,
    workspace_id: str,
    entity_id: str,
    field_name: str,
    value: Any,
    actor_id: str,
    at_ms: int,
    operation: str = "set",
) -> int:
    op = await append_server_op(
        conn,
        workspace_id=workspace_id,
        entity_type="task",
        entity_id=entity_id,
        operation=operation,
        field_name=field_name,
        value=value,
        actor_id=actor_id,
        now_ms=at_ms,
        source="human",
    )
    return int(op.seq or 0)


async def promote_step(
    services: Services,
    user_id: str,
    *,
    workspace_id: str,
    task_id: str,
    step_id: str,
    command_id: str,
) -> dict[str, Any]:
    """把一个清单步骤原子提升为完整子任务，并保持原位置与完成状态。"""
    at_ms = now_ms()

    async def txn(conn: aiosqlite.Connection) -> dict[str, Any]:
        await require_role(conn, workspace_id, user_id, _EDIT_ROLES)
        if not command_id:
            raise AppError("invalid_request", message="缺少命令 ID")
        state = await _load_state(conn, workspace_id)
        if state.deleted("task", task_id) or state.text("task", task_id, "title") is None:
            raise AppError("task_not_found")

        before_seq = await groups_repo.seq_mark(conn)
        new_task_id = _deterministic_id(command_id, f"promote:{task_id}:{step_id}")
        existing = await ops_repo.get_entity_workspace(conn, "task", new_task_id)
        if existing is not None:
            if existing != workspace_id:
                raise AppError("entity_workspace_mismatch")
            return {"task_id": new_task_id, "created": False}

        if step_id not in state.elements("task", task_id, "__subtask"):
            raise AppError("step_not_found")
        text = state.text("task", task_id, f"__subtask:{step_id}:text") or "子任务"
        done = state.flag("task", task_id, f"__subtask:{step_id}:done")
        order = state.number("task", task_id, f"__subtask:{step_id}:order", 0.0)
        list_id = state.text("task", task_id, "list_id") or ""

        seq = 0
        # 先写 __created，再按依赖顺序写业务字段，与普通创建保持一致。
        for field_name, value in (
            ("__created", _rfc3339(at_ms)),
            ("title", text),
            ("list_id", list_id),
            ("status", "done" if done else "todo"),
            ("order", order),
            ("parent_task_id", task_id),
            ("branch_order", order),
        ):
            seq = await _append(
                conn,
                workspace_id=workspace_id,
                entity_id=new_task_id,
                field_name=field_name,
                value=value,
                actor_id=user_id,
                at_ms=at_ms,
            )
        # 从父任务移除原步骤；即使步骤已被移除，上面的存在性断言已经拦住了。
        seq = await _append(
            conn,
            workspace_id=workspace_id,
            entity_id=task_id,
            field_name="__subtask",
            value=step_id,
            actor_id=user_id,
            at_ms=at_ms,
            operation="remove",
        )
        await groups_repo.record_range(
            conn,
            group_id=f"promote-step:{command_id}",
            workspace_id=workspace_id,
            kind="task_tree",
            before_seq=before_seq,
            created_at_ms=at_ms,
        )
        return {"task_id": new_task_id, "created": True, "server_seq": seq}

    return await services.writer.submit(txn)


async def delete_branch(
    services: Services,
    user_id: str,
    *,
    workspace_id: str,
    task_id: str,
    mode: DeleteMode,
    command_id: str,
    expected_child_ids: list[str] | None = None,
) -> dict[str, Any]:
    """按「只删当前任务并提升直属子任务」或「删除整个分支」删除任务。

    `expected_child_ids` 是客户端提交时的预期直属子任务集合；与服务器当前树不一致
    时拒绝，避免并发移动后删错范围。
    """
    at_ms = now_ms()

    async def txn(conn: aiosqlite.Connection) -> dict[str, Any]:
        await require_role(conn, workspace_id, user_id, _EDIT_ROLES)
        if not command_id:
            raise AppError("invalid_request", message="缺少命令 ID")
        if mode not in ("promote", "cascade"):
            raise AppError("invalid_request", message="未知的删除方式")
        state = await _load_state(conn, workspace_id)
        if state.deleted("task", task_id) or state.text("task", task_id, "title") is None:
            return {"task_id": task_id, "deleted": [], "reparented": [], "already_deleted": True}

        before_seq = await groups_repo.seq_mark(conn)
        tree = _task_tree(state, workspace_id)
        children: dict[str, list[str]] = {}
        for current, info in tree.items():
            if info.parent_id is not None:
                children.setdefault(info.parent_id, []).append(current)
        direct_children = sorted(children.get(task_id, []))

        if expected_child_ids is not None and sorted(set(expected_child_ids)) != direct_children:
            raise AppError("tree_conflict")

        deleted: list[str] = []
        reparented: list[str] = []
        seq = 0

        if mode == "cascade":
            stack = [task_id]
            scope: list[str] = []
            while stack:
                current = stack.pop()
                scope.append(current)
                stack.extend(children.get(current, []))
                if len(scope) > MAX_BRANCH_NODES:
                    raise AppError("tree_too_large")
            for current in scope:
                seq = await _append(
                    conn,
                    workspace_id=workspace_id,
                    entity_id=current,
                    field_name="__deleted",
                    value=True,
                    actor_id=user_id,
                    at_ms=at_ms,
                )
                deleted.append(current)
            await groups_repo.record_range(
                conn,
                group_id=f"delete-branch:{command_id}",
                workspace_id=workspace_id,
                kind="task_tree",
                before_seq=before_seq,
                created_at_ms=at_ms,
            )
            return {
                "task_id": task_id,
                "deleted": deleted,
                "reparented": [],
                "server_seq": seq,
            }

        # promote：只墓碑当前任务，直属完整子任务提升一级并保留 ID、清单与历史。
        for child in direct_children:
            seq = await _append(
                conn,
                workspace_id=workspace_id,
                entity_id=child,
                field_name="parent_task_id",
                value=None,
                actor_id=user_id,
                at_ms=at_ms,
            )
            reparented.append(child)
        seq = await _append(
            conn,
            workspace_id=workspace_id,
            entity_id=task_id,
            field_name="__deleted",
            value=True,
            actor_id=user_id,
            at_ms=at_ms,
        )
        deleted.append(task_id)
        await groups_repo.record_range(
            conn,
            group_id=f"delete-branch:{command_id}",
            workspace_id=workspace_id,
            kind="task_tree",
            before_seq=before_seq,
            created_at_ms=at_ms,
        )
        return {
            "task_id": task_id,
            "deleted": deleted,
            "reparented": reparented,
            "server_seq": seq,
        }

    return await services.writer.submit(txn)
