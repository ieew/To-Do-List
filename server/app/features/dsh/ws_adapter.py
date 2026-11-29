"""把 Starlette 的 WebSocket 适配成 amqtt 的 Reader/Writer。

标准库 asyncio 的 StreamReader/StreamWriter 与 amqtt 的 ReaderAdapter/WriterAdapter
接口相近但不相同；这里实现最小适配，让内嵌 broker 可以直接处理一条 WS 连接。
MQTT over WebSocket 要求二进制帧，收到文本帧按协议错误处理（EOF）。
"""

from __future__ import annotations

import contextlib
from typing import Any

from amqtt.adapters import ReaderAdapter, WriterAdapter
from starlette.websockets import WebSocket

_READ_CHUNK = 4096


class StarletteReader(ReaderAdapter):
    def __init__(self, websocket: WebSocket) -> None:
        self._ws = websocket
        self._buffer = bytearray()
        self._eof = False

    async def read(self, n: int = -1) -> bytes:
        if not self._eof and (n < 0 or len(self._buffer) < n):
            await self._fill(n)
        if not self._buffer:
            return b""
        if n < 0:
            data = bytes(self._buffer)
            self._buffer.clear()
            return data
        data = bytes(self._buffer[:n])
        del self._buffer[:n]
        return data

    async def _fill(self, n: int) -> None:
        while not self._eof and (n < 0 or len(self._buffer) < n):
            try:
                message: dict[str, Any] = await self._ws.receive()
            except Exception:  # noqa: BLE001 - 已断开视为 EOF
                self._eof = True
                return
            kind = message.get("type")
            if kind == "websocket.disconnect":
                self._eof = True
                return
            payload = message.get("bytes")
            if payload is None:
                # 文本帧不符合 MQTT over WebSocket 约定，按协议错误断开。
                self._eof = True
                return
            self._buffer.extend(payload)

    def feed_eof(self) -> None:
        self._eof = True


class StarletteWriter(WriterAdapter):
    def __init__(self, websocket: WebSocket) -> None:
        self._ws = websocket
        self._buffer = bytearray()

    def write(self, data: bytes) -> None:
        self._buffer.extend(data)

    async def drain(self) -> None:
        if not self._buffer:
            return
        data = bytes(self._buffer)
        self._buffer.clear()
        try:
            await self._ws.send_bytes(data)
        except Exception as exc:  # noqa: BLE001 - 对端已断开
            raise ConnectionResetError("websocket 已断开") from exc

    def get_peer_info(self) -> tuple[str, int] | None:
        client = self._ws.client
        if client is None:
            return ("unknown", 0)
        return (client.host, client.port)

    def get_ssl_info(self) -> Any:
        return None

    async def close(self) -> None:
        with contextlib.suppress(Exception):
            await self._ws.close()
