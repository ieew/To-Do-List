package com.todo.android.feature.detail

import com.todo.android.core.domain.SubtaskItem
import com.todo.android.core.domain.TaskItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 子任务树在界面层的排序与展开规则。
 *
 * 这里只测纯函数：树结构本身由领域层投影决定（`buildTaskTree`），
 * 界面层负责把它画成 `(位置, 类型, ID)` 全序的行序列。
 */
class TaskTreeLayoutTest {
    @Test
    fun `同一位置时清单步骤排在完整子任务之前`() {
        val parent = task("parent", branchOrder = 0.0)
        val step = subtask("step-1", order = 2.0)
        val branch = task("task-1", parentId = "parent", branchOrder = 2.0)

        val entries = TaskTreeLayout.directEntries(parent.copy(subtasks = listOf(step)), listOf(branch))

        assertEquals(
            listOf(TaskChildEntry.Step(parent.id, step), TaskChildEntry.Branch(branch)),
            entries,
        )
    }

    @Test
    fun `位置不同时按位置排序再以 ID 打破平局`() {
        val parent = task("parent")
        val first = task("task-b", parentId = "parent", branchOrder = 1.0)
        val second = task("task-a", parentId = "parent", branchOrder = 1.0)
        val later = task("task-c", parentId = "parent", branchOrder = 5.0)

        val entries = TaskTreeLayout.directEntries(parent, listOf(later, first, second))

        assertEquals(
            listOf("task-a", "task-b", "task-c"),
            entries.map { (it as TaskChildEntry.Branch).task.id },
        )
    }

    @Test
    fun `关闭的分支仍出现在树里并标记为禁用`() {
        val parent = task("parent")
        val closed = task("child", parentId = "parent", branchEnabled = false, effectiveEnabled = false)
        val grandChild = task("grand", parentId = "child")
        val tasks = listOf(parent, closed, grandChild)

        val rows = TaskTreeLayout.rows(parent, tasks, collapsed = emptySet())

        assertEquals(listOf("child", "grand"), rows.map { (it.entry as TaskChildEntry.Branch).task.id })
        assertTrue(rows[0].closed)
        // 下级跟随祖先的有效状态，一起画成禁用态。
        assertTrue(rows[1].closed)
        assertEquals(2, rows[1].depth)
    }

    @Test
    fun `折叠只影响下级是否展开`() {
        val parent = task("parent")
        val child = task("child", parentId = "parent")
        val grandChild = task("grand", parentId = "child")
        val tasks = listOf(parent, child, grandChild)

        val collapsed = TaskTreeLayout.rows(parent, tasks, collapsed = setOf("child"))

        assertEquals(1, collapsed.size)
        assertTrue(collapsed[0].collapsed)
        assertTrue(collapsed[0].hasChildren)
        // 折叠不改变数据：展开后还能看到下级。
        assertEquals(2, TaskTreeLayout.rows(parent, tasks, collapsed = emptySet()).size)
    }

    @Test
    fun `没有子项时行序列为空`() {
        val parent = task("parent")

        assertTrue(TaskTreeLayout.rows(parent, listOf(parent), collapsed = emptySet()).isEmpty())
        assertFalse(TaskTreeLayout.hasChildren(parent, listOf(parent)))
    }

    @Test
    fun `候选父任务排除自己与自己的后代`() {
        val root = task("root")
        val child = task("child", parentId = "root")
        val grandChild = task("grand", parentId = "child")
        val other = task("other")
        val tasks = listOf(root, child, grandChild, other)

        val candidates = TaskTreeLayout.parentCandidates(tasks, "root").map { it.id }

        assertEquals(listOf("other"), candidates)
        // 从中间节点看：自己与它以下都要排除。
        assertEquals(listOf("other", "root"), TaskTreeLayout.parentCandidates(tasks, "child").map { it.id }.sorted())
    }

    @Test
    fun `祖先路径从根排到直属父任务`() {
        val root = task("root")
        val child = task("child", parentId = "root")
        val leaf = task("leaf", parentId = "child")

        val path = TaskTreeLayout.ancestorPath(leaf, listOf(root, child, leaf))

        assertEquals(listOf("root", "child"), path.map { it.id })
    }

    private fun task(
        id: String,
        parentId: String? = null,
        branchOrder: Double = 0.0,
        branchEnabled: Boolean = true,
        effectiveEnabled: Boolean = true,
        subtasks: List<SubtaskItem> = emptyList(),
    ) = TaskItem(
        id = id,
        title = id,
        notes = "",
        startAt = "2026-01-01T09:00:00+08:00",
        dueAt = null,
        remindAt = null,
        priority = "mid",
        status = "todo",
        listId = "ws-today",
        tagIds = emptyList(),
        subtasks = subtasks,
        source = com.todo.android.core.domain.OpSource.HUMAN,
        createdAt = "2026-01-01T09:00:00+08:00",
        createdAtMs = 1_762_000_000_000L,
        completedAtMs = null,
        order = 0.0,
        model = null,
        parentTaskId = parentId,
        parentId = parentId,
        parentStatus = if (parentId == null) null else "ok",
        branchEnabled = branchEnabled,
        effectiveEnabled = effectiveEnabled,
        branchOrder = branchOrder,
    )

    private fun subtask(id: String, order: Double) = SubtaskItem(id = id, text = id, done = false, order = order)
}
