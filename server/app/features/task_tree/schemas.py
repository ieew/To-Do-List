"""任务树命令的请求模型。"""

from __future__ import annotations

from typing import Literal

from pydantic import BaseModel, ConfigDict, Field


class _StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid")


class PromoteStepRequest(_StrictModel):
    workspace_id: str = Field(min_length=1, max_length=64)
    step_id: str = Field(min_length=1, max_length=64)
    command_id: str = Field(min_length=1, max_length=128)


class DeleteBranchRequest(_StrictModel):
    workspace_id: str = Field(min_length=1, max_length=64)
    mode: Literal["promote", "cascade"]
    command_id: str = Field(min_length=1, max_length=128)
    expected_child_ids: list[str] | None = None


__all__ = ["DeleteBranchRequest", "PromoteStepRequest"]
