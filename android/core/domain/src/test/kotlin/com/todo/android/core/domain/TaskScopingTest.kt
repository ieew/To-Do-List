package com.todo.android.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 分组与已完成窗口：今天清单保留最近 3 个自然日完成、清单/标签保留最近 7 个自然日、
 * 全部清单保留全部历史；今日进度只统计今天完成。
 */
class TaskScopingTest {
    private val offsetMs = 8L * 60 * 60 * 1000

    private fun at(year: Int, month: Int, day: Int, hour: Int): Long =
        java.time.ZonedDateTime.of(year, month, day, hour, 0, 0, 0, java.time.ZoneOffset.ofHours(8))
            .toInstant()
            .toEpochMilli()

    private fun task(
        id: String,
        done: Boolean,
        startAtMs: Long? = null,
        completedAtMs: Long? = null,
    ): TaskItem = TaskItem(
        id = id,
        title = id,
        notes = "",
        startAt = null,
        dueAt = null,
        remindAt = null,
        startAtMs = startAtMs,
        priority = "mid",
        status = if (done) "done" else "todo",
        listId = "list-1",
        tagIds = emptyList(),
        subtasks = emptyList(),
        source = OpSource.HUMAN,
        createdAt = null,
        createdAtMs = 0L,
        completedAtMs = completedAtMs,
        order = 0.0,
        model = null,
    )

    @Test
    fun `今天清单只收最近3个自然日完成的任务`() {
        val now = at(2026, 11, 29, 12)
        val tasks = listOf(
            task("today-done", done = true, startAtMs = at(2026, 11, 29, 9), completedAtMs = at(2026, 11, 29, 10)),
            task("yesterday-done", done = true, completedAtMs = at(2026, 11, 28, 10)),
            task("before-yesterday-done", done = true, completedAtMs = at(2026, 11, 27, 10)),
            task("three-days-ago-done", done = true, completedAtMs = at(2026, 11, 26, 10)),
            task("open-today", done = false, startAtMs = at(2026, 11, 29, 8)),
        )

        val groups = TaskScoping.group(tasks, now, TaskScopeType.TODAY, offsetMs)

        // 倒序：最新完成的排最前。
        assertEquals(
            listOf("today-done", "yesterday-done", "before-yesterday-done"),
            groups.completed.map { it.id },
        )
        assertEquals(listOf("open-today"), groups.today.map { it.id })
    }

    @Test
    fun `清单与标签只收最近7个自然日完成的任务`() {
        val now = at(2026, 11, 29, 12)
        val tasks = listOf(
            task("six-days-ago", done = true, completedAtMs = at(2026, 11, 23, 10)),
            task("seven-days-ago", done = true, completedAtMs = at(2026, 11, 22, 10)),
        )

        val byList = TaskScoping.group(tasks, now, TaskScopeType.LIST, offsetMs)
        val byTag = TaskScoping.group(tasks, now, TaskScopeType.TAG, offsetMs)

        assertEquals(listOf("six-days-ago"), byList.completed.map { it.id })
        assertEquals(listOf("six-days-ago"), byTag.completed.map { it.id })
    }

    @Test
    fun `标签范围只匹配附加标签且保留未开始任务`() {
        val now = at(2026, 11, 29, 12)
        val future = task("upcoming", done = false, startAtMs = at(2026, 11, 30, 8)).copy(tagIds = listOf("important"))
        val categoryOnly = task("category", done = false).copy(categoryIds = listOf("important"))
        val untagged = task("untagged", done = false)
        val scope = TaskScope(TaskScopeType.TAG, tagId = "important")

        val scoped = TaskScoping.viewTasks(listOf(future, categoryOnly, untagged), scope, now)

        assertEquals(listOf(future), TaskScoping.group(scoped, now, scope.type, offsetMs).upcoming)
        assertTrue(TaskScoping.group(scoped, now, scope.type, offsetMs).today.isEmpty())
    }

    @Test
    fun `全部清单保留所有已完成并按完成时间倒序`() {
        val now = at(2026, 11, 29, 12)
        val tasks = listOf(
            task("old", done = true, completedAtMs = at(2026, 11, 1, 10)),
            task("new", done = true, completedAtMs = at(2026, 11, 29, 10)),
            task("mid", done = true, completedAtMs = at(2026, 11, 15, 10)),
            // 历史数据可能缺完成时间：不能崩，且排在最后。
            task("no-completed-at", done = true),
        )

        val groups = TaskScoping.group(tasks, now, TaskScopeType.ALL, offsetMs)

        assertEquals(listOf("new", "mid", "old", "no-completed-at"), groups.completed.map { it.id })
    }

    @Test
    fun `搜索结果不受已完成窗口限制`() {
        val now = at(2026, 11, 29, 12)
        val tasks = listOf(task("old", done = true, completedAtMs = at(2026, 11, 1, 10)))

        val groups = TaskScoping.group(tasks, now, TaskScopeType.SEARCH, offsetMs)

        assertEquals(listOf("old"), groups.completed.map { it.id })
    }

    @Test
    fun `今日进度只统计今天完成`() {
        val now = at(2026, 11, 29, 12)
        val tasks = listOf(
            task("today-done", done = true, startAtMs = at(2026, 11, 29, 9), completedAtMs = at(2026, 11, 29, 10)),
            task("yesterday-done", done = true, completedAtMs = at(2026, 11, 28, 10)),
            task("open-today", done = false, startAtMs = at(2026, 11, 29, 8)),
        )

        val (done, total) = TaskScoping.todayProgress(tasks, now, offsetMs)

        assertEquals(1, done)
        assertEquals(2, total)
    }

    @Test
    fun `isWithinLocalDays 按本地自然日收敛窗口`() {
        val now = at(2026, 11, 29, 1)

        assertTrue(TaskScoping.isWithinLocalDays(at(2026, 11, 29, 0), now, 3, offsetMs))
        assertTrue(TaskScoping.isWithinLocalDays(at(2026, 11, 27, 23), now, 3, offsetMs))
        assertFalse(TaskScoping.isWithinLocalDays(at(2026, 11, 26, 23), now, 3, offsetMs))
        assertFalse(TaskScoping.isWithinLocalDays(null, now, 3, offsetMs))
    }

    @Test
    fun `isSameLocalDay 按本地偏移判断今天`() {
        val now = at(2026, 11, 29, 1)

        assertTrue(TaskScoping.isSameLocalDay(at(2026, 11, 29, 0), now, offsetMs))
        assertFalse(TaskScoping.isSameLocalDay(at(2026, 11, 28, 23), now, offsetMs))
        assertFalse(TaskScoping.isSameLocalDay(null, now, offsetMs))
    }

    @Test
    fun `ScopeFilter 翻译成范围 且只接受分类与标签`() {
        assertEquals(
            TaskScope(TaskScopeType.LIST, listId = "cat-work"),
            ScopeFilter("ws", TaskScopeType.LIST, "cat-work").toTaskScope(),
        )
        assertEquals(
            TaskScope(TaskScopeType.TAG, tagId = "tag-x"),
            ScopeFilter("ws", TaskScopeType.TAG, "tag-x").toTaskScope(),
        )
        assertNull(null.toTaskScope())

        assertThrows(IllegalArgumentException::class.java) {
            ScopeFilter("ws", TaskScopeType.ALL, "x")
        }
    }

    @Test
    fun `分类范围命中主分类与多分类关联`() {
        val now = at(2026, 11, 29, 12)
        val primary = task("primary", done = false).copy(listId = "cat-work", categoryIds = listOf("cat-work"))
        val alsoWork = task("also-work", done = false)
            .copy(listId = "cat-life", categoryIds = listOf("cat-life", "cat-work"))
        val unrelated = task("life", done = false).copy(listId = "cat-life", categoryIds = listOf("cat-life"))

        val scoped = TaskScoping.viewTasks(
            listOf(primary, alsoWork, unrelated),
            TaskScope(TaskScopeType.LIST, listId = "cat-work"),
            now,
        )

        assertEquals(listOf("primary", "also-work"), scoped.map { it.id })
    }
}
