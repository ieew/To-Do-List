package com.todo.android.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 「今天」清单的分组与进度：已完成只收今天完成的任务。 */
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
    fun `已完成分组只收今天完成的任务`() {
        val now = at(2026, 11, 29, 12)
        val tasks = listOf(
            task("today-done", done = true, startAtMs = at(2026, 11, 29, 9), completedAtMs = at(2026, 11, 29, 10)),
            task("yesterday-done", done = true, startAtMs = at(2026, 11, 28, 9), completedAtMs = at(2026, 11, 28, 10)),
            task("old-done", done = true, completedAtMs = at(2026, 11, 20, 10)),
            task("open-today", done = false, startAtMs = at(2026, 11, 29, 8)),
        )

        val groups = TaskScoping.group(tasks, now)

        assertEquals(listOf("today-done"), groups.completed.map { it.id })
        assertEquals(listOf("open-today"), groups.today.map { it.id })
    }

    @Test
    fun `今日进度只统计今天完成`() {
        val now = at(2026, 11, 29, 12)
        val tasks = listOf(
            task("today-done", done = true, startAtMs = at(2026, 11, 29, 9), completedAtMs = at(2026, 11, 29, 10)),
            task("yesterday-done", done = true, completedAtMs = at(2026, 11, 28, 10)),
            task("open-today", done = false, startAtMs = at(2026, 11, 29, 8)),
        )

        val (done, total) = TaskScoping.todayProgress(tasks, now)

        assertEquals(1, done)
        assertEquals(2, total)
    }

    @Test
    fun `isSameLocalDay 按本地偏移判断今天`() {
        val now = at(2026, 11, 29, 1)

        assertTrue(TaskScoping.isSameLocalDay(at(2026, 11, 29, 0), now, offsetMs))
        assertFalse(TaskScoping.isSameLocalDay(at(2026, 11, 28, 23), now, offsetMs))
        assertFalse(TaskScoping.isSameLocalDay(null, now, offsetMs))
    }
}
