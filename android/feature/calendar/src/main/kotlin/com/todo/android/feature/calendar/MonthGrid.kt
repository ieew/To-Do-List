package com.todo.android.feature.calendar

import com.todo.android.core.domain.TaskItem
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import kotlin.math.floor

/** 月视图里的一个日格；`inMonth=false` 表示跨月补位。 */
data class MonthCell(
    val date: LocalDate,
    val count: Int,
    val hasOverdue: Boolean,
    val isToday: Boolean,
    val inMonth: Boolean,
)

/** 月视图底板的连续格坐标：column ∈ [0, 7)，row ∈ [0, 6]，两者都可带小数。 */
data class CellPosition(val column: Float, val row: Float)

/**
 * 月视图网格：固定 6 周 × 7 天，周一起始。
 * 纯函数（时间与时区由调用方注入），放在 UI 层是因为用到 java.time；
 * core/domain 的架构门禁禁止读时钟。
 */
object MonthGrid {
    const val WEEKS = 6
    const val DAYS = 7

    fun build(
        month: YearMonth,
        tasks: List<TaskItem>,
        nowMs: Long,
        today: LocalDate,
        zone: ZoneId,
    ): List<List<MonthCell>> {
        val firstOfMonth = month.atDay(1)
        val gridStart = firstOfMonth.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

        val byDate = HashMap<LocalDate, MutableList<TaskItem>>()
        tasks.forEach { task ->
            val dueMs = task.dueAtMs ?: return@forEach
            val date = Instant.ofEpochMilli(dueMs).atZone(zone).toLocalDate()
            byDate.getOrPut(date) { mutableListOf() }.add(task)
        }

        return (0 until WEEKS).map { week ->
            (0 until DAYS).map { offset ->
                val date = gridStart.plusDays((week * DAYS + offset).toLong())
                val dayTasks = byDate[date].orEmpty()
                MonthCell(
                    date = date,
                    count = dayTasks.count { !it.done },
                    hasOverdue = dayTasks.any { task ->
                        !task.done && (task.dueAtMs ?: Long.MAX_VALUE) < nowMs
                    },
                    isToday = date == today,
                    inMonth = YearMonth.from(date) == month,
                )
            }
        }
    }

    /**
     * 底板所在的连续格坐标。
     *
     * 不能对连续天序号取模：`6.5 % 7 == 6.5`，跨行前一刻列会一直增大、越过网格右边界，
     * 等序号变成 7 才突然回到行首 —— 观感就是「往右平移然后一跳」。
     * 所以把序号拆成相邻两个整数日，在两者之间做二维线性插值：
     * 行内相邻日是水平平移，跨行时从行尾斜着落到下一行行首，即点到点的斜线。
     */
    fun cellAt(dayIndex: Float): CellPosition {
        val base = floor(dayIndex)
        val fraction = dayIndex - base
        val from = cellOfDay(base.toInt())
        if (fraction <= 0f) return from
        val to = cellOfDay(base.toInt() + 1)
        return CellPosition(
            column = from.column + (to.column - from.column) * fraction,
            row = from.row + (to.row - from.row) * fraction,
        )
    }

    /** 整数天序号 → 格坐标；跨行时列回到 0、行加 1。 */
    fun cellOfDay(day: Int): CellPosition = CellPosition(
        column = day.mod(DAYS).toFloat(),
        row = floor(day.toFloat() / DAYS),
    )
}
