package com.todo.android.feature.calendar

import com.todo.android.core.domain.OpSource
import com.todo.android.core.domain.ScopeFilter
import com.todo.android.core.domain.TagItem
import com.todo.android.core.domain.TaskItem
import com.todo.android.core.domain.TaskScopeType
import com.todo.android.core.domain.TodoList
import com.todo.android.core.domain.WorkspaceProjection
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 日历页列表口径：
 * - 「全部」展示全部任务，按截止时间升序、无截止时间排末尾；
 * - 「今天」与分类筛选只展示选中那天；
 * - 点月视图某天不改变展开态（展开态由 ViewModel 掌握，这里只验数据）。
 */
class CalendarSnapshotTest {
    private val zone = ZoneOffset.UTC
    private val today = LocalDate.of(2026, 11, 29)
    private val work = TagItem("cat-work", "工作", "#EFF6FF", "#2563EB", showInSidebar = null, kind = "category")
    private val life = TagItem("cat-life", "生活", "#EFF6FF", "#10B981", showInSidebar = null, kind = "category")
    private val tag = TagItem("tag-important", "重要", "#FEF2F2", "#DC2626", showInSidebar = true)

    private fun ms(day: Int, hour: Int = 9): Long =
        java.time.ZonedDateTime.of(2026, 11, day, hour, 0, 0, 0, zone).toInstant().toEpochMilli()

    private fun task(
        id: String,
        dueDay: Int?,
        categories: List<String> = emptyList(),
        tags: List<String> = emptyList(),
        closed: Boolean = false,
    ) =
        TaskItem(
            id = id,
            title = id,
            notes = "",
            startAt = null,
            dueAt = null,
            remindAt = null,
            dueAtMs = dueDay?.let { ms(it) },
            priority = "mid",
            status = "todo",
            listId = categories.firstOrNull() ?: "cat-work",
            categoryIds = categories,
            tagIds = tags,
            subtasks = emptyList(),
            source = OpSource.HUMAN,
            createdAt = null,
            createdAtMs = 0L,
            completedAtMs = null,
            order = 0.0,
            model = null,
            branchEnabled = !closed,
            effectiveEnabled = !closed,
        )

    private val projection = WorkspaceProjection.EMPTY.copy(
        activeWorkspaceId = "ws",
        lists = listOf(
            TodoList("cat-work", "工作", "#2563EB", 0.0, false),
            TodoList("cat-life", "生活", "#10B981", 1.0, false),
        ),
        tags = listOf(work, life, tag),
        tasks = listOf(
            task("day-29", dueDay = 29, categories = listOf("cat-work")),
            task("day-30", dueDay = 30, categories = listOf("cat-work")),
            task("life-29", dueDay = 29, categories = listOf("cat-life")),
            task("no-due", dueDay = null, categories = listOf("cat-work")),
            task("tagged", dueDay = 29, categories = listOf("cat-work"), tags = listOf("tag-important")),
        ),
    )

    @Test
    fun `已关闭分支默认不进日历 打开开关后计入当天列表`() {
        val closedProjection = projection.copy(
            tasks = projection.tasks + task(
                "closed-29",
                dueDay = 29,
                categories = listOf("cat-work"),
                closed = true,
            ),
        )

        val hidden = CalendarSnapshot.build(
            projection = closedProjection,
            selectedDate = today,
            today = today,
            allSelected = false,
            filter = null,
            nowMs = ms(29, 12),
            zone = zone,
        )
        assertFalse(hidden.tasks.any { it.id == "closed-29" })
        assertFalse(hidden.showClosed)
        // 计数不随开关变化：打开后开关仍要用它显示「隐藏已关闭分支」。
        assertEquals(1, hidden.closedCount)

        val shown = CalendarSnapshot.build(
            projection = closedProjection,
            selectedDate = today,
            today = today,
            allSelected = false,
            filter = null,
            nowMs = ms(29, 12),
            zone = zone,
            showClosed = true,
        )
        assertTrue(shown.tasks.any { it.id == "closed-29" })
        assertTrue(shown.showClosed)
        assertEquals(1, shown.closedCount)
    }

    private fun snapshot(all: Boolean, filter: ScopeFilter? = null) = CalendarSnapshot.build(
        projection = projection,
        selectedDate = today,
        today = today,
        allSelected = all,
        filter = filter,
        nowMs = ms(29, 12),
        zone = zone,
    )

    @Test
    fun `全部范围列出所有任务 按截止时间升序 无截止时间排最后`() {
        val state = snapshot(all = true)
        assertEquals("全部任务", state.listTitle)
        assertEquals(listOf("day-29", "life-29", "tagged", "day-30", "no-due"), state.tasks.map { it.id })
        assertNull(state.scopeLabel)
    }

    @Test
    fun `今天范围只列选中那一天的任务`() {
        val state = snapshot(all = false)
        assertEquals(3, state.tasks.size)
        assertTrue(state.tasks.none { it.id == "day-30" })
        assertTrue(state.listTitle.isNotBlank())
        assertTrue(state.listTitle != "全部任务")
    }

    @Test
    fun `分类筛选只列该分类任务 列表仍按选中日`() {
        val filter = ScopeFilter("ws", TaskScopeType.LIST, "cat-life")
        val state = snapshot(all = true, filter = filter)
        assertEquals(listOf("life-29"), state.tasks.map { it.id })
        assertEquals("分类：生活", state.scopeLabel)
        // 分类是「按天看」的范围：只在选中日过滤，不因为「全部」开关跨日期。
        assertTrue(state.listTitle != "全部任务")
    }

    @Test
    fun `失效筛选回落今天 不出现空日历`() {
        val unknown = snapshot(all = false, filter = ScopeFilter("ws", TaskScopeType.LIST, "cat-gone"))
        assertNull(unknown.scopeLabel)
        // 不存在的分类不会让日历停在空视图：回落到「今天」的范围。
        assertTrue(unknown.tasks.any { it.id == "day-29" })

        // 标签被隐藏后不再作为筛选入口：投影里查得到实体，但 showInSidebar 为 false。
        val hiddenProjection = projection.copy(tags = listOf(work, life, tag.copy(showInSidebar = false)))
        val hiddenTag = CalendarSnapshot.build(
            projection = hiddenProjection,
            selectedDate = today,
            today = today,
            allSelected = false,
            filter = ScopeFilter("ws", TaskScopeType.TAG, tag.id),
            nowMs = ms(29, 12),
            zone = zone,
        )
        assertNull(hiddenTag.scopeLabel)

        val otherWorkspace = snapshot(all = false, filter = ScopeFilter("other", TaskScopeType.LIST, "cat-life"))
        assertNull(otherWorkspace.scopeLabel)
    }

    @Test
    fun `改期保留原时分 无截止时间落九点`() {
        val dated = CalendarSnapshot.rescheduleIso(task("x", dueDay = 29, categories = listOf("cat-work")), today, zone)
        assertTrue(dated, dated.contains("T09:00"))

        val noDue = CalendarSnapshot.rescheduleIso(task("y", dueDay = null, categories = listOf("cat-work")), today, zone)
        assertTrue(noDue, noDue.contains("T09:00"))
        assertTrue(noDue, noDue.startsWith("2026-11-29"))
    }

    @Test
    fun `任务从开始日一直覆盖到截止日`() {
        val spanning = task("span", dueDay = 29).copy(startAtMs = ms(25))
        assertTrue(CalendarSnapshot.occupies(spanning, LocalDate.of(2026, 11, 25), zone))
        assertTrue(CalendarSnapshot.occupies(spanning, LocalDate.of(2026, 11, 27), zone))
        assertTrue(CalendarSnapshot.occupies(spanning, LocalDate.of(2026, 11, 29), zone))
        assertFalse(CalendarSnapshot.occupies(spanning, LocalDate.of(2026, 11, 24), zone))
        assertFalse(CalendarSnapshot.occupies(spanning, LocalDate.of(2026, 11, 30), zone))
    }

    @Test
    fun `没有截止时间时只落在开始那一天`() {
        val open = task("open", dueDay = null).copy(startAtMs = ms(27))
        assertTrue(CalendarSnapshot.occupies(open, LocalDate.of(2026, 11, 27), zone))
        // 不能往后无限延伸，否则一个长期任务会把整个日历都染上。
        assertFalse(CalendarSnapshot.occupies(open, LocalDate.of(2026, 11, 28), zone))
        assertFalse(CalendarSnapshot.occupies(open, LocalDate.of(2026, 11, 26), zone))
    }

    @Test
    fun `缺少开始时间时用创建时间当起点`() {
        val legacy = task("legacy", dueDay = null).copy(startAtMs = null, createdAtMs = ms(20))
        assertTrue(CalendarSnapshot.occupies(legacy, LocalDate.of(2026, 11, 20), zone))
        assertFalse(CalendarSnapshot.occupies(legacy, LocalDate.of(2026, 11, 21), zone))
    }

    @Test
    fun `只有截止时间的老数据仍落在截止日`() {
        val old = task("old", dueDay = 26)
        assertTrue(CalendarSnapshot.occupies(old, LocalDate.of(2026, 11, 26), zone))
        assertFalse(CalendarSnapshot.occupies(old, LocalDate.of(2026, 11, 25), zone))
    }
}
