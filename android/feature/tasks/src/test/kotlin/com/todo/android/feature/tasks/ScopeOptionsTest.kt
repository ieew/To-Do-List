package com.todo.android.feature.tasks

import com.todo.android.core.domain.TagItem
import com.todo.android.core.domain.TaskScopeType
import com.todo.android.core.domain.WorkspaceProjection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 平铺筛选行的选项顺序：今天 → 全部 → 各分类。
 *
 * 这个顺序同时就是左右滑动（HorizontalPager 的页序）的顺序，
 * 顺序错会让滑动方向与视觉对不上。
 */
class ScopeOptionsTest {
    private val work = TagItem("cat-work", "工作", "#EFF6FF", "#2563EB", showInSidebar = null, kind = "category")
    private val life = TagItem("cat-life", "生活", "#EFF6FF", "#10B981", showInSidebar = null, kind = "category")
    private val tag = TagItem("tag-x", "重要", "#FEF2F2", "#DC2626", showInSidebar = true, kind = "tag")

    private fun state(vararg tags: TagItem) = TasksUiState(
        projection = WorkspaceProjection.EMPTY.copy(activeWorkspaceId = "ws", tags = tags.toList()),
    )

    @Test
    fun `顺序固定为 今天 全部 然后各分类`() {
        val options = state(work, life, tag).scopeOptions

        assertEquals(
            listOf(TaskScopeType.TODAY, TaskScopeType.ALL, TaskScopeType.LIST, TaskScopeType.LIST),
            options.map { it.scopeType },
        )
        assertEquals(listOf(null, null, "cat-work", "cat-life"), options.map { it.listId })
        assertEquals(listOf("今天", "全部", "工作", "生活"), options.map { it.label })
    }

    @Test
    fun `标签不进入平铺行`() {
        val options = state(work, tag).scopeOptions

        // 只有分类会平铺；标签仍走右侧固定入口。
        assertTrue(options.none { it.label == "重要" })
        assertEquals(3, options.size)
    }

    @Test
    fun `没有分类时只有今天与全部`() {
        val options = state(tag).scopeOptions

        assertEquals(listOf(TaskScopeType.TODAY, TaskScopeType.ALL), options.map { it.scopeType })
    }
}
