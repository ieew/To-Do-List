package com.todo.android.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 手动请求（排队态）的领域判定与文案。
 *
 * 服务端只给 `status` 字符串；界面靠这里统一翻译，避免列表卡与详情页说法不一致。
 */
class PlanRunRequestTest {
    private fun request(
        requestId: String = "req-1",
        status: String = PlanRunRequestStatus.PENDING,
        createdAtMs: Long = 1_000,
    ) = PlanRunRequest(
        requestId = requestId,
        planId = "plan-1",
        requestedBy = "user-1",
        status = status,
        createdAtMs = createdAtMs,
    )

    @Test
    fun `只有 pending 可以取消`() {
        assertTrue(PlanRunRequestPolicy.cancelable(request()))
        assertFalse(PlanRunRequestPolicy.cancelable(request(status = PlanRunRequestStatus.CANCELLED)))
        assertFalse(PlanRunRequestPolicy.cancelable(request(status = PlanRunRequestStatus.DONE)))
    }

    @Test
    fun `状态文案`() {
        assertEquals("等待执行设备处理", request().statusLabel)
        assertEquals("已取消", request(status = PlanRunRequestStatus.CANCELLED).statusLabel)
        assertEquals("已处理", request(status = PlanRunRequestStatus.DONE).statusLabel)
        assertEquals("处理失败", request(status = PlanRunRequestStatus.FAILED).statusLabel)
        // 服务端新增状态原样展示，不吞掉。
        assertEquals("expired", request(status = "expired").statusLabel)
        assertEquals("未知", request(status = "").statusLabel)
    }

    @Test
    fun `排队提示明确说明还没开始跑`() {
        assertEquals("已排队，等待执行设备处理", PlanRunRequestPolicy.QUEUED_MESSAGE)
    }

    @Test
    fun `没有待处理请求时列表卡不占位`() {
        assertNull(PlanRunRequestPolicy.summaryLine(emptyList()))
        assertNull(
            PlanRunRequestPolicy.summaryLine(
                listOf(request(status = PlanRunRequestStatus.CANCELLED)),
            ),
        )
    }

    @Test
    fun `待处理请求给出条数与取消入口`() {
        val requests = listOf(
            request("req-1"),
            request("req-2"),
            request("req-3", status = PlanRunRequestStatus.DONE),
        )
        assertEquals(2, PlanRunRequestPolicy.pendingCount(requests))
        assertEquals(
            "2 条运行请求等待执行设备处理",
            PlanRunRequestPolicy.summaryLine(requests),
        )
        assertEquals(
            "已排队，等待执行设备处理（2 条，可在详情页取消）",
            PlanRunRequestPolicy.summaryLine(requests, localRequestIds = setOf("req-2")),
        )
    }

    @Test
    fun `详情页标题带上待处理条数`() {
        assertEquals("运行请求", PlanRunRequestPolicy.sectionTitle(emptyList()))
        assertEquals(
            "运行请求（1 条待处理）",
            PlanRunRequestPolicy.sectionTitle(listOf(request(), request("req-2", status = "done"))),
        )
    }

    @Test
    fun `按创建时间稳定排序`() {
        val sorted = PlanRunRequest.sortByCreated(
            listOf(
                request("req-2", createdAtMs = 2_000),
                request("req-1", createdAtMs = 1_000),
                request("req-3", createdAtMs = 2_000),
            ),
        )
        assertEquals(listOf("req-1", "req-2", "req-3"), sorted.map { it.requestId })
    }
}
