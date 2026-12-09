"""鉴权切片的 HTTP 适配层。"""

from __future__ import annotations

from typing import Annotated

from fastapi import APIRouter, Depends, Response, status
from fastapi.responses import JSONResponse

from app.api.deps import get_current_user, get_services
from app.features.auth import reauth, reauth_cloud, usecase
from app.features.auth.reauth_schemas import (
    CloudActivate,
    CloudPage,
    CloudStart,
    MergeRequest,
    ResolveRequest,
)
from app.features.auth.schemas import (
    CapabilitiesResponse,
    LoginRequest,
    LoginResponse,
    LogoutRequest,
    MeResponse,
    RefreshRequest,
    RefreshResponse,
    RegisterRequest,
    RegisterResponse,
    SessionListResponse,
    WorkspaceListResponse,
)
from app.services import Services

router = APIRouter(prefix="/auth", tags=["auth"])
workspaces_router = APIRouter(tags=["workspace"])


@router.post("/register", response_model=RegisterResponse, status_code=status.HTTP_201_CREATED)
async def register(
    payload: RegisterRequest,
    services: Annotated[Services, Depends(get_services)],
) -> dict:
    return await usecase.register(services, payload)


@router.post("/login", response_model=LoginResponse)
async def login(
    payload: LoginRequest,
    services: Annotated[Services, Depends(get_services)],
) -> dict:
    return await usecase.login(services, payload)


_SERVICES = Annotated[Services, Depends(get_services)]
_NO_STORE = {"Cache-Control": "no-store"}


@router.post("/reauth")
async def start_reauth(payload: MergeRequest, services: _SERVICES) -> JSONResponse:
    code, result = await reauth.start_merge(services, payload)
    return JSONResponse(result, status_code=code, headers=_NO_STORE)


@router.post("/reauth/resolve")
async def resolve_reauth(payload: ResolveRequest, services: _SERVICES) -> JSONResponse:
    code, result = await reauth.resolve(services, payload)
    return JSONResponse(result, status_code=code, headers=_NO_STORE)


@router.post("/reauth/cloud")
async def cloud_reauth(payload: CloudStart | CloudPage, services: _SERVICES) -> JSONResponse:
    if isinstance(payload, CloudStart):
        result = await reauth_cloud.start(services, payload)
    else:
        result = await reauth_cloud.page(services, payload)
    return JSONResponse(result, headers=_NO_STORE)


@router.post("/reauth/cloud/activate")
async def activate_cloud_reauth(payload: CloudActivate, services: _SERVICES) -> JSONResponse:
    return JSONResponse(await reauth_cloud.activate(services, payload), headers=_NO_STORE)


@router.post("/refresh", response_model=RefreshResponse)
async def refresh(
    payload: RefreshRequest,
    services: Annotated[Services, Depends(get_services)],
) -> dict:
    return await usecase.refresh(services, payload)


@router.post("/logout", status_code=status.HTTP_204_NO_CONTENT)
async def logout(
    payload: LogoutRequest,
    services: Annotated[Services, Depends(get_services)],
) -> Response:
    await usecase.logout(services, RefreshRequest(refresh_token=payload.refresh_token))
    return Response(status_code=status.HTTP_204_NO_CONTENT)


@router.get("/me", response_model=MeResponse)
async def me(
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.me(services, user_id)


@workspaces_router.get("/workspaces", response_model=WorkspaceListResponse)
async def list_workspaces(
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.workspaces(services, user_id)


@router.get("/capabilities", response_model=CapabilitiesResponse)
async def capabilities(
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.capabilities(services, user_id)


@router.get("/sessions", response_model=SessionListResponse)
async def sessions(
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.sessions(services, user_id)


@router.delete("/sessions/{family_id}", status_code=status.HTTP_204_NO_CONTENT)
async def revoke_session(
    family_id: str,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> Response:
    await usecase.revoke_session(services, user_id, family_id)
    return Response(status_code=status.HTTP_204_NO_CONTENT)
