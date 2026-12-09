"""账号永久删除的 HTTP 适配层。

仅安卓端提供入口（Windows 端不给），但服务端接口本身与客户端无关。
"""

from __future__ import annotations

from typing import Annotated

from fastapi import APIRouter, Depends

from app.api.deps import get_current_user, get_services
from app.features.account import usecase
from app.features.account.schemas import (
    DeleteConfirmRequest,
    DeletePreflightResponse,
    DeletePrepareRequest,
    DeletePrepareResponse,
    DeleteResultResponse,
)
from app.services import Services

router = APIRouter(prefix="/account", tags=["account"])


@router.get("/delete/preflight", response_model=DeletePreflightResponse)
async def preflight(
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.preflight(services, user_id)


@router.post("/delete/prepare", response_model=DeletePrepareResponse)
async def prepare(
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
    payload: DeletePrepareRequest,
) -> dict:
    return await usecase.prepare(services, user_id, payload.password)


@router.post("/delete", response_model=DeleteResultResponse)
async def delete_account(
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
    payload: DeleteConfirmRequest,
) -> dict:
    return await usecase.delete_account(services, user_id, payload.token)
