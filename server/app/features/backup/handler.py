"""备份的 HTTP 适配层。"""

from __future__ import annotations

from pathlib import Path
from typing import Annotated

from fastapi import APIRouter, Depends, Header, HTTPException
from fastapi.responses import FileResponse
from starlette.background import BackgroundTask

from app.api.deps import get_current_user, get_services
from app.core_domain.errors import AppError
from app.features.backup import usecase
from app.infra.security import constant_time_equals, decode_access_token
from app.services import Services

router = APIRouter(tags=["backup"])


@router.get("/backup/export")
async def export_workspace(
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
    workspace_id: str,
) -> FileResponse:
    path, filename = await usecase.export_workspace(services, user_id, workspace_id)
    return FileResponse(
        path,
        media_type="application/zip",
        filename=filename,
        background=BackgroundTask(_cleanup, path),
    )


def _cleanup(path: Path) -> None:
    path.unlink(missing_ok=True)


@router.post("/admin/backup", status_code=201)
async def admin_backup(
    services: Annotated[Services, Depends(get_services)],
    x_admin_token: Annotated[str | None, Header()] = None,
    authorization: Annotated[str | None, Header()] = None,
) -> dict:
    # 两种入口：Web 面板的管理员 JWT（推荐），或运维脚本的 X-Admin-Token（兼容保留）。
    if authorization and authorization.lower().startswith("bearer "):
        token = authorization.split(" ", 1)[1].strip()
        try:
            user_id = decode_access_token(services.settings.jwt_secret, token)
        except AppError:
            user_id = None
        if user_id is not None:
            async with services.read.acquire() as conn:
                cursor = await conn.execute(
                    "SELECT is_admin, disabled FROM users WHERE user_id = ?", (user_id,)
                )
                row = await cursor.fetchone()
                await cursor.close()
            if row is None or int(row["is_admin"]) == 0 or int(row["disabled"]) != 0:
                raise AppError("forbidden")
            return await usecase.admin_backup(services)

    configured = services.settings.admin_token
    if not configured:
        # 未配置时隐藏接口存在性。
        raise HTTPException(status_code=404, detail="Not Found")
    if not x_admin_token or not constant_time_equals(x_admin_token, configured):
        raise AppError("forbidden")
    return await usecase.admin_backup(services)
