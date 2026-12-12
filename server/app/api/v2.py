"""v2 路由：与 v1 行为等价，但强制客户端声明协议版本。

v1 继续保留逐条 op 语义（兼容旧客户端）；v2 是后续协议演进的入口，
新客户端必须显式声明 `X-Protocol-Version`，服务端据此判断能力边界。
"""

from __future__ import annotations

from typing import Annotated

from fastapi import APIRouter, Depends, Header, Query
from fastapi.responses import JSONResponse

from app.api.deps import get_current_user, get_services
from app.core_domain.errors import AppError
from app.features.sync_pull import usecase as pull_usecase
from app.features.sync_push import usecase as push_usecase
from app.features.sync_push.schemas import PushRequest
from app.services import Services

v2_router = APIRouter(prefix="/v2", tags=["sync-v2"])


@v2_router.post("/sync/push")
async def push(
    payload: PushRequest,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
    x_protocol_version: Annotated[str | None, Header(alias="X-Protocol-Version")] = None,
) -> JSONResponse:
    if not x_protocol_version:
        raise AppError("invalid_request", message="v2 接口必须声明 X-Protocol-Version")
    status_code, body = await push_usecase.push(
        services, user_id, payload, protocol_version=x_protocol_version
    )
    return JSONResponse(status_code=status_code, content=body)


@v2_router.get("/sync/pull")
async def pull(
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
    workspace_id: str | None = None,
    since_seq: int = Query(0, ge=0),
    limit: int = Query(200, ge=1, le=1000),
) -> dict:
    return await pull_usecase.pull(
        services,
        user_id,
        workspace_id=workspace_id,
        since_seq=since_seq,
        limit=limit,
    )
