"""工作区能力开关的请求模型。"""

from __future__ import annotations

from pydantic import BaseModel, ConfigDict, Field


class _StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid")


class FeatureToggleRequest(_StrictModel):
    workspace_id: str = Field(min_length=1, max_length=64)
    feature_key: str = Field(min_length=1, max_length=64)
    enabled: bool = True
    strict: bool = False


__all__ = ["FeatureToggleRequest"]
