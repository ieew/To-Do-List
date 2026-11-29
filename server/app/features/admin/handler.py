"""管理员的 HTTP 适配层。"""

from __future__ import annotations

from typing import Annotated

from fastapi import APIRouter, Depends, Query, Response, status

from app.api.deps import get_current_user, get_services
from app.features.admin import usecase
from app.features.admin.schemas import (
    AdminOverviewResponse,
    AdminUserListResponse,
    AdminUserOut,
    CreateInviteRequest,
    InviteListResponse,
    InviteOut,
    PatchUserRequest,
)
from app.services import Services

router = APIRouter(prefix="/admin", tags=["admin"])


@router.get("/overview", response_model=AdminOverviewResponse)
async def overview(
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.overview(services, user_id)


@router.get("/users", response_model=AdminUserListResponse)
async def list_users(
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
    q: str = Query(default="", max_length=64),
    limit: int = Query(default=50, ge=1, le=200),
    offset: int = Query(default=0, ge=0),
) -> dict:
    return await usecase.list_users(services, user_id, query=q, limit=limit, offset=offset)


@router.patch("/users/{target_id}", response_model=AdminUserOut)
async def patch_user(
    target_id: str,
    payload: PatchUserRequest,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.patch_user(services, user_id, target_id, payload)


@router.get("/invites", response_model=InviteListResponse)
async def list_invites(
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.list_invites(services, user_id)


@router.post("/invites", response_model=InviteOut, status_code=status.HTTP_201_CREATED)
async def create_invite(
    payload: CreateInviteRequest,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.create_invite(services, user_id, payload)


@router.delete("/invites/{code_id}", status_code=status.HTTP_204_NO_CONTENT)
async def revoke_invite(
    code_id: str,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> Response:
    await usecase.revoke_invite(services, user_id, code_id)
    return Response(status_code=status.HTTP_204_NO_CONTENT)
