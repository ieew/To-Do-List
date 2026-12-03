"""Web 面板的 MQTT over WebSocket 入口（同源、同端口二级路径）。

浏览器 WebSocket 握手通过后，把这条连接交给内嵌 amqtt broker 处理；
MQTT 层的鉴权仍由 `DshBrokerPlugin` 完成（username=device_id、password=ticket），
所以这里只做两件事：同源校验 + 连接数上限。
"""

from __future__ import annotations

import logging
from urllib.parse import urlsplit

from fastapi import APIRouter
from starlette.responses import Response
from starlette.websockets import WebSocket, WebSocketDisconnect

from app.features.dsh.broker import active_runtime
from app.features.dsh.ws_adapter import StarletteReader, StarletteWriter

logger = logging.getLogger("todo.panel")

router = APIRouter(tags=["panel"])


def _same_origin(origin: str | None, host: str | None) -> bool:
    """浏览器必须同源；没有 Origin 的客户端（本地测试工具）放行。"""
    if not origin:
        return True
    if not host:
        return False
    try:
        return urlsplit(origin).netloc.lower() == host.lower()
    except ValueError:
        return False


async def _deny(websocket: WebSocket, status_code: int, *, code: int = 1008) -> None:
    """握手阶段直接返回 HTTP 错误（不升级连接）。"""
    try:
        await websocket.send_denial_response(Response(status_code=status_code))
    except RuntimeError:
        await websocket.close(code=code)


@router.websocket("/mqtt")
@router.websocket("/panel/mqtt")
async def mqtt_over_websocket(websocket: WebSocket) -> None:
    if not _same_origin(websocket.headers.get("origin"), websocket.headers.get("host")):
        await _deny(websocket, 403)
        return

    runtime = active_runtime()
    if runtime is None or not runtime.can_accept_ws:
        await _deny(websocket, 503)
        return

    subprotocols = websocket.scope.get("subprotocols") or []
    await websocket.accept(subprotocol="mqtt" if "mqtt" in subprotocols else None)
    try:
        await runtime.attach_external(StarletteReader(websocket), StarletteWriter(websocket))
    except WebSocketDisconnect:
        pass
    except Exception:  # noqa: BLE001 - 单条连接异常不应影响其他面板用户
        logger.debug("面板 MQTT 连接异常结束", exc_info=True)
