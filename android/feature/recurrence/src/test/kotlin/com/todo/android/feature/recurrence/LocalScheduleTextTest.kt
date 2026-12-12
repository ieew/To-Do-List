package com.todo.android.feature.recurrence

import com.todo.android.core.data.schedule.CandidateRecord
import com.todo.android.core.data.schedule.LocalScheduleState
import com.todo.android.core.domain.LocalScheduleAvailability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「本机调度」文案：详情页卡片与列表页摘要共用，避免两处说法不一致。
 */
class LocalScheduleTextTest {
    private val now = 1_700_000_000_000L

    @Test
    fun `未启用时摘要说明原因`() {
        val text = LocalScheduleText.summary(
            availability = LocalScheduleAvailability.Disabled("执行方不是本机"),
            schedule = LocalScheduleState(),
            nowMs = now,
        )

        assertEquals("本机调度未启用：执行方不是本机", text)
    }

    @Test
    fun `启用但还没跑过时显示尚未检查`() {
        val text = LocalScheduleText.summary(
            availability = LocalScheduleAvailability.Enabled,
            schedule = LocalScheduleState(),
            nowMs = now,
        )

        assertTrue(text.contains("本机调度已启用"))
        assertTrue(text.contains("尚未检查"))
        assertTrue(text.contains("尚无结果"))
    }

    @Test
    fun `启用后摘要带上上次检查时间与结果`() {
        val text = LocalScheduleText.summary(
            availability = LocalScheduleAvailability.Enabled,
            schedule = LocalScheduleState(
                lastCheckAtMs = now - 60_000L,
                lastResult = "提交 1 轮，跳过 2 个计划",
            ),
            nowMs = now,
        )

        assertTrue(text.contains("本机调度已启用"))
        assertTrue(text.contains("提交 1 轮，跳过 2 个计划"))
    }

    @Test
    fun `详情卡片固定三行且失败原因并入结果`() {
        val rows = LocalScheduleText.rows(
            availability = LocalScheduleAvailability.Enabled,
            schedule = LocalScheduleState(
                lastCheckAtMs = now,
                lastResult = "拉取计划失败",
                lastError = "网络不可用",
            ),
            nowMs = now,
        )

        assertEquals(listOf("状态", "上次检查", "上次结果"), rows.map { it.first })
        assertEquals("拉取计划失败（网络不可用）", rows[2].second)
    }

    @Test
    fun `未启用的详情卡片给出可展示原因`() {
        val rows = LocalScheduleText.rows(
            availability = LocalScheduleAvailability.Disabled("系统版本过低"),
            schedule = LocalScheduleState(),
            nowMs = now,
        )

        assertEquals("未启用：系统版本过低", rows[0].second)
        assertEquals("尚未检查", rows[1].second)
        assertEquals("尚无结果", rows[2].second)
    }

    @Test
    fun `没有候选记录时不显示候选行`() {
        assertNull(LocalScheduleText.candidateLine(null, now))
    }

    @Test
    fun `候选成功时显示结果节点数与时间`() {
        val line = LocalScheduleText.candidateLine(
            CandidateRecord(
                planId = "plan-1",
                generatedAtMs = now - 60_000L,
                result = CandidateRecord.RESULT_SUBMITTED,
                message = "已用本机提交一轮（本轮 2 个节点）",
                nodeCount = 2,
                revision = 3,
            ),
            now,
        )

        assertTrue(line!!.startsWith("候选：已提交 · 2 个节点 · "))
        // 成功时的 message 不重复展示（节点数与时间已经表达）。
        assertTrue(!line.contains("已用本机提交一轮"))
        assertTrue(!line.contains("已保留草稿"))
    }

    @Test
    fun `候选冲突显示原因与草稿标记`() {
        val line = LocalScheduleText.candidateLine(
            CandidateRecord(
                planId = "plan-1",
                generatedAtMs = now - 120_000L,
                result = CandidateRecord.RESULT_CANDIDATE_CONFLICT,
                message = "离线候选的任务 ID 冲突或已被占用",
                nodeCount = 2,
                revision = 0,
                draft = "{\"schema_version\":1}",
                retried = true,
            ),
            now,
        )

        assertTrue(line!!.contains("候选：候选冲突"))
        assertTrue(line.contains("2 个节点"))
        assertTrue(line.contains("离线候选的任务 ID 冲突或已被占用"))
        assertTrue(line.contains("已保留草稿"))
        assertTrue(line.contains("已重新取模板重试"))
    }

    @Test
    fun `结构不合法时显示可读原因且不显示草稿`() {
        val line = LocalScheduleText.candidateLine(
            CandidateRecord(
                planId = "plan-1",
                generatedAtMs = now,
                result = CandidateRecord.RESULT_INVALID,
                message = "任务定义必须恰好有一个根节点，本机不生成候选",
            ),
            now,
        )

        assertTrue(line!!.contains("候选：结构不合法"))
        assertTrue(line.contains("任务定义必须恰好有一个根节点"))
        assertTrue(!line.contains("已保留草稿"))
    }

    @Test
    fun `草稿弹窗只给节点数修订错误码与生成时间`() {
        val rows = LocalScheduleText.draftRows(
            CandidateRecord(
                planId = "plan-1",
                generatedAtMs = now - 60_000L,
                result = CandidateRecord.RESULT_CANDIDATE_CONFLICT,
                message = "候选任务 ID 已被占用",
                nodeCount = 12,
                revision = 7,
                // 草稿正文含任务标题：元数据行里绝不能出现。
                draft = "{\"nodes\":[{\"title\":\"换备件\"}]}",
            ),
            now,
        )

        assertEquals(4, rows.size)
        assertEquals("节点数" to "12 个", rows[0])
        assertEquals("模板修订" to "修订 7", rows[1])
        assertTrue(rows[2].second.startsWith("candidate_conflict"))
        assertTrue(rows[2].second.contains("候选冲突"))
        assertTrue(rows[3].first == "生成时间")
        assertTrue(rows.none { it.second.contains("换备件") })
    }

    @Test
    fun `非模板来源的草稿不给修订号`() {
        val rows = LocalScheduleText.draftRows(
            CandidateRecord(
                planId = "plan-1",
                generatedAtMs = now,
                result = CandidateRecord.RESULT_CANDIDATE_CONFLICT,
                message = "候选任务 ID 已被占用",
                draft = "{}",
            ),
            now,
        )

        assertEquals("节点数" to "未记录", rows[0])
        assertTrue(rows[1].second.contains("非模板来源"))
    }

}
