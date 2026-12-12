package com.todo.android.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 已关闭分支的可见性判据与文案（列表 / 日历 / 统计共用）。
 *
 * 判据只看 `effectiveEnabled`：它已经把祖先开关合成好了，所以「关一个父分支
 * 等于关整棵子树」这件事不需要调用方再算一遍。
 */
class ClosedBranchVisibilityTest {
    private fun task(
        id: String,
        effectiveEnabled: Boolean = true,
        branchEnabled: Boolean = effectiveEnabled,
    ): TaskItem = TaskItem(
        id = id,
        title = id,
        notes = "",
        startAt = null,
        dueAt = null,
        remindAt = null,
        priority = "mid",
        status = "todo",
        listId = "list-1",
        tagIds = emptyList(),
        subtasks = emptyList(),
        source = OpSource.HUMAN,
        createdAt = null,
        createdAtMs = 0L,
        completedAtMs = null,
        order = 0.0,
        model = null,
        branchEnabled = branchEnabled,
        effectiveEnabled = effectiveEnabled,
    )

    private val open1 = task("open-1")
    private val open2 = task("open-2")
    private val closed = task("closed-1", effectiveEnabled = false)

    @Test
    fun `默认隐藏已关闭分支`() {
        val visible = ClosedBranchVisibility.visible(listOf(open1, closed, open2), showClosed = false)
        assertEquals(listOf("open-1", "open-2"), visible.map { it.id })
    }

    @Test
    fun `打开开关时全部显示且保持原顺序`() {
        val visible = ClosedBranchVisibility.visible(listOf(open1, closed, open2), showClosed = true)
        assertEquals(listOf("open-1", "closed-1", "open-2"), visible.map { it.id })
    }

    @Test
    fun `关闭计数只数自身或祖先被关闭的任务`() {
        assertEquals(1, ClosedBranchVisibility.closedCount(listOf(open1, closed, open2)))
        assertEquals(0, ClosedBranchVisibility.closedCount(listOf(open1, open2)))
    }

    @Test
    fun `开关文案区分没有已关闭分支与两种状态`() {
        assertEquals("没有已关闭分支", ClosedBranchVisibility.toggleLabel(showClosed = false, closedCount = 0))
        assertEquals("显示已关闭分支（3）", ClosedBranchVisibility.toggleLabel(showClosed = false, closedCount = 3))
        assertEquals("隐藏已关闭分支", ClosedBranchVisibility.toggleLabel(showClosed = true, closedCount = 3))
        assertEquals("已隐藏", ClosedBranchVisibility.stateLabel(showClosed = false))
        assertEquals("已显示", ClosedBranchVisibility.stateLabel(showClosed = true))
    }

    @Test
    fun `灰显只在显示已关闭时作用于关闭分支的任务`() {
        // 开关关闭：即便任务已关闭也不该出现在列表里，透明度保持满值。
        assertEquals(1f, ClosedBranchVisibility.contentAlpha(closed, showClosed = false), 0f)
        // 开关打开：关闭分支的任务半透明，正常任务不变。
        assertEquals(
            ClosedBranchVisibility.CLOSED_ALPHA,
            ClosedBranchVisibility.contentAlpha(closed, showClosed = true),
            0f,
        )
        assertEquals(1f, ClosedBranchVisibility.contentAlpha(open1, showClosed = true), 0f)
    }

    @Test
    fun `徽标与灰显同一判据`() {
        assertTrue(ClosedBranchVisibility.showBadge(closed, showClosed = true))
        assertFalse(ClosedBranchVisibility.showBadge(closed, showClosed = false))
        assertFalse(ClosedBranchVisibility.showBadge(open1, showClosed = true))
    }
}
