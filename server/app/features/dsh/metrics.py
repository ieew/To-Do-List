"""dsh 通道的进程内指标（§4.6）。

刻意不做持久化：这些是「现在系统跑得怎么样」的观测值，不是业务数据。
重启后从 0 开始反而更清楚——混进历史累计数会看不出当前状态的恶化。
需要长期趋势时用 §4.6 的审计字段（source_kind/source_ref）在 DB 里查。
"""

from __future__ import annotations

import time
from collections import deque
from typing import Any

# 时延采样窗口：1024 条足够算 p50/p95/p99，也不至于占内存。
_LATENCY_WINDOW = 1024

# 按设备统计的维度上限：设备表本来就不大，但 /metrics 是公开给运维轮询的，
# 不能让一个长期不清理的实例把内存撑大。
_MAX_DEVICES = 200
#: 广播（没指定 device_id）的计数落在这一档。
BROADCAST = "-"


class DshMetrics:
    def __init__(self) -> None:
        self.push_total = 0
        self.push_duplicate = 0
        self.push_rejected = 0
        self.pull_total = 0
        self.pull_empty = 0
        self.reminder_sweeps = 0
        self.reminder_fired = 0
        self.last_sweep_ms = 0.0
        self._latencies: deque[int] = deque(maxlen=_LATENCY_WINDOW)
        self._by_device: dict[str, dict[str, int]] = {}

    # ------------------------------------------------------------ 计数

    def _dev(self, device_id: str | None) -> dict[str, int] | None:
        """取某个设备的计数桶；超过上限后不再新增（已有设备照常累加）。"""
        key = device_id or BROADCAST
        slot = self._by_device.get(key)
        if slot is None:
            if len(self._by_device) >= _MAX_DEVICES:
                return None
            slot = {"push": 0, "push_duplicate": 0, "push_rejected": 0, "pull": 0, "pull_empty": 0}
            self._by_device[key] = slot
        return slot

    def note_push(self, *, duplicate: bool, device_id: str | None = None) -> None:
        self.push_total += 1
        if duplicate:
            self.push_duplicate += 1
        slot = self._dev(device_id)
        if slot is not None:
            slot["push"] += 1
            if duplicate:
                slot["push_duplicate"] += 1

    def note_push_rejected(self, *, device_id: str | None = None) -> None:
        self.push_rejected += 1
        slot = self._dev(device_id)
        if slot is not None:
            slot["push_rejected"] += 1

    def note_pull(self, *, empty: bool, device_id: str | None = None) -> None:
        self.pull_total += 1
        if empty:
            self.pull_empty += 1
        slot = self._dev(device_id)
        if slot is not None:
            slot["pull"] += 1
            if empty:
                slot["pull_empty"] += 1

    def note_ack(self, latencies_ms: list[int]) -> None:
        for ms in latencies_ms:
            if ms >= 0:
                self._latencies.append(ms)

    def note_sweep(self, *, fired: int, elapsed_ms: float) -> None:
        self.reminder_sweeps += 1
        self.reminder_fired += fired
        self.last_sweep_ms = round(elapsed_ms, 3)

    # ------------------------------------------------------------ 读

    def latency_percentiles(self) -> dict[str, int]:
        if not self._latencies:
            return {"p50": 0, "p95": 0, "p99": 0, "samples": 0}

        def pick(p: float) -> int:
            ordered = sorted(self._latencies)
            idx = min(len(ordered) - 1, max(0, int(round(p * (len(ordered) - 1)))))
            return int(ordered[idx])

        return {
            "p50": pick(0.50),
            "p95": pick(0.95),
            "p99": pick(0.99),
            "samples": len(self._latencies),
        }

    def snapshot(self) -> dict[str, Any]:
        return {
            "push_total": self.push_total,
            "push_duplicate": self.push_duplicate,
            "push_rejected": self.push_rejected,
            "pull_total": self.pull_total,
            "pull_empty": self.pull_empty,
            "deliver_latency_ms": self.latency_percentiles(),
            "reminders": {
                "sweeps": self.reminder_sweeps,
                "fired": self.reminder_fired,
                "last_sweep_ms": self.last_sweep_ms,
            },
            # §4.6 追加：按设备拆开看，才能回答「是哪一端在空转」。
            "by_device": {
                key: dict(slot) for key, slot in sorted(self._by_device.items())
            },
        }


#: 进程级单例。测试之间要 reset（见 tests/conftest 或各用例内）。
METRICS = DshMetrics()


def reset() -> None:
    """测试用：把计数清零（单例跨用例共享）。

    调用方必须通过模块属性访问（`metrics.METRICS.xxx`），
    不要 `from .metrics import METRICS`——那样替换不会生效。
    """
    global METRICS
    METRICS = DshMetrics()
