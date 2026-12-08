package com.todo.android.feature.stats

import com.todo.android.core.domain.OpSource
import com.todo.android.core.domain.TagItem
import com.todo.android.core.domain.TaskItem
import com.todo.android.core.domain.TodoList
import com.todo.android.core.domain.WorkspaceProjection
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StatsSnapshotTest {
    private val now = Instant.parse("2026-11-12T12:00:00Z").toEpochMilli()
    private val tag = TagItem("tag", "已改名", "#EFF6FF", "#2563EB", showInSidebar = true)
    private val selection = "workspace" to tag.id
    private val projection = WorkspaceProjection.EMPTY.copy(
        activeWorkspaceId = selection.first,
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
        assertEquals("已改名", week.tagName)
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
            assertNull(week.tagName)
            assertEquals(3, week.scopedTotal)
            assertEquals(1, week.overdue)
        }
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
