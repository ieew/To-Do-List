"""工作区能力协商依赖的端口。"""

from __future__ import annotations

from typing import Protocol

from app.db.read_pool import ReadPool


class ServicesPort(Protocol):
    read: ReadPool
