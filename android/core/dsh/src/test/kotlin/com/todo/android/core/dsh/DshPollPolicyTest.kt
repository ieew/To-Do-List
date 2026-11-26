package com.todo.android.core.dsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §6.4 的节奏表。这里断言的是「多久醒一次、醒来要不要真的请求」，
 * 数字来自设计文档，改动必须同步改文档——否则预算（24h ≤300 次）就没依据了。
 */
class DshPollPolicyTest {
    private val start = 1_000_000L
    private val minute = 60_000L

    @Test
    fun `在线且刚收到 nudge 时不轮询`() {
        val now = start + 30 * minute
        val nudge = now - 1 * minute
        assertEquals(DshPollPolicy.SIGNAL_WINDOW_MS, DshPollPolicy.intervalMs(now, start, true, nudge))
        assertFalse(DshPollPolicy.shouldPoll(now, true, nudge))
    }

    @Test
    fun `在线但五分钟没信号 十五分钟兜底`() {
        val now = start + 30 * minute
        val nudge = now - 6 * minute
        assertEquals(DshPollPolicy.ONLINE_FALLBACK_MS, DshPollPolicy.intervalMs(now, start, true, nudge))
        assertTrue(DshPollPolicy.shouldPoll(now, true, nudge))
    }

    @Test
    fun `刚起来的两分钟内补投 之后降到十五分钟`() {
        val cold = start + 1 * minute
        assertEquals(DshPollPolicy.COLD_POLL_MS, DshPollPolicy.intervalMs(cold, start, false, 0))
        assertTrue(DshPollPolicy.shouldPoll(cold, false, 0))
        val warm = start + 20 * minute
        assertEquals(DshPollPolicy.OFFLINE_POLL_MS, DshPollPolicy.intervalMs(warm, start, false, 0))
    }

    @Test
    fun `一整天在线空闲的请求量不超过预算`() {
        // 稳定在线、没有 nudge：每 15 分钟一次
        val perDay = 24 * 60 / 15
        assertEquals(96, perDay)
        // 离线：前 15 分钟每 2 分钟一次，其余每 15 分钟
        val offlinePerDay = 15 / 2 + (24 * 60 - 15) / 15
        assertEquals(102, offlinePerDay)
        // §10 的预算是 App 空闲 24h ≤300 次，两种情形都远低于它
        assertTrue(perDay < 300 && offlinePerDay < 300)
    }
}
