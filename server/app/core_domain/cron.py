"""五段式 Cron 解析与下一次触发计算（纯函数，不读系统时钟）。

规则对齐实施手册 4.2 节：

- 五段 `minute hour day-of-month month day-of-week`，分钟粒度，支持整数、`*`、
  枚举、范围与步进。
- 日和星期同时受限时采用 crontab 的「或」语义；星期日 `0` 与 `7` 等价。
- 按计划指定的 IANA 时区求候选，返回值统一为 UTC。
- 夏令时跳过的本地分钟不生成；重复的本地分钟只用第一次（`fold=0`）对应的 UTC。
- 恢复点、截止时刻等边界由调用方传入并比较，域层不读系统时间。
"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

MAX_SEARCH_DAYS = 366 * 5


class CronError(ValueError):
    """非法 Cron 规则或未知时区。"""


@dataclass(frozen=True, slots=True)
class CronSpec:
    minutes: tuple[int, ...]
    hours: tuple[int, ...]
    days_of_month: tuple[int, ...] | None
    months: tuple[int, ...] | None
    days_of_week: tuple[int, ...] | None

    @property
    def dom_restricted(self) -> bool:
        return self.days_of_month is not None

    @property
    def dow_restricted(self) -> bool:
        return self.days_of_week is not None


def _is_integer(value: str) -> bool:
    return value.isascii() and value.isdecimal()


def _parse_field(raw: str, *, low: int, high: int, name: str) -> tuple[int, ...] | None:
    """解析单个字段；返回 None 表示 `*`（不受限）。"""
    raw = raw.strip()
    if not raw:
        raise CronError(f"{name} 字段不能为空")
    if raw == "*":
        return None
    values: set[int] = set()
    for part in raw.split(","):
        part = part.strip()
        if not part:
            raise CronError(f"{name} 字段含空项")
        step = 1
        if "/" in part:
            base, _, step_raw = part.partition("/")
            if not _is_integer(step_raw) or int(step_raw) <= 0:
                raise CronError(f"{name} 字段的步进必须是正整数")
            step = int(step_raw)
            part = base
        if part == "*":
            start, end = low, high
        elif "-" in part:
            start_raw, _, end_raw = part.partition("-")
            if not (_is_integer(start_raw) and _is_integer(end_raw)):
                raise CronError(f"{name} 字段的范围必须是整数")
            start, end = int(start_raw), int(end_raw)
        else:
            if not _is_integer(part):
                raise CronError(f"{name} 字段必须是整数、星号、枚举、范围或步进")
            start = end = int(part)
        if start > end:
            raise CronError(f"{name} 字段的范围起点不能大于终点")
        if start < low or end > high:
            raise CronError(f"{name} 字段超出取值范围 {low}-{high}")
        values.update(range(start, end + 1, step))
    if not values:
        raise CronError(f"{name} 字段没有有效取值")
    return tuple(sorted(values))


def parse_cron(expression: str) -> CronSpec:
    """解析五段式 Cron；非法规则抛 `CronError`。"""
    parts = expression.split()
    if len(parts) != 5:
        raise CronError("Cron 必须是五段式：分 时 日 月 星期")
    minutes = _parse_field(parts[0], low=0, high=59, name="分钟")
    hours = _parse_field(parts[1], low=0, high=23, name="小时")
    days_of_month = _parse_field(parts[2], low=1, high=31, name="日")
    months = _parse_field(parts[3], low=1, high=12, name="月")
    days_of_week_raw = _parse_field(parts[4], low=0, high=7, name="星期")
    days_of_week: tuple[int, ...] | None = None
    if days_of_week_raw is not None:
        # 星期日 0 与 7 等价。
        days_of_week = tuple(sorted({value % 7 for value in days_of_week_raw}))
    return CronSpec(
        minutes=minutes if minutes is not None else tuple(range(60)),
        hours=hours if hours is not None else tuple(range(24)),
        days_of_month=days_of_month,
        months=months,
        days_of_week=days_of_week,
    )


def load_timezone(name: str) -> ZoneInfo:
    """加载 IANA 时区；未知时区抛 `CronError`。"""
    try:
        return ZoneInfo(name)
    except (ZoneInfoNotFoundError, ValueError) as error:  # noqa: B904 - 统一映射为领域错误
        raise CronError(f"未知时区 {name}") from error


def _date_matches(spec: CronSpec, day: datetime) -> bool:
    if spec.months is not None and day.month not in spec.months:
        return False
    if spec.dom_restricted and spec.dow_restricted:
        # 日和星期同时受限：常见 crontab 的「或」语义。
        return day.day in spec.days_of_month or (day.weekday() + 1) % 7 in spec.days_of_week
    if spec.dom_restricted:
        return day.day in spec.days_of_month
    if spec.dow_restricted:
        return (day.weekday() + 1) % 7 in spec.days_of_week
    return True


def _local_exists(local: datetime) -> bool:
    """本地时间是否存在（夏令时跳过的时刻不存在）。"""
    roundtrip = local.astimezone(UTC).astimezone(local.tzinfo)
    return roundtrip.replace(tzinfo=None) == local.replace(tzinfo=None)


def next_after(spec: CronSpec, timezone: ZoneInfo, after: datetime) -> datetime | None:
    """返回严格晚于 `after` 的下一次触发时刻（UTC）；五年内没有则返回 None。"""
    if after.tzinfo is None:
        raise CronError("after 必须带时区")
    start = after.astimezone(timezone)
    day = start.date()
    for _ in range(MAX_SEARCH_DAYS):
        day_start = datetime(day.year, day.month, day.day, tzinfo=timezone)
        if _date_matches(spec, day_start):
            for hour in spec.hours:
                for minute in spec.minutes:
                    local = datetime(
                        day.year, day.month, day.day, hour, minute, tzinfo=timezone, fold=0
                    )
                    if local <= start:
                        continue
                    if not _local_exists(local):
                        continue  # 夏令时跳过的本地分钟不生成
                    utc = local.astimezone(UTC)
                    if utc > after:
                        return utc
        day = day + timedelta(days=1)
    return None


def next_after_ms(spec: CronSpec, timezone_name: str, after_ms: int) -> int | None:
    """毫秒时间戳版本，便于服务端调度器直接使用。"""
    timezone = load_timezone(timezone_name)
    after = datetime.fromtimestamp(after_ms / 1000, tz=UTC)
    result = next_after(spec, timezone, after)
    return None if result is None else int(result.timestamp() * 1000)
