"""五段 Cron 解析与触发点计算：跨时区、夏令时与边界。"""

from __future__ import annotations

from datetime import UTC, datetime

import pytest

from app.core_domain.cron import CronError, load_timezone, next_after, parse_cron


def utc(*args: int) -> datetime:
    return datetime(*args, tzinfo=UTC)


def test_parse_rejects_bad_rules() -> None:
    for expression in ("", "* * * *", "* * * * * *", "60 * * * *", "* 24 * * *", "*/0 * * * *"):
        with pytest.raises(CronError):
            parse_cron(expression)


def test_parse_accepts_enumerations_ranges_steps() -> None:
    spec = parse_cron("0,30 9-17/2 * * 1-5")
    assert spec.minutes == (0, 30)
    assert spec.hours == (9, 11, 13, 15, 17)
    assert spec.days_of_week == (1, 2, 3, 4, 5)


def test_sunday_zero_and_seven_are_equivalent() -> None:
    assert parse_cron("0 9 * * 0").days_of_week == parse_cron("0 9 * * 7").days_of_week


def test_weekly_monday_trigger() -> None:
    spec = parse_cron("0 9 * * 1")
    timezone = load_timezone("Asia/Shanghai")
    # 2026-12-11 是周五；下一次周一 09:00 本地 = 01:00 UTC。
    result = next_after(spec, timezone, utc(2026, 12, 11, 12, 0))
    assert result == utc(2026, 12, 14, 1, 0)


def test_restore_point_is_exclusive() -> None:
    spec = parse_cron("0 9 * * *")
    timezone = load_timezone("Asia/Shanghai")
    exact = utc(2026, 12, 14, 1, 0)
    assert next_after(spec, timezone, exact) == utc(2026, 12, 15, 1, 0)


def test_day_of_month_and_weekday_are_ored() -> None:
    # 每月 1 日或每周一。
    spec = parse_cron("0 0 1 * 1")
    timezone = load_timezone("Asia/Shanghai")
    # 2026-12-14 周一 00:00 本地
    assert next_after(spec, timezone, utc(2026, 12, 11, 0, 0)) == utc(2026, 12, 13, 16, 0)
    # 2027-01-01 00:00 本地（周五，非周一，靠「日」命中）= 2026-12-31 16:00 UTC。
    assert next_after(spec, timezone, utc(2026, 12, 31, 0, 0)) == utc(2026, 12, 31, 16, 0)


def test_dst_skipped_local_time_is_not_generated() -> None:
    # 美国东部 2026-03-08 02:30 本地不存在（跳到 03:00）。
    spec = parse_cron("30 2 * * *")
    timezone = load_timezone("America/New_York")
    result = next_after(spec, timezone, utc(2026, 3, 7, 12, 0))
    # 3 月 8 日的 02:30 被跳过，下一次是 3 月 9 日 02:30 EDT = 06:30 UTC。
    assert result == utc(2026, 3, 9, 6, 30)


def test_dst_repeated_local_minute_uses_first_occurrence() -> None:
    # 2026-11-01 01:30 本地出现两次（EDT 然后 EST），只用第一次 = 05:30 UTC。
    spec = parse_cron("30 1 * * *")
    timezone = load_timezone("America/New_York")
    result = next_after(spec, timezone, utc(2026, 10, 31, 12, 0))
    assert result == utc(2026, 11, 1, 5, 30)
