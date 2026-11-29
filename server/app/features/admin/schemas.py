"""管理员切片的请求/响应模型。"""

from __future__ import annotations

from typing import Literal

from pydantic import BaseModel, ConfigDict


class _StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid")


class AdminOverviewResponse(_StrictModel):
    users: dict[str, int]
    workspaces: dict[str, int]
    ops: dict[str, int]
    invites: dict[str, int]
    server: dict[str, str | int]


class AdminUserOut(_StrictModel):
    user_id: str
    username: str
    display_name: str
    email: str | None
    is_admin: bool
    disabled: bool
    created_at: str
    workspace_count: int


class AdminUserListResponse(_StrictModel):
    users: list[AdminUserOut]
    total: int


class PatchUserRequest(_StrictModel):
    is_admin: bool | None = None
    disabled: bool | None = None


class InviteOut(_StrictModel):
    code_id: str
    code: str
    kind: str
    created_at: str
    expires_at: str | None
    used_by: str | None
    used_by_name: str | None
    used_at: str | None
    revoked_at: str | None
    active: bool


class InviteListResponse(_StrictModel):
    invites: list[InviteOut]


class CreateInviteRequest(_StrictModel):
    kind: Literal["long", "short"] = "short"
