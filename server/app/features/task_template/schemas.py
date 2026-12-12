"""任务模板的请求模型。"""

from __future__ import annotations

from typing import Any, Literal

from pydantic import BaseModel, ConfigDict, Field


class _StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid")


class TemplateSaveRequest(_StrictModel):
    workspace_id: str = Field(min_length=1, max_length=64)
    template_id: str | None = Field(default=None, max_length=64)
    name: str = Field(min_length=1, max_length=60)
    definition: dict[str, Any]
    command_id: str = Field(min_length=1, max_length=128)
    expected_revision: int | None = Field(default=None, ge=1)


class TemplateCopyRequest(_StrictModel):
    workspace_id: str = Field(min_length=1, max_length=64)
    command_id: str = Field(min_length=1, max_length=128)
    name: str | None = Field(default=None, min_length=1, max_length=60)


class InstanceOverrides(_StrictModel):
    """本次实例化的临时调整：只作用于这一棵树，不写回模板。"""

    title: str | None = Field(default=None, min_length=1, max_length=500)
    notes: str | None = Field(default=None, max_length=20_000)
    priority: Literal["high", "mid", "low"] | None = None
    # 本次不包含的节点（连同其子树）。
    skip_node_ids: list[str] = Field(default_factory=list, max_length=200)
    # 本次关闭的分支（仍会生成，可之后启用）。
    deactivate_node_ids: list[str] = Field(default_factory=list, max_length=200)
    activate_node_ids: list[str] = Field(default_factory=list, max_length=200)


class TemplateInstantiateRequest(_StrictModel):
    workspace_id: str = Field(min_length=1, max_length=64)
    list_id: str = Field(min_length=1, max_length=64)
    command_id: str = Field(min_length=1, max_length=128)
    reference_ms: int | None = Field(default=None, ge=0)
    activate: bool = True
    overrides: InstanceOverrides | None = None


__all__ = ["InstanceOverrides", "TemplateInstantiateRequest", "TemplateSaveRequest"]
