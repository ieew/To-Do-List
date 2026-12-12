"""重演计划的请求模型。"""

from __future__ import annotations

from typing import Any, Literal

from pydantic import BaseModel, ConfigDict, Field


class _StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid")


class PlanCreateRequest(_StrictModel):
    workspace_id: str = Field(min_length=1, max_length=64)
    name: str = Field(min_length=1, max_length=60)
    source_kind: Literal["template", "snapshot", "inline"]
    source_id: str | None = Field(default=None, max_length=64)
    list_id: str = Field(min_length=1, max_length=64)
    mount_task_id: str | None = Field(default=None, max_length=64)
    trigger: Literal["manual", "cron"] = "manual"
    cron: str | None = Field(default=None, max_length=128)
    timezone: str | None = Field(default=None, max_length=64)
    count_limit: int | None = Field(default=None, ge=1)
    until_at: str | None = Field(default=None, max_length=64)
    skip_if_running: bool = False
    definition: dict[str, Any] | None = None
    executor_kind: Literal["server", "device"] = "server"
    executor_id: str | None = Field(default=None, max_length=64)
    command_id: str = Field(min_length=1, max_length=128)


class SchedulePreviewRequest(_StrictModel):
    workspace_id: str = Field(min_length=1, max_length=64)
    cron: str = Field(min_length=1, max_length=128)
    timezone: str = Field(min_length=1, max_length=64)
    until_at: str | None = Field(default=None, max_length=64)
    count_limit: int | None = Field(default=None, ge=0)


class PlanUpdateRequest(_StrictModel):
    workspace_id: str = Field(min_length=1, max_length=64)
    expected_revision: int = Field(ge=1)
    name: str | None = Field(default=None, min_length=1, max_length=60)
    source_kind: Literal["template", "snapshot", "inline"] | None = None
    source_id: str | None = Field(default=None, max_length=64)
    list_id: str | None = Field(default=None, min_length=1, max_length=64)
    mount_task_id: str | None = Field(default=None, max_length=64)
    trigger: Literal["manual", "cron"] | None = None
    cron: str | None = Field(default=None, max_length=128)
    timezone: str | None = Field(default=None, max_length=64)
    count_limit: int | None = Field(default=None, ge=1)
    until_at: str | None = Field(default=None, max_length=64)
    skip_if_running: bool | None = None
    definition: dict[str, Any] | None = None
    executor_kind: Literal["server", "device"] | None = None
    executor_id: str | None = Field(default=None, max_length=64)


class PlanStatusRequest(_StrictModel):
    workspace_id: str = Field(min_length=1, max_length=64)
    action: Literal["pause", "resume", "ack_pause"]


class PlanQuotaRequest(_StrictModel):
    workspace_id: str = Field(min_length=1, max_length=64)
    extra: int = Field(ge=1, le=10_000)
    resume: bool = False


class PlanExecutorRequest(_StrictModel):
    workspace_id: str = Field(min_length=1, max_length=64)
    action: Literal["request", "confirm", "abort"]
    executor_kind: Literal["server", "device"] = "server"
    executor_id: str | None = Field(default=None, max_length=64)


class DeviceRunRequest(_StrictModel):
    workspace_id: str = Field(min_length=1, max_length=64)
    trigger_kind: Literal["manual", "cron"] = "cron"
    trigger_key: str = Field(min_length=1, max_length=128)
    # 设备离线生成的候选：节点定义、来源修订与「模板内 node_id → 本地 ID」映射。
    candidates: dict[str, Any] | None = None
    candidate_revision: float | None = None
    id_map: dict[str, str] | None = None


class PlanRunRequest(_StrictModel):
    workspace_id: str = Field(min_length=1, max_length=64)
    request_id: str = Field(min_length=1, max_length=128)


__all__ = [
    "DeviceRunRequest",
    "PlanCreateRequest",
    "PlanExecutorRequest",
    "PlanQuotaRequest",
    "PlanRunRequest",
    "PlanStatusRequest",
    "PlanUpdateRequest",
    "SchedulePreviewRequest",
]
