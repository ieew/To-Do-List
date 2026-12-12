package com.todo.android.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 新建任务的「所属任务」候选：投影里已没有已删除实体，这里只负责
 * 「排除不可见分支」与「按标题稳定排序」。
 */
class TaskParentPickerTest {
    private fun task(
        id: String,
        title: String = id,
        parentId: String? = null,
        effectiveEnabled: Boolean = true,
        branchOrder: Double = 0.0,
        listId: String = "list-1",
    ): TaskItem = TaskItem(
        id = id,
        title = title,
        notes = "",
        startAt = null,
        dueAt = null,
        remindAt = null,
        priority = "mid",
        status = "todo",
        listId = listId,
        tagIds = emptyList(),
        subtasks = emptyList(),
        source = OpSource.HUMAN,
        createdAt = null,
        createdAtMs = 0L,
        completedAtMs = null,
        order = 0.0,
        model = null,
        parentId = parentId,
        branchEnabled = effectiveEnabled,
        effectiveEnabled = effectiveEnabled,
        branchOrder = branchOrder,
    )

    @Test
    fun `候选按标题排序，标题相同按 ID`() {
        val tasks = listOf(
            task("t3", "乙"),
            task("t1", "甲"),
            task("t2", "甲"),
        )
        val candidates = TaskParentPicker.candidates(tasks)
        // 与列表页一致按 Unicode 码点排序（不做拼音）；同标题用 ID 兜底保证稳定。
        assertEquals(listOf("t3", "t1", "t2"), candidates.map { it.id })
    }

    @Test
    fun `关闭分支下的任务不可见，不进候选`() {
        val tasks = listOf(
            task("root", "根", effectiveEnabled = false),
            task("child", "子", parentId = "root", effectiveEnabled = false),
            task("alive", "活着"),
        )
        assertEquals(listOf("alive"), TaskParentPicker.candidates(tasks).map { it.id })
    }

    @Test
    fun `excludeTaskId 连同整棵子树一起排除`() {
        val tasks = listOf(
            task("a", "A"),
            task("b", "B", parentId = "a"),
            task("c", "C", parentId = "b"),
            task("d", "D"),
        )
        assertEquals(listOf("a", "b", "c", "d"), TaskParentPicker.candidates(tasks).map { it.id })
        assertEquals(listOf("d"), TaskParentPicker.candidates(tasks, excludeTaskId = "a").map { it.id })
    }

    @Test
    fun `subtreeIds 不会因父引用成环而无限循环`() {
        val tasks = listOf(
            task("a", "A", parentId = "b"),
            task("b", "B", parentId = "a"),
            task("c", "C", parentId = "a"),
        )
        val ids = TaskParentPicker.subtreeIds("a", tasks)
        assertTrue("b" in ids)
        assertTrue("c" in ids)
        assertEquals(ids.distinct(), ids)
    }

    @Test
    fun `新任务跟随父任务的清单，位置排到直接子项末尾`() {
        val parent = task("p", "父", listId = "list-9")
        val tasks = listOf(
            parent,
            task("c1", "子1", parentId = "p", branchOrder = 1.0),
            task("c2", "子2", parentId = "p", branchOrder = 5.0),
            task("x", "别的", parentId = "other", branchOrder = 99.0),
        )
        assertEquals("list-9", TaskParentPicker.listIdFor(parent))
        assertNull(TaskParentPicker.listIdFor(null))
        assertEquals(6.0, TaskParentPicker.branchOrderFor(parent, tasks), 1e-9)
    }

    @Test
    fun `没有子项时位置从 1 开始`() {
        val parent = task("p", "父")
        assertEquals(1.0, TaskParentPicker.branchOrderFor(parent, listOf(parent)), 1e-9)
    }
}
