"""工作区投影读接口的响应模型。"""

from __future__ import annotations

from pydantic import BaseModel, ConfigDict

DEFAULT_COMPLETED_LIMIT = 5
MAX_COMPLETED_LIMIT = 200


class _StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid")


class ListOut(_StrictModel):
    id: str
    name: str
    color: str
    order: float
    smart: bool
    # 兜底容器：只承接「失去全部分类」的任务，不是可分配的业务分类。
    fallback: bool = False


class TagOut(_StrictModel):
    id: str
    name: str
    kind: str = "tag"
    color: str | None = None
    bg: str
    fg: str
    order: float = 0.0
    show_in_sidebar: bool | None = None


class MemberOut(_StrictModel):
    user_id: str
    name: str
    initial: str
    color: str
    role: str
    email: str
    joined_at: str


class SubtaskOut(_StrictModel):
    id: str
    text: str
    done: bool
    order: float


class TaskOut(_StrictModel):
    id: str
    title: str
    notes: str
    start_at: str | None = None
    due_at: str | None = None
    remind_at: str | None = None
    priority: str
    status: str
    list_id: str
    category_ids: list[str]
    tag_ids: list[str]
    subtasks: list[SubtaskOut]
    source: str
    created_at: str
    completed_at: str | None = None
    order: float
    model: str | None = None
    # 复杂任务树：原始父引用与投影派生结果。
    parent_task_id: str | None = None
    parent_id: str | None = None
    parent_status: str | None = None
    branch_enabled: bool = True
    effective_enabled: bool = True
    branch_order: float = 0.0
    branch_view_default: str | None = None
    assignee_id: str | None = None
    recurrence_run_id: str | None = None
    progress_done: int = 0
    progress_total: int = 0


class ProjectionResponse(_StrictModel):
    workspace_id: str
    name: str
    role: str
    lists: list[ListOut]
    tags: list[TagOut]
    members: list[MemberOut]
    tasks: list[TaskOut]
    completed_total: int
    completed_limit: int
    completed_offset: int
    server_seq: int


__all__ = [
    "DEFAULT_COMPLETED_LIMIT",
    "MAX_COMPLETED_LIMIT",
    "ListOut",
    "MemberOut",
    "ProjectionResponse",
    "SubtaskOut",
    "TagOut",
    "TaskOut",
]
