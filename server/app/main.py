"""应用工厂：生命周期、异常映射、限流与路由注册。"""

from __future__ import annotations

import asyncio
import logging
from contextlib import asynccontextmanager
from typing import TYPE_CHECKING

from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse
from starlette.exceptions import HTTPException as StarletteHTTPException

from app.api.v1 import router as v1_router
from app.api.v2 import v2_router
from app.config import ServerSettings
from app.core_domain.errors import AppError, error_payload
from app.db.read_pool import ReadPool
from app.db.writer import WriterWorker
from app.features.panel.page import mount_static as mount_panel_static
from app.features.panel.page import router as panel_page_router
from app.features.panel.ws import router as panel_ws_router
from app.features.recurrence import usecase as recurrence_usecase
from app.infra.clock import now_ms
from app.infra.locking import ProcessLock
from app.infra.rate_limit import SlidingWindowLimiter
from app.services import Services

if TYPE_CHECKING:
    from app.features.dsh.broker import DshRuntime

logger = logging.getLogger("todo.server")


def _validation_details(exc: RequestValidationError) -> list[dict[str, str]]:
    details: list[dict[str, str]] = []
    for error in exc.errors()[:20]:
        location = ".".join(str(part) for part in error.get("loc", ()))
        details.append({"field": location, "reason": str(error.get("msg", "字段不合法"))})
    return details


async def _start_dsh_runtime(
    server_settings: ServerSettings, services: Services
) -> DshRuntime | None:
    """起内嵌 broker。失败只降级为纯 HTTP 通道，不拖垮待办主服务。"""
    if not server_settings.dsh_mqtt_enabled:
        logger.info("dsh 推送通道已关闭（TODO_SERVER_DSH_MQTT_ENABLED=false）")
        return None

    from app.features.dsh.broker import DshRuntime

    runtime = DshRuntime(settings=server_settings, services=services)
    try:
        await runtime.start()
    except Exception as exc:  # noqa: BLE001 - 通道不可用不应影响主服务
        logger.exception("dsh broker 启动失败，推送通道降级为纯 HTTP")
        runtime.mark_failed(exc)
        await runtime.stop()
    services.dsh = runtime
    return runtime


def create_app(settings: ServerSettings | None = None) -> FastAPI:
    server_settings = settings or ServerSettings()
    logging.basicConfig(
        level=getattr(logging, server_settings.log_level.upper(), logging.INFO),
        format="%(asctime)s %(levelname)s %(name)s %(message)s",
    )

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        server_settings.validate_for_startup()
        lock = ProcessLock(
            server_settings.db_path.with_suffix(server_settings.db_path.suffix + ".lock")
        )
        lock.acquire()
        writer = WriterWorker(server_settings.db_path)
        await writer.start(now_ms=now_ms())
        read_pool = ReadPool(server_settings.db_path, size=4)
        await read_pool.start()
        services = Services(
            settings=server_settings,
            writer=writer,
            read=read_pool,
            dsh_limiter=SlidingWindowLimiter(server_settings.dsh_push_rate),
            dsh_clip_limiter=SlidingWindowLimiter(server_settings.dsh_clip_rate),
            dsh_refresh_limiter=SlidingWindowLimiter(server_settings.dsh_device_refresh_rate),
        )
        app.state.services = services

        runtime = await _start_dsh_runtime(server_settings, services)
        # 管理员引导：空库由首个注册者自动成为管理员；已有数据时保证至少一个管理员。
        try:
            from app.features.auth import usecase as auth_usecase

            promoted = await auth_usecase.ensure_bootstrap_admin(services)
            if promoted:
                logger.warning(
                    "已自动提升管理员：%s（可用 TODO_SERVER_BOOTSTRAP_ADMIN 指定用户名）", promoted
                )
        except Exception:  # noqa: BLE001 - 引导失败不应拖垮启动
            logger.exception("管理员引导失败")
        # §4.1：首次升级后从 op_log 回填一次提醒索引（索引非空则跳过，重启幂等）。
        # 放在 runtime 之后：回填失败不应该阻止推送服务起来。
        try:
            from app.features.dsh import reminder as reminder_usecase

            await reminder_usecase.backfill_index(services)
        except Exception:  # noqa: BLE001 - 回填是优化，不能拖垮启动
            logger.exception("提醒索引回填失败（提醒会退回全表扫描）")
        # 分类与标签体系升级：把与系统级分类同名的旧标签自动合并到分类（每个工作区一次）。
        try:
            from app.features.labels import migrate as labels_migrate

            migrated = await labels_migrate.migrate_legacy_labels(services)
            if migrated:
                logger.info("分类/标签合并迁移完成：%s 个工作区", migrated)
        except Exception:  # noqa: BLE001 - 迁移失败不应拖垮启动
            logger.exception("分类/标签合并迁移失败")
        # 兜底分类：把旧版删除清单后遗留的孤儿任务转入「全部」，避免投影丢弃。
        try:
            from app.features.labels import fallback_migrate

            migrated = await fallback_migrate.migrate_fallback_categories(services)
            if migrated:
                logger.info("兜底分类迁移完成：%s 个工作区", migrated)
        except Exception:  # noqa: BLE001 - 迁移失败不应拖垮启动
            logger.exception("兜底分类迁移失败")
        # 重演调度器：只认服务器执行的计划；停机时先停调度（随 background 取消）。
        if server_settings.recurrence_scheduler_enabled:
            scheduler_task = asyncio.create_task(
                recurrence_usecase.run_scheduler(
                    services, interval_s=server_settings.recurrence_interval_s
                )
            )
            services.background.add(scheduler_task)
            scheduler_task.add_done_callback(services.background.discard)
            logger.info(
                "重演调度器已启动：每 %.1f 秒扫描一次", server_settings.recurrence_interval_s
            )
        logger.info("服务端已启动：db=%s", server_settings.db_path)
        try:
            yield
        finally:
            for task in list(services.background):
                task.cancel()
            if runtime is not None:
                await runtime.stop()
            await writer.stop()
            await read_pool.close()
            lock.release()
            logger.info("服务端已停止")

    app = FastAPI(
        title="待办清单同步服务端",
        version="0.1.0",
        lifespan=lifespan,
        docs_url="/docs",
        openapi_url="/openapi.json",
    )

    limiter = SlidingWindowLimiter(server_settings.auth_rate_limit)
    app.state.limiter = limiter

    if server_settings.allowed_cors_origins:
        app.add_middleware(
            CORSMiddleware,
            allow_origins=server_settings.allowed_cors_origins,
            allow_methods=["*"],
            allow_headers=["*"],
        )

    @app.middleware("http")
    async def body_limit(request: Request, call_next):
        if request.method in {"POST", "PATCH", "PUT"}:
            raw_length = request.headers.get("content-length")
            if raw_length and raw_length.isdigit():
                if int(raw_length) > server_settings.max_body_bytes:
                    return JSONResponse(
                        status_code=413,
                        content={"error": error_payload("payload_too_large")},
                    )
        return await call_next(request)

    @app.middleware("http")
    async def rate_limit(request: Request, call_next):
        if request.url.path.startswith("/v1/auth/"):
            client = request.client.host if request.client else "unknown"
            if not await limiter.allow(client):
                return JSONResponse(
                    status_code=429,
                    content={"error": error_payload("rate_limited")},
                    headers={"Retry-After": "60"},
                )
        return await call_next(request)

    @app.exception_handler(AppError)
    async def app_error_handler(_request: Request, exc: AppError) -> JSONResponse:
        return JSONResponse(status_code=exc.status, content={"error": exc.payload()})

    @app.exception_handler(RequestValidationError)
    async def validation_handler(request: Request, exc: RequestValidationError) -> JSONResponse:
        code = (
            "invalid_op_envelope" if request.url.path.endswith("/sync/push") else "invalid_request"
        )
        return JSONResponse(
            status_code=400,
            content={"error": error_payload(code, details=_validation_details(exc))},
        )

    @app.exception_handler(StarletteHTTPException)
    async def http_error_handler(_request: Request, exc: StarletteHTTPException) -> JSONResponse:
        message = "接口不存在" if exc.status_code == 404 else str(exc.detail)
        return JSONResponse(
            status_code=exc.status_code,
            content={"error": error_payload("invalid_request", message=message)},
        )

    @app.exception_handler(Exception)
    async def unhandled_handler(_request: Request, exc: Exception) -> JSONResponse:
        logger.exception("未处理异常: %s", exc)
        return JSONResponse(status_code=500, content={"error": error_payload("internal_error")})

    app.include_router(v1_router)
    app.include_router(v2_router)
    # Web 面板（/）：静态页面 + 旧入口跳转
    app.include_router(panel_page_router)
    mount_panel_static(app)
    # Web 面板的 MQTT over WebSocket 桥（/mqtt），同源、同端口
    app.include_router(panel_ws_router)
    return app


app = create_app()
