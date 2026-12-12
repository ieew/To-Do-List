package com.todo.android.feature.recurrence

import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 时间文案的确定性断言：显式传入时区与「现在」，不依赖运行机器的时区设置。
 */
class PlanTimeFormatTest {
    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")

    private fun at(year: Int, month: Int, day: Int, hour: Int = 0, minute: Int = 0): Long =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, zone).toInstant().toEpochMilli()

    private val now = at(2026, 12, 11, 14, 0)

    @Test
    fun `今天明天昨天用相对说法`() {
        assertEquals("今天 09:30", PlanTimeFormat.dueLabel(at(2026, 12, 11, 9, 30), now, zone))
        assertEquals("明天 08:00", PlanTimeFormat.dueLabel(at(2026, 12, 12, 8, 0), now, zone))
        assertEquals("昨天 23:59", PlanTimeFormat.dueLabel(at(2026, 12, 10, 23, 59), now, zone))
    }

    @Test
    fun `同年用月日跨年补年份且未安排时说明原因`() {
        assertEquals("12月20日 07:00", PlanTimeFormat.dueLabel(at(2026, 12, 20, 7, 0), now, zone))
        assertEquals("2027年1月4日 07:00", PlanTimeFormat.dueLabel(at(2027, 1, 4, 7, 0), now, zone))
        assertEquals("未安排", PlanTimeFormat.dueLabel(null, now, zone))
        assertEquals("未安排", PlanTimeFormat.dueLabel(0, now, zone))
    }

    @Test
    fun `下次触发提示区分手动与未排定`() {
        assertEquals(
            "仅手动触发，不会自动生成",
            PlanTimeFormat.nextDueHint(null, now, isCron = false, zone = zone),
        )
        assertEquals(
            "未安排下一次触发",
            PlanTimeFormat.nextDueHint(null, now, isCron = true, zone = zone),
        )
        assertEquals(
            "今天 09:30",
            PlanTimeFormat.nextDueHint(at(2026, 12, 11, 9, 30), now, isCron = true, zone = zone),
        )
    }

    @Test
    fun `轮次时间与触发规则文案`() {
        assertEquals("12月10日 09:00", PlanTimeFormat.runTimeLabel(at(2026, 12, 10, 9, 0), now, zone))
        assertEquals("时间未知", PlanTimeFormat.runTimeLabel(0, now, zone))
        assertEquals("手动触发", PlanTimeFormat.triggerLabel(isCron = false, cron = null, timezone = null))
        assertEquals(
            "0 9 * * 1 · Asia/Shanghai",
            PlanTimeFormat.triggerLabel(isCron = true, cron = "0 9 * * 1", timezone = "Asia/Shanghai"),
        )
        assertEquals(
            "定时触发（规则缺失）",
            PlanTimeFormat.triggerLabel(isCron = true, cron = " ", timezone = null),
        )
    }
}
