package com.todo.android.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TaskListOptionsTest {
    private fun list(id: String, smart: Boolean = false, name: String = id) =
        TodoList(id = id, name = name, color = "#123456", order = 0.0, smart = smart)

    private fun projection(vararg lists: TodoList) = WorkspaceProjection.EMPTY.copy(lists = lists.toList())

    @Test
    fun `新建只能选择普通清单且浏览投影保持不变`() {
        val projection = projection(list("today", true), list("work"), list("life"))
        assertEquals(listOf("work", "life"), projection.taskLists.map { it.id })
        assertEquals("work", projection.taskListId())
        assertEquals("life", projection.taskListId("life"))
        assertEquals("work", projection.taskListId("today"))
        assertEquals("work", projection.taskListId("missing"))
        assertEquals(listOf("today", "work", "life"), projection.lists.map { it.id })
    }

    @Test
    fun `没有普通清单时不回退到智能视图`() {
        assertNull(projection().taskListId())
        assertNull(projection(list("today", true)).taskListId("today"))
    }

    @Test
    fun `根据智能标记而非名称过滤工作区清单`() {
        val projection = projection(list("workspace-today", true, "已改名"), list("custom", false, "今天"))
        assertEquals(listOf("custom"), projection.taskLists.map { it.id })
        assertEquals("custom", projection.taskListId("workspace-today"))
    }
}
