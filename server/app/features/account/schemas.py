"""账号永久删除的请求/响应结构。"""

from __future__ import annotations

from pydantic import BaseModel, Field


class BlockedWorkspace(BaseModel):
    workspace_id: str
    name: str
    member_count: int


class DeleteCounts(BaseModel):
    tasks: int = 0
    lists: int = 0
    tags: int = 0


class DeletePreflightResponse(BaseModel):
    """删除前预览：能否删除、被什么挡住、会删掉多少。"""

    can_delete: bool
    blocked: list[BlockedWorkspace] = Field(default_factory=list)
    # 唯一管理员删不掉自己（删了面板就没人能进）。单独给一个字段，
    # 让界面能说清「为什么不能删」而不是只说「不能删」。
    last_admin: bool = False
    counts: DeleteCounts = Field(default_factory=DeleteCounts)
    owned_workspaces: int = 0
    shared_workspaces: int = 0


class DeletePrepareRequest(BaseModel):
    password: str = Field(min_length=1, max_length=128)


class DeletePrepareResponse(BaseModel):
    """密码校验通过后签发的一次性确认令牌。"""

    token: str
    expires_at: int
    summary: DeletePreflightResponse


class DeleteConfirmRequest(BaseModel):
    token: str = Field(min_length=1, max_length=128)


class DeleteResultResponse(BaseModel):
    owned_workspaces: int
    left_workspaces: int
    deleted_ops: int
    revoked_tokens: int
    revoked_devices: int
    revoked_apps: int
