"""鉴权切片的请求模型。"""

from __future__ import annotations

from typing import Any, Literal

from pydantic import BaseModel, ConfigDict, Field


class _StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid")


class RegisterRequest(_StrictModel):
    username: str
    password: str
    email: str | None = None
    display_name: str | None = None
    device_id: str | None = None
    # 登录会话展示用：设备名（如电脑名、手机型号）与平台标识（windows/android/web）。
    device_name: str | None = None
    platform: str | None = None
    workspace_name: str | None = None
    # 邀请制注册：空库（无任何用户）时免码，其余情况必须提供。
    invite_code: str | None = None


class LoginRequest(_StrictModel):
    username: str
    password: str
    device_id: str | None = None
    device_name: str | None = None
    platform: str | None = None


class RefreshRequest(_StrictModel):
    refresh_token: str
    device_id: str | None = None
    retry_id: str | None = Field(default=None, pattern=r"^[0-9a-f]{32}$")


class LogoutRequest(_StrictModel):
    refresh_token: str


class TokenPair(_StrictModel):
    token_type: Literal["Bearer"] = "Bearer"  # noqa: S105 - 协议字段值，不是密钥
    access_token: str
    access_expires_at: int
    refresh_token: str
    refresh_expires_at: int


class UserOut(_StrictModel):
    user_id: str
    username: str
    display_name: str
    email: str | None
    created_at: str


class WorkspaceSummaryOut(_StrictModel):
    workspace_id: str
    name: str
    role: str
    member_count: int
    created_at: str


class RegisterResponse(_StrictModel):
    user: UserOut
    default_workspace_id: str
    tokens: TokenPair


class LoginResponse(_StrictModel):
    user: UserOut
    workspaces: list[WorkspaceSummaryOut]
    tokens: TokenPair


class RefreshResponse(_StrictModel):
    tokens: TokenPair


class MeResponse(_StrictModel):
    user: UserOut


class WorkspaceListResponse(_StrictModel):
    workspaces: list[WorkspaceSummaryOut]


class CapabilitiesResponse(_StrictModel):
    user_id: str
    username: str
    is_admin: bool
    disabled: bool


class SessionOut(_StrictModel):
    family_id: str
    device_id: str | None
    # 可读设备名与平台：登录时由客户端上报，旧会话回退到同名推送设备。
    device_name: str | None = None
    platform: str | None = None
    created_at: str
    last_used_at: str
    expires_at: str
    active: bool


class SessionListResponse(_StrictModel):
    sessions: list[SessionOut]


def as_dict(model: BaseModel) -> dict[str, Any]:
    return model.model_dump()
