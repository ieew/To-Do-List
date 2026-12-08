package com.todo.android.core.ai

import com.todo.android.core.data.settings.AiChannels
import com.todo.android.core.domain.OpSource
import com.todo.android.core.domain.TaskItem
import com.todo.android.core.domain.TodoList
import com.todo.android.core.domain.WorkspaceProjection
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 提示词快照：模型只能改它在上下文里看得见的字段。
 *
 * 回归用例：「AI 改不了开始时间、每次都改截止时间」的根因是快照里根本没有 `start_at`，
 * 模型只能把它唯一见到的时间字段 `due_at` 当成开始时间。快照必须同时给出两者。
 */
class AiPromptBuilderTest {

    private val nowMs = 1_763_000_000_000L
    private val MAX_OPS = 20

    private fun task(): TaskItem = TaskItem(
        id = "task-1",
        title = "写周报",
        notes = "",
        startAt = "2026-11-19T09:00:00+08:00",
        dueAt = "2026-11-21T18:00:00+08:00",
        remindAt = "2026-11-21T17:00:00+08:00",
        priority = "mid",
        status = "todo",
        listId = "ws-work",
        tagIds = emptyList(),
        subtasks = emptyList(),
        source = OpSource.HUMAN,
        createdAt = null,
        createdAtMs = nowMs,
        completedAtMs = null,
        order = 0.0,
        model = null,
    )

    private fun projection(): WorkspaceProjection = WorkspaceProjection(
        activeWorkspaceId = "ws",
        currentUserId = "user-1",
        workspaces = emptyList(),
        members = emptyList(),
        lists = listOf(TodoList("ws-work", "工作", "#000", 0.0, false)),
        tags = emptyList(),
        tasks = listOf(task()),
    )

    @Test
    fun snapshotCarriesStartAtAlongsideDueAt() {
        val prompt = AiPromptBuilder.build(projection(), nowMs, "把写周报的开始时间改到明天", MAX_OPS).prompt

        assertTrue("快照必须暴露 start_at", prompt.contains("\"start_at\""))
        assertTrue("开始时间的值必须出现在提示词里", prompt.contains("2026-11-19T09:00:00+08:00"))
        assertTrue("截止时间仍要保留", prompt.contains("\"due_at\""))
    }

    @Test
    fun rulesDistinguishStartAtFromDueAt() {
        val prompt = AiPromptBuilder.build(projection(), nowMs, "随便改点", MAX_OPS).prompt

        assertTrue(prompt.contains("start_at"))
        assertTrue(prompt.contains("due_at"))
        assertTrue(
            "规则段必须明确禁止把开始时间当成截止时间",
            prompt.contains("不可混用"),
        )
    }

    @Test
    fun webPromptStillCarriesNoTaskContent() {
        val prompt = AiPromptBuilder.build(projection(), nowMs, "明天去相亲", MAX_OPS, channel = AiChannels.WEB).prompt

        // 网页通道只新建任务，用户历史待办不能发给第三方网页。
        assertFalse("不能出现任务 id", prompt.contains("task-1"))
        assertFalse("不能出现任务标题", prompt.contains("写周报"))
        assertFalse("不能出现任务快照字段", prompt.contains("\"start_at\""))
        assertTrue("必须原样带上用户输入", prompt.contains("明天去相亲"))
    }
}
