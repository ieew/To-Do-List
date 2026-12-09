package com.todo.android.feature.calendar

import com.todo.android.core.domain.OpSource
import com.todo.android.core.domain.TaskItem
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MonthGridTest {
    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val november = YearMonth.of(2026, 11)

    private fun ms(year: Int, month: Int, day: Int, hour: Int = 9): Long =
        ZonedDateTime.of(year, month, day, hour, 0, 0, 0, zone).toInstant().toEpochMilli()

    private fun task(id: String, dueMs: Long?, done: Boolean = false) = TaskItem(
        id = id,
        title = id,
        notes = "",
        startAt = null,
        dueAt = null,
        remindAt = null,
        dueAtMs = dueMs,
        priority = "mid",
        status = if (done) "done" else "todo",
        listId = "list-today",
        tagIds = emptyList(),
        subtasks = emptyList(),
        source = OpSource.HUMAN,
        createdAt = null,
        createdAtMs = 0L,
        completedAtMs = null,
        order = 0.0,
        model = null,
    )

    @Test
    fun `月网格固定为 6 周 7 天且周一起始`() {
        val grid = MonthGrid.build(
            month = november,
            tasks = emptyList(),
            nowMs = ms(2026, 11, 12),
            today = LocalDate.of(2026, 11, 12),
            zone = zone,
        )

        assertEquals(MonthGrid.WEEKS, grid.size)
        grid.forEach { week -> assertEquals(MonthGrid.DAYS, week.size) }
        // 2026-11-01 是周日，所以网格从 2026-10-26（周一）起。
        assertEquals(LocalDate.of(2026, 10, 26), grid.first().first().date)
        assertEquals(LocalDate.of(2026, 12, 6), grid.last().last().date)
    }

    @Test
    fun `跨月补位在月外的格子里被标记`() {
        val grid = MonthGrid.build(
            month = november,
            tasks = emptyList(),
            nowMs = ms(2026, 11, 12),
            today = LocalDate.of(2026, 11, 12),
            zone = zone,
        )
        val firstWeek = grid.first()

        assertEquals(6, firstWeek.count { !it.inMonth })
        assertTrue(firstWeek.last().inMonth)
        assertEquals(LocalDate.of(2026, 11, 1), firstWeek.last().date)

        val today = grid.flatten().single { it.isToday }
        assertEquals(LocalDate.of(2026, 11, 12), today.date)
        assertTrue(today.inMonth)
    }

    @Test
    fun `计数只统计未完成且逾期单独标记`() {
        val grid = MonthGrid.build(
            month = november,
            tasks = listOf(
                task("overdue", ms(2026, 11, 5)),
                task("done", ms(2026, 11, 5), done = true),
                task("future", ms(2026, 11, 20)),
                task("no-due", null),
            ),
            nowMs = ms(2026, 11, 12),
            today = LocalDate.of(2026, 11, 12),
            zone = zone,
        )
        val cells = grid.flatten().associateBy { it.date }

        val fifth = cells.getValue(LocalDate.of(2026, 11, 5))
        assertEquals(1, fifth.count)
        assertTrue(fifth.hasOverdue)

        val twentieth = cells.getValue(LocalDate.of(2026, 11, 20))
        assertEquals(1, twentieth.count)
        assertFalse(twentieth.hasOverdue)

        val ninth = cells.getValue(LocalDate.of(2026, 11, 9))
        assertEquals(0, ninth.count)
        assertFalse(ninth.hasOverdue)
    }

    @Test
    fun `整数天序号映射为格坐标`() {
        assertEquals(CellPosition(0f, 0f), MonthGrid.cellOfDay(0))
        assertEquals(CellPosition(6f, 0f), MonthGrid.cellOfDay(6))
        assertEquals(CellPosition(0f, 1f), MonthGrid.cellOfDay(7))
        assertEquals(CellPosition(6f, 5f), MonthGrid.cellOfDay(41))
    }

    @Test
    fun `同一行内相邻两天只横向平移`() {
        val mid = MonthGrid.cellAt(3.5f)
        assertEquals(3.5f, mid.column, 1e-4f)
        assertEquals(0f, mid.row, 1e-4f)
    }

    @Test
    fun `跨行时列不越界且走点到点的斜线`() {
        // 旧实现是 `6.5.mod(7f)`，结果仍是 6.5 —— 列会越过网格右边界再跳回行首。
        val crossing = MonthGrid.cellAt(6.9f)
        assertEquals(0.6f, crossing.column, 1e-4f)
        assertEquals(0.9f, crossing.row, 1e-4f)

        // 起点在行尾、终点在下一行行首：整段路径都必须留在网格内。
        var index = 0f
        while (index <= 41f) {
            val cell = MonthGrid.cellAt(index)
            assertTrue("column 越界: $index -> ${cell.column}", cell.column >= 0f && cell.column <= 6f)
            assertTrue("row 越界: $index -> ${cell.row}", cell.row >= 0f && cell.row <= 5f)
            index += 0.05f
        }
    }

    @Test
    fun `任务按开始到截止的区间铺满每一天`() {
        val spanning = task("span", dueMs = ms(2026, 11, 27)).copy(startAtMs = ms(2026, 11, 25))
        val grid = MonthGrid.build(
            month = november,
            tasks = listOf(spanning),
            nowMs = ms(2026, 11, 20, 12),
            today = LocalDate.of(2026, 11, 20),
            zone = zone,
        )
        val occupied = grid.flatten().filter { it.count > 0 }.map { it.date }
        assertEquals(
            listOf(
                LocalDate.of(2026, 11, 25),
                LocalDate.of(2026, 11, 26),
                LocalDate.of(2026, 11, 27),
            ),
            occupied,
        )
    }

    @Test
    fun `月格把任务分成逾期 明天到期 未完成 已完成四类`() {
        val today = LocalDate.of(2026, 11, 20)
        val now = ms(2026, 11, 20, 12)
        val grid = MonthGrid.build(
            month = november,
            // 四个任务都从 20 日开始，才会同时落在 20 日这一格里 —— 归日是区间，
            // 只有 21 日截止的任务本身不会出现在 20 日。
            tasks = listOf(
                task("overdue", dueMs = ms(2026, 11, 20, 9)).copy(startAtMs = ms(2026, 11, 20, 8)),
                task("due-tomorrow", dueMs = ms(2026, 11, 21, 9)).copy(startAtMs = ms(2026, 11, 20, 8)),
                task("open", dueMs = ms(2026, 11, 25, 9)).copy(startAtMs = ms(2026, 11, 20, 8)),
                task("done", dueMs = ms(2026, 11, 20, 9), done = true).copy(startAtMs = ms(2026, 11, 20, 8)),
            ),
            nowMs = now,
            today = today,
            zone = zone,
        )
        val cell = grid.flatten().first { it.date == today }
        assertEquals(1, cell.overdueCount)
        assertEquals(1, cell.dueTomorrowCount)
        assertEquals(1, cell.openCount)
        assertEquals(1, cell.doneCount)
        assertEquals(3, cell.count)
    }

    @Test
    fun `拖动方向按主轴判定`() {
        val t = 48f
        // 竖直占主导：上滑下个月，下滑上个月。
        assertEquals(MonthGesture.NextMonth, MonthGrid.resolveGesture(0f, -60f, t))
        assertEquals(MonthGesture.PrevMonth, MonthGrid.resolveGesture(0f, 60f, t))
        // 水平占主导：左滑后一天，右滑前一天。
        assertEquals(MonthGesture.NextDay, MonthGrid.resolveGesture(-60f, 0f, t))
        assertEquals(MonthGesture.PrevDay, MonthGrid.resolveGesture(60f, 0f, t))
        // 斜着滑但竖直更大，仍算翻月。
        assertEquals(MonthGesture.NextMonth, MonthGrid.resolveGesture(30f, -70f, t))
        // 水平更大则算翻日。
        assertEquals(MonthGesture.NextDay, MonthGrid.resolveGesture(-70f, 30f, t))
    }

    @Test
    fun `没到阈值或原地不动都不触发任何操作`() {
        val t = 48f
        assertEquals(MonthGesture.None, MonthGrid.resolveGesture(0f, 0f, t))
        assertEquals(MonthGesture.None, MonthGrid.resolveGesture(20f, -20f, t))
        assertEquals(MonthGesture.None, MonthGrid.resolveGesture(47f, 47f, t))
    }
}
