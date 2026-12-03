"""Web 面板：管理/待办页面与旧 /dsh/ 页面跳转。

页面本身是静态文件（同源加载，不用配 CORS），所有数据请求都走 `/v1/*`。
"""

from __future__ import annotations

from pathlib import Path

from fastapi import APIRouter, FastAPI, Request
from fastapi.responses import FileResponse, RedirectResponse
from fastapi.staticfiles import StaticFiles

from app.core_domain.errors import AppError

STATIC_DIR = Path(__file__).with_name("static")
INDEX = STATIC_DIR / "index.html"

router = APIRouter(tags=["panel"])


def _index() -> FileResponse:
    if not INDEX.exists():
        # 部署漏了静态文件时给出明确原因，而不是 500
        raise AppError("not_implemented", message=f"缺少页面文件：{INDEX}")
    return FileResponse(INDEX, media_type="text/html; charset=utf-8")


@router.get("/", include_in_schema=False)
async def panel_index() -> FileResponse:
    return _index()


@router.get("/panel", include_in_schema=False)
@router.get("/panel/", include_in_schema=False)
@router.get("/panel/index.html", include_in_schema=False)
@router.get("/dsh", include_in_schema=False)
@router.get("/dsh/", include_in_schema=False)
@router.get("/dsh/index.html", include_in_schema=False)
async def legacy_panel(request: Request) -> RedirectResponse:
    query = request.url.query
    return RedirectResponse(url=f"/?{query}" if query else "/", status_code=302)


def mount_static(app: FastAPI) -> None:
    assets = StaticFiles(directory=str(STATIC_DIR))
    app.mount("/static", assets, name="panel-static")
    app.mount("/panel/static", assets, name="legacy-panel-static")
