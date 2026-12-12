package com.todo.android.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 错误码 → 中文提示。
 *
 * 只按 code 分支：服务端 message 是开发用的英文/中文混杂，不能当作业务判断依据；
 * 这里断言关键 code 都有稳定中文，且未知码不会被当成可重试。
 */
class RecurrenceErrorTest {
    @Test
    fun `要求覆盖的关键错误码都有中文提示`() {
        // 需求点名的四个：额度耗尽、暂停、执行方不可用、交接进行中。
        val required = listOf(
            RecurrenceErrorCodes.PLAN_EXHAUSTED,
            RecurrenceErrorCodes.PLAN_PAUSED,
            RecurrenceErrorCodes.PLAN_EXECUTOR_UNAVAILABLE,
            RecurrenceErrorCodes.TRANSFER_IN_PROGRESS,
        )
        required.forEach { code ->
            val text = recurrenceMessage(code)
            assertTrue("$code 缺少中文提示", !text.isNullOrBlank())
            assertTrue("$code 的提示应为中文", text!!.any { it.code in 0x4E00..0x9FFF })
        }
    }

    @Test
    fun `计划拒绝映射为不可重试的领域错误`() {
        val error = recurrenceErrorFor(RecurrenceErrorCodes.PLAN_EXHAUSTED)
        assertTrue(error is RecurrenceRejected)
        assertEquals("plan_exhausted", error.code)
        assertEquals("计划额度已用尽或已到截止时间，请追加次数", error.message)
        assertFalse("业务拒绝不应被当作可重试", error.retryable)
    }

    @Test
    fun `设备身份错误码也走中文映射`() {
        assertEquals("设备签名校验失败，请重新登记设备密钥", recurrenceMessage(RecurrenceErrorCodes.INVALID_SIGNATURE))
        assertEquals("设备尚未登记公钥，请先完成设备登记", recurrenceMessage(RecurrenceErrorCodes.DEVICE_KEY_MISSING))
        assertEquals("设备挑战已过期，请重试", recurrenceMessage(RecurrenceErrorCodes.CHALLENGE_EXPIRED))
    }

    @Test
    fun `网络与鉴权错误交给通用映射并保留可重试语义`() {
        assertTrue(recurrenceErrorFor("network_error", "连接超时") is DomainError.Retryable)
        assertTrue(recurrenceErrorFor("internal_error") is DomainError.Retryable)
        assertTrue(recurrenceErrorFor("unauthorized") is DomainError.Terminal.Unauthorized)
        assertTrue(recurrenceErrorFor("forbidden") is DomainError.Terminal.Forbidden)
    }

    @Test
    fun `未知错误码不吞掉且按不可重试处理`() {
        val error = recurrenceErrorFor("something_new_for_server", null)
        assertFalse(error.retryable)
        assertTrue(error.message!!.contains("something_new_for_server"))
    }

    @Test
    fun `未收录的错误码返回 null 而不是空串`() {
        assertEquals(null, recurrenceMessage("unknown_code"))
    }
}
