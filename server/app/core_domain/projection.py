"""工作区投影：与客户端 `Projection::build` 同构（服务端只输出工作区视图部分）。"""

from __future__ import annotations

from collections.abc import Iterable
from datetime import datetime
from typing import Any

from app.core_domain.op import Op
from app.core_domain.reducer import State
from app.core_domain.tree import build_task_tree


def iso_from_ms(ms: int) -> str:
    return datetime.fromtimestamp(ms / 1000).astimezone().isoformat(timespec="seconds")


# 「失去全部分类」任务的兜底容器：每个工作区一个，按需创建，不预置进种子。
# 三端必须一致（Windows core_domain.rs / 安卓 Projection.kt）。
LEGACY_ALL_ID = "all"

# 兜底清单的展示名与颜色：客户端统一显示为「全部」分类。
FALLBACK_LIST_NAME = "全部"
FALLBACK_LIST_COLOR = "#64748B"


def is_smart_list(list_id: str) -> bool:
    return list_id == "today" or list_id.endswith("-today")


def all_list_id(workspace_id: str) -> str:
    return f"{workspace_id}-all"


def is_fallback_list(list_id: str, workspace_id: str) -> bool:
    return list_id == all_list_id(workspace_id) or list_id == LEGACY_ALL_ID


def workspace_role(state: State, workspace_id: str, user_id: str) -> str | None:
    membership_id = f"{workspace_id}:{user_id}"
    if state.flag("membership", membership_id, "__removed"):
        return None
    return state.text("membership", membership_id, "__role")


def build_projection(ops: Iterable[Op], workspace_id: str, current_user_id: str) -> dict[str, Any]:
    state = State()
    state.apply_all(ops)
    return project_state(state, workspace_id, current_user_id)


def project_state(state: State, workspace_id: str, current_user_id: str) -> dict[str, Any]:
    lists, list_workspace = _project_lists(state, workspace_id)
    tags = _project_tags(state, workspace_id, lists)
    members = _project_members(state, workspace_id, current_user_id)
    tasks = _project_tasks(state, workspace_id, list_workspace)
    return {
        "workspace_id": workspace_id,
        "lists": lists,
        "tags": tags,
        "members": members,
        "tasks": tasks,
    }


def _project_lists(state: State, workspace_id: str) -> tuple[list[dict[str, Any]], dict[str, str]]:
    lists: list[dict[str, Any]] = []
    list_workspace: dict[str, str] = {}
    for list_id in state.entities("list"):
        if state.deleted("list", list_id):
            continue
        owner = state.text("list", list_id, "workspace_id") or workspace_id
        list_workspace[list_id] = owner
        if owner != workspace_id:
            continue
        lists.append(
            {
                "id": list_id,
                "name": state.text("list", list_id, "name") or "未命名清单",
                "color": state.text("list", list_id, "color") or "#3B82F6",
                "order": state.number("list", list_id, "order", 0.0),
                "smart": is_smart_list(list_id),
                "fallback": is_fallback_list(list_id, workspace_id),
            }
        )
    lists.sort(key=lambda item: (item["order"], item["id"]))
    return lists, list_workspace


def _project_tags(
    state: State, workspace_id: str, lists: list[dict[str, Any]]
) -> list[dict[str, Any]]:
    """合并视图：分类（由清单派生，kind=category）+ 附加标签（kind=tag）。

    分类与清单共用 id，所以「改分类」与「改同名标签」落在同一个实体上；
    与分类同 id 的旧标签并入分类，不再单列。
    """
    tags: list[dict[str, Any]] = []
    list_by_id = {item["id"]: item for item in lists}
    for item in lists:
        # 「今天」是智能视图，兜底清单只是「失去分类」的容器，都不派生为分类。
        if item["smart"] or item.get("fallback"):
            continue
        tags.append(
            {
                "id": item["id"],
                "name": item["name"],
                "kind": "category",
                "color": item["color"],
                "bg": "#EFF6FF",
                "fg": item["color"],
                "order": item["order"],
                "show_in_sidebar": False,
            }
        )
    for tag_id in state.entities("tag"):
        if state.deleted("tag", tag_id):
            continue
        owner = state.text("tag", tag_id, "workspace_id") or workspace_id
        if owner != workspace_id:
            continue
        if tag_id in list_by_id:
            # 与分类同 id 的标签已经作为分类出现，跳过以免重复。
            continue
        tags.append(
            {
                "id": tag_id,
                "name": state.text("tag", tag_id, "name") or "标签",
                "kind": "tag",
                "color": state.text("tag", tag_id, "fg") or "#2563EB",
                "bg": state.text("tag", tag_id, "bg") or "#EFF6FF",
                "fg": state.text("tag", tag_id, "fg") or "#2563EB",
                "order": 1000.0,
                "show_in_sidebar": state.raw("tag", tag_id, "show_in_sidebar")
                if isinstance(state.raw("tag", tag_id, "show_in_sidebar"), bool)
                else None,
            }
        )
    tags.sort(
        key=lambda item: (
            0 if item["kind"] == "category" else 1,
            item["order"],
            item["name"],
            item["id"],
        )
    )
    return tags


def _project_members(state: State, workspace_id: str, current_user_id: str) -> list[dict[str, Any]]:
    members: list[dict[str, Any]] = []
    for entity_id in state.entities("membership"):
        workspace_part, _, user_id = entity_id.partition(":")
        if workspace_part != workspace_id or not user_id:
            continue
        if state.flag("membership", entity_id, "__removed"):
            continue
        role = state.text("membership", entity_id, "__role")
        if role is None:
            continue
        meta = state.meta_for("membership", entity_id)
        members.append(
            {
                "user_id": user_id,
                "name": state.text("user", user_id, "name") or user_id,
                "initial": state.text("user", user_id, "initial") or "用",
                "color": state.text("user", user_id, "color") or "#3B82F6",
                "role": role,
                "email": state.text("user", user_id, "email") or f"{user_id}@todo.local",
                "joined_at": iso_from_ms(meta.first_ms if meta else 0),
            }
        )

    role_rank = {"owner": 0, "editor": 1}
    members.sort(
        key=lambda item: (
            0 if item["user_id"] == current_user_id else 1,
            role_rank.get(item["role"], 2),
            item["name"],
            item["user_id"],
        )
    )
    return members


def _task_workspace_of(
    state: State, task_id: str, list_workspace: dict[str, str], workspace_id: str
) -> str | None:
    """任务归属工作区：先看分类标签，再看清单，最后兼容兜底清单。"""
    for tag_id in state.elements("task", task_id, "__tag"):
        owner = list_workspace.get(tag_id)
        if owner is not None:
            return owner
    list_id = state.text("task", task_id, "list_id") or ""
    owner = list_workspace.get(list_id)
    if owner is not None:
        return owner
    if is_fallback_list(list_id, workspace_id):
        return workspace_id
    if list_id.endswith("-all"):
        return list_id[: -len("-all")]
    return None


def _project_tasks(
    state: State, workspace_id: str, list_workspace: dict[str, str]
) -> list[dict[str, Any]]:
    tasks: list[dict[str, Any]] = []
    alive_ids = [tid for tid in state.entities("task") if not state.deleted("task", tid)]
    # 树投影必须先于「今天」过滤、已完成截断与分页，且覆盖所有存活任务。
    tree = build_task_tree(
        state,
        task_ids=alive_ids,
        task_workspace={
            tid: _task_workspace_of(state, tid, list_workspace, workspace_id) for tid in alive_ids
        },
        workspace_id=workspace_id,
    )
    for task_id in alive_ids:
        list_id = state.text("task", task_id, "list_id") or ""
        tag_elements = state.elements("task", task_id, "__tag")
        category_ids = [
            tag_id for tag_id in tag_elements if list_workspace.get(tag_id) == workspace_id
        ]
        on_fallback = is_fallback_list(list_id, workspace_id)
        if not category_ids and not on_fallback and list_workspace.get(list_id) == workspace_id:
            # 兼容旧数据：还没有分类标签关联时回退到 list_id。
            category_ids = [list_id]
        # 兜底清单上的任务允许没有分类（删除分类后只剩它），任务必须保留。
        if not category_ids and not on_fallback:
            continue

        meta = state.meta_for("task", task_id)
        status = state.text("task", task_id, "status") or "todo"
        created_at = state.text("task", task_id, "__created") or iso_from_ms(
            meta.first_ms if meta else 0
        )

        subtasks: list[dict[str, Any]] = []
        for subtask_id in state.elements("task", task_id, "__subtask"):
            subtasks.append(
                {
                    "id": subtask_id,
                    "text": state.text("task", task_id, f"__subtask:{subtask_id}:text") or "子任务",
                    "done": state.flag("task", task_id, f"__subtask:{subtask_id}:done"),
                    "order": state.number("task", task_id, f"__subtask:{subtask_id}:order", 0.0),
                }
            )
        subtasks.sort(key=lambda item: (item["order"], item["id"]))

        completed_at = None
        if status == "done":
            status_ms = state.field_physical_ms("task", task_id, "status")
            completed_at = iso_from_ms(status_ms or 0)

        info = tree[task_id]
        tasks.append(
            {
                "id": task_id,
                "title": state.text("task", task_id, "title") or "未命名任务",
                "notes": state.text("task", task_id, "notes") or "",
                "start_at": state.text("task", task_id, "start_at"),
                "due_at": state.text("task", task_id, "due_at"),
                "remind_at": state.text("task", task_id, "remind_at"),
                "priority": state.text("task", task_id, "priority") or "mid",
                "status": status,
                "list_id": list_id,
                "category_ids": category_ids,
                "tag_ids": [tag_id for tag_id in tag_elements if tag_id not in list_workspace],
                "subtasks": subtasks,
                "source": meta.source if meta else "human",
                "created_at": created_at,
                "completed_at": completed_at,
                "order": state.number("task", task_id, "order", 0.0),
                "model": meta.model if meta else None,
                "parent_task_id": state.text("task", task_id, "parent_task_id"),
                "parent_id": info.parent_id,
                "parent_status": info.parent_status,
                "branch_enabled": info.branch_enabled,
                "effective_enabled": info.effective_enabled,
                "branch_order": info.branch_order,
                "branch_view_default": state.text("task", task_id, "branch_view_default"),
                "assignee_id": state.text("task", task_id, "assignee_id"),
                "recurrence_run_id": state.text("task", task_id, "recurrence_run_id"),
                "progress_done": info.progress_done,
                "progress_total": info.progress_total,
            }
        )

    tasks.sort(
        key=lambda item: (
            1 if item["status"] == "done" else 0,
            item["order"],
            item["id"],
        )
    )
    return tasks
