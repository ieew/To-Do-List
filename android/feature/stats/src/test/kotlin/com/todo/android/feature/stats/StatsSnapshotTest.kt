package com.todo.android.feature.stats

import com.todo.android.core.domain.OpSource
import com.todo.android.core.domain.ScopeFilter
import com.todo.android.core.domain.TagItem
import com.todo.android.core.domain.TaskItem
import com.todo.android.core.domain.TaskScopeType
import com.todo.android.core.domain.TodoList
import com.todo.android.core.domain.WorkspaceProjection
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StatsSnapshotTest {
    private val now = Instant.parse("2026-11-12T12:00:00Z").toEpochMilli()
    private val tag = TagItem("tag", "已改名", "#EFF6FF", "#2563EB", showInSidebar = true)
    private val selection = ScopeFilter("workspace", TaskScopeType.TAG, tag.id)
    private val projection = WorkspaceProjection.EMPTY.copy(
        activeWorkspaceId = selection.workspaceId,
        tags = listOf(tag),
        lists = listOf(TodoList("list", "工作", "#2563EB", 0.0, false)),
        tasks = listOf(
            task("upcoming", due = now + 3_600_000, tagged = true, start = now + 1_800_000),
            task("done", due = now - 3_600_000, tagged = true, done = true),
            task("no-due", due = null, tagged = true),
            task("other", due = now - 3_600_000, tagged = false),
        ),
    )

    @Test
    fun `标签范围包含未开始任务 并与统计时间范围取交集`() {
        val week = stats(projection, StatsRange.WEEK)
        assertEquals("标签：已改名", week.scopeLabel)
        assertEquals(2, week.scopedTotal)
        assertEquals(1, week.active)
        assertEquals(1, week.completed)
        assertEquals(0, week.overdue)
        assertEquals(1, week.aiCreated)
        assertEquals(2, week.high)
        assertEquals(2, week.listDistribution.single().count)
        assertEquals(1f, week.lastSevenDays.last(), 0f)
        assertEquals(3, stats(projection, StatsRange.ALL).scopedTotal)
    }

    @Test
    fun `旧工作区标签即使 ID 相同也不使用 隐藏 删除和分类也回退原统计`() {
        listOf(
            projection.copy(activeWorkspaceId = "other-workspace"),
            projection.copy(tags = listOf(tag.copy(showInSidebar = false))),
            projection.copy(tags = emptyList()),
            projection.copy(tags = listOf(tag.copy(kind = "category"))),
        ).forEach { snapshot ->
            val week = stats(snapshot, StatsRange.WEEK)
            assertNull(week.scopeLabel)
            assertEquals(3, week.scopedTotal)
            assertEquals(1, week.overdue)
        }
    }

    @Test
    fun `分类范围只统计该分类 且多分类任务计入每个分类`() {
        val work = TagItem("list", "工作", "#EFF6FF", "#2563EB", showInSidebar = null, kind = "category")
        val life = TagItem("life", "生活", "#EFF6FF", "#10B981", showInSidebar = null, kind = "category")
        val snapshot = projection.copy(
            tags = listOf(work, life),
            lists = listOf(
                TodoList("list", "工作", "#2563EB", 0.0, false),
                TodoList("life", "生活", "#10B981", 1.0, false),
            ),
            tasks = listOf(
                task("in-work", due = now, tagged = false).copy(categoryIds = listOf("list")),
                task("in-both", due = now, tagged = false).copy(listId = "list", categoryIds = listOf("list", "life")),
                task("in-life", due = now, tagged = false).copy(listId = "life", categoryIds = listOf("life")),
            ),
        )

        val byList = StatsSnapshot.build(
            snapshot, StatsRange.ALL, ScopeFilter("workspace", TaskScopeType.LIST, "list"), now, ZoneOffset.UTC,
        )
        // 两个任务关联「工作」：主分类归属与多分类关联都算进来。
        assertEquals(2, byList.scopedTotal)
        assertEquals("分类：工作", byList.scopeLabel)
        // 清单分布按各自的 categoryIds 统计：in-both 同时计入「工作」与「生活」。
        assertEquals(
            mapOf("工作" to 2, "生活" to 1),
            byList.listDistribution.associate { it.name to it.count },
        )
    }

    @Test
    fun `已关闭分支默认不计入统计 打开开关后计入且计数保持`() {
        val closed = task("closed", due = now, tagged = true)
            .copy(branchEnabled = false, effectiveEnabled = false)
        val snapshot = projection.copy(tasks = projection.tasks + closed)

        val hidden = stats(snapshot, StatsRange.ALL)
        // 默认口径不含已关闭分支：总数与既有「标签范围」用例一致（3 个）。
        assertEquals(3, hidden.scopedTotal)
        assertEquals(1, hidden.closedTasks)
        assertFalse(hidden.showClosed)

        val shown = StatsSnapshot.build(
            snapshot,
            StatsRange.ALL,
            selection,
            now,
            ZoneOffset.UTC,
            showClosed = true,
        )
        assertEquals(4, shown.scopedTotal)
        // 打开后计数不变：否则开关会因为「计数为 0」消失，用户再也关不回去。
        assertEquals(1, shown.closedTasks)
        assertTrue(shown.showClosed)
    }

    private fun stats(snapshot: WorkspaceProjection, range: StatsRange) =
        StatsSnapshot.build(snapshot, range, selection, now, ZoneOffset.UTC)

    private fun task(id: String, due: Long?, tagged: Boolean, done: Boolean = false, start: Long? = null) = TaskItem(
        id = id,
        title = id,
        notes = "",
        startAt = null,
        dueAt = null,
        remindAt = null,
        startAtMs = start,
        dueAtMs = due,
        priority = "high",
        status = if (done) "done" else "todo",
        listId = "list",
        categoryIds = listOf("list"),
        tagIds = if (tagged) listOf(tag.id) else emptyList(),
        subtasks = emptyList(),
        source = if (done) OpSource.AI else OpSource.HUMAN,
        createdAt = null,
        createdAtMs = 0L,
        completedAtMs = if (done) now else null,
        order = 0.0,
        model = null,
    )
}
