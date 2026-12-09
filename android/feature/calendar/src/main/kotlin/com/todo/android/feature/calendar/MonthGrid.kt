package com.todo.android.feature.calendar

import com.todo.android.core.domain.TaskItem
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import kotlin.math.floor
import kotlin.math.abs

/** 月视图拖动的判定结果。 */
enum class MonthGesture { None, PrevMonth, NextMonth, PrevDay, NextDay }

/**
 * 月视图里的一个日格；`inMonth=false` 表示跨月补位。
 *
 * 四类计数互斥，加就是当天全部任务：逾期（红）、明天到期（黄）、普通未完成（绿）、
 * 已完成（灰）。日格下方那条比例色条直接按这四个数分配宽度。
 */
data class MonthCell(
    val date: LocalDate,
    /** 未完成任务总数（逾期 + 明天到期 + 普通未完成）。 */
    val count: Int,
    val hasOverdue: Boolean,
    val isToday: Boolean,
    val inMonth: Boolean,
    val overdueCount: Int = 0,
    val dueTomorrowCount: Int = 0,
    val openCount: Int = 0,
    val doneCount: Int = 0,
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

        val gridEnd = gridStart.plusDays((WEEKS * DAYS - 1).toLong())
        // 任务按 [开始, 截止] 区间铺到区间内的每一天，不再是只看截止日 —— 否则没有
        // 截止时间的任务永远不会出现在这里。区间可能很长，先裁到网格范围内再逐日铺开。
        val byDate = HashMap<LocalDate, MutableList<TaskItem>>()
        tasks.forEach { task ->
            val span = CalendarSnapshot.spanOf(task, zone) ?: return@forEach
            val from = maxOf(span.start, gridStart)
            val to = minOf(span.endInclusive, gridEnd)
            var date = from
            while (date <= to) {
                byDate.getOrPut(date) { mutableListOf() }.add(task)
                date = date.plusDays(1)
            }
        }

        return (0 until WEEKS).map { week ->
            (0 until DAYS).map { offset ->
                val date = gridStart.plusDays((week * DAYS + offset).toLong())
                val dayTasks = byDate[date].orEmpty()
                val pending = dayTasks.filter { !it.done }
                val tomorrow = today.plusDays(1)
                val overdueCount = pending.count { (it.dueAtMs ?: Long.MAX_VALUE) < nowMs }
                val dueTomorrowCount = pending.count { task ->
                    val due = task.dueAtMs ?: return@count false
                    due >= nowMs && Instant.ofEpochMilli(due).atZone(zone).toLocalDate() == tomorrow
                }
                MonthCell(
                    date = date,
                    count = pending.size,
                    hasOverdue = overdueCount > 0,
                    isToday = date == today,
                    inMonth = YearMonth.from(date) == month,
                    overdueCount = overdueCount,
                    dueTomorrowCount = dueTomorrowCount,
                    openCount = pending.size - overdueCount - dueTomorrowCount,
                    doneCount = dayTasks.size - pending.size,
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

    /**
     * 一次拖动在月视图里对应的操作。
     *
     * 判不出主轴、或者两个方向都没到阈值时是 [None] —— 这种情况必须什么都不做，
     * 不能退化成「当作点击」，否则用户斜着蹭一下就会莫名其妙换日期。
     */
    fun resolveGesture(dx: Float, dy: Float, threshold: Float): MonthGesture {
        val ax = abs(dx)
        val ay = abs(dy)
        return when {
            // 竖直占主导：上滑看下个月，下滑看上个月。
            ay >= threshold && ay >= ax -> if (dy < 0f) MonthGesture.NextMonth else MonthGesture.PrevMonth
            // 否则水平占主导：左滑看后一天，右滑看前一天。
            ax >= threshold -> if (dx < 0f) MonthGesture.NextDay else MonthGesture.PrevDay
            else -> MonthGesture.None
        }
    }
}
