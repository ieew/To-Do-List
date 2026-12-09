"""dsh 推送通道的 HTTP 适配层（`/v1/dsh/*`）。

鉴权有两套：
- 登录用户：`Authorization: Bearer <access_token>`
- 设备票据：`X-Dsh-Device-Id: <device_id>` + `X-Dsh-Ticket: <ticket>`（只用于 pull/ack）
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Annotated, Literal

from fastapi import APIRouter, Depends, Header, Query, Request, status

from app.api.deps import get_current_user, get_services
from app.core_domain.errors import AppError
from app.features.dsh import apps as dsh_apps
from app.features.dsh import usecase
from app.features.dsh.schemas import (
    AckRequest,
    AppCreateRequest,
    AppRenameRequest,
    ClipRequest,
    CredentialRefreshRequest,
    PushRequest,
    RegisterDeviceRequest,
)
from app.features.dsh.ticket import verify_ticket
from app.infra.clock import now_ms
from app.infra.security import constant_time_equals, decode_access_token
from app.services import Services

router = APIRouter(prefix="/dsh", tags=["dsh"])


@dataclass(frozen=True, slots=True)
class _Identity:
    user_id: str
    device_id: str | None
    scope: Literal["user", "device", "app"]
    app_scope: str | None = None


def _device_identity(services: Services, device_id: str, ticket: str) -> _Identity:
    """校验设备票据并还原身份。票据无效/过期一律 unauthorized，不区分具体原因。"""
    claims = verify_ticket(
        services.settings.jwt_secret,
        device_id=device_id,
        ticket=ticket,
        now_ms=now_ms(),
    )
    if claims is None:
        raise AppError("unauthorized", message="设备票据无效或已过期，请重新注册设备")
    return _Identity(user_id=claims.user_id, device_id=claims.device_id, scope="device")


async def get_dsh_identity(
    request: Request,
    x_dsh_device_id: Annotated[str | None, Header()] = None,
    x_dsh_ticket: Annotated[str | None, Header()] = None,
    authorization: Annotated[str | None, Header()] = None,
) -> _Identity:
    services = request.app.state.services
    if x_dsh_ticket and x_dsh_device_id:
        return _device_identity(services, x_dsh_device_id, x_dsh_ticket)
    if authorization and authorization.lower().startswith("bearer "):
        token = authorization.split(" ", 1)[1].strip()
        if token:
            try:
                return _Identity(
                    user_id=decode_access_token(services.settings.jwt_secret, token),
                    device_id=None,
                    scope="user",
                )
            except AppError:
                pass
            # 长期应用令牌（dshapp_*）也可以发剪贴板，但只能按自身的 scope 使用。
            found = await dsh_apps.resolve_scoped(services, token)
            if found is not None:
                return _Identity(
                    user_id=found[0], device_id=None, scope="app", app_scope=found[1]
                )
    raise AppError("unauthorized")


Identity = Annotated[_Identity, Depends(get_dsh_identity)]
CurrentUser = Annotated[str, Depends(get_current_user)]
Container = Annotated[Services, Depends(get_services)]


# ---------------------------------------------------------------- 设备


@router.post("/devices/register", status_code=status.HTTP_201_CREATED)
async def register_device(
    payload: RegisterDeviceRequest,
    services: Container,
    user_id: CurrentUser,
) -> dict:
    return await usecase.register_device(services, user_id, payload)


@router.get("/devices")
async def list_devices(services: Container, user_id: CurrentUser) -> dict:
    return await usecase.list_devices(services, user_id)


@router.post("/devices/{device_id}/revoke")
async def revoke_device(device_id: str, services: Container, user_id: CurrentUser) -> dict:
    return await usecase.revoke_device(services, user_id, device_id)


@router.post("/devices/{device_id}/credential", status_code=status.HTTP_201_CREATED)
async def issue_credential(device_id: str, services: Container, user_id: CurrentUser) -> dict:
    """账号侧为设备签发凭证：输入法插件用它自主续期，不需要保存账号密码。"""
    return await usecase.issue_credential(services, user_id, device_id)


@router.post("/devices/refresh")
async def refresh_device(payload: CredentialRefreshRequest, services: Container) -> dict:
    """设备侧自助续期：只校验 device_id + credential，不读 Authorization。"""
    return await usecase.refresh_device(services, payload)


# ---------------------------------------------------------------- 投递 / 拉取 / 确认


@router.post("/push")
async def push(
    payload: PushRequest,
    request: Request,
    services: Container,
    authorization: Annotated[str | None, Header()] = None,
    x_admin_token: Annotated[str | None, Header()] = None,
) -> dict:
    admin_token = services.settings.admin_token
    is_admin = bool(
        admin_token and x_admin_token and constant_time_equals(x_admin_token, admin_token)
    )
    app_authed = False
    if is_admin:
        if not payload.user_id:
            raise AppError("invalid_request", message="admin 推送必须指定 user_id")
        user_id = payload.user_id
    else:
        if not authorization or not authorization.lower().startswith("bearer "):
            raise AppError("unauthorized")
        token = authorization.split(" ")[-1].strip()
        if not token:
            raise AppError("unauthorized")
        # 应用长期凭证（§13 Q4）：持 token 即可代表所属用户推送。
        # 先于 JWT 解析尝试，因为 dshapp_* 不是 JWT；不设配额，即推即达。
        app_found = await dsh_apps.resolve_scoped(services, token)
        if app_found is not None:
            app_authed = True
            await dsh_apps.touch(services, token)
            user_id, app_scope = app_found
            needed = "clipboard" if payload.kind == "clip" else "notify"
            if app_scope not in {"both", needed}:
                raise AppError("forbidden", message="该令牌没有执行此操作的权限")
        else:
            user_id = decode_access_token(services.settings.jwt_secret, token)
        if payload.user_id and payload.user_id != user_id:
            raise AppError("forbidden")
    return await usecase.push(
        services, user_id=user_id, payload=payload, skip_rate_limit=app_authed
    )


@router.post("/clip")
async def clip(
    payload: ClipRequest,
    services: Container,
    identity: Identity,
) -> dict:
    # 设备票据：来源就是票据里的设备，显式 device_id 只是它的副本。
    # 登录用户：device_id 是**目标**设备（对端 CLI/网页要发给某台手机），不是来源。
    # 应用令牌：只能按 scope 发剪贴板，没有来源设备。
    if identity.scope == "app" and identity.app_scope not in {"both", "clipboard"}:
        raise AppError("forbidden", message="该令牌没有执行此操作的权限")
    source = identity.device_id
    if source:
        if payload.device_id and payload.device_id != source:
            raise AppError("forbidden")
        payload.device_id = source
    return await usecase.clip(
        services, user_id=identity.user_id, payload=payload, exclude_device_id=source
    )


@router.get("/pull")
async def pull(
    services: Container,
    identity: Identity,
    device_id: str | None = None,
    since: int = Query(0, ge=0),
    limit: int = Query(100, ge=1, le=500),
) -> dict:
    target = _resolve_device(identity, device_id)
    return await usecase.pull(
        services,
        user_id=identity.user_id,
        device_id=target,
        since_seq=since,
        limit=limit,
    )


@router.post("/ack")
async def ack(
    payload: AckRequest,
    services: Container,
    identity: Identity,
) -> dict:
    target = _resolve_device(identity, payload.device_id)
    return await usecase.ack(
        services, user_id=identity.user_id, device_id=target, seqs=sorted(set(payload.seqs))
    )


def _resolve_device(identity: _Identity, requested: str | None) -> str:
    target = identity.device_id or requested
    if not target:
        raise AppError("invalid_request", message="缺少 device_id")
    if identity.device_id and requested and requested != identity.device_id:
        raise AppError("forbidden")
    return target


# ---------------------------------------------------------------- 状态


@router.get("/state")
async def state(services: Container, user_id: CurrentUser) -> dict:
    return await usecase.state(services, user_id)


@router.get("/metrics")
async def metrics(services: Container, user_id: CurrentUser) -> dict:
    return await usecase.metrics(services, user_id)


# ---------------------------------------------------------------- 应用凭证


@router.post("/apps", status_code=status.HTTP_201_CREATED)
async def create_app(
    payload: AppCreateRequest, services: Container, user_id: CurrentUser
) -> dict:
    """创建长期推送凭证。明文 token **只在这一次响应里出现**，之后只能撤销重建。"""
    return await dsh_apps.create(
        services, user_id=user_id, name=payload.name, scope=payload.scope
    )


@router.get("/apps")
async def list_apps(services: Container, user_id: CurrentUser) -> dict:
    return {"apps": await dsh_apps.list_for_user(services, user_id)}


@router.patch("/apps/{app_id}")
async def rename_app(
    app_id: str, payload: AppRenameRequest, services: Container, user_id: CurrentUser
) -> dict:
    result = await dsh_apps.rename(services, user_id=user_id, app_id=app_id, name=payload.name)
    if result is None:
        raise AppError("not_found", message="应用不存在或已撤销")
    return result


@router.delete("/apps/{app_id}")
async def revoke_app(app_id: str, services: Container, user_id: CurrentUser) -> dict:
    ok = await dsh_apps.revoke(services, user_id=user_id, app_id=app_id)
    if not ok:
        raise AppError("not_found", message="应用不存在或已撤销")
    return {"revoked": True, "app_id": app_id}
