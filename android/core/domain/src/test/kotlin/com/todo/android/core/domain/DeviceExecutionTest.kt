package com.todo.android.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设备执行能力判定：低版本设备必须降级为「只能管理计划」。
 *
 * 这是 Keystore 不可用的环境里唯一能真实断言的部分——真正的密钥生成在真机上，
 * 单测只覆盖「版本门槛」与「探测结论 → 界面结论」的映射。
 */
class DeviceExecutionTest {
    @Test
    fun `API 33 以下一律不发放设备执行权`() {
        // 覆盖所有早于 Android 13 的 API：即使探测结果说「支持」也不能放行，
        // 因为系统 Keystore 根本没有 Ed25519 私钥可用。
        val tooOld = listOf(19, 21, 23, 26, 28, 29, 30, 31, 32)
        tooOld.forEach { sdk ->
            val capability = DeviceExecution.evaluate(sdk, DeviceKeyProbe.SUPPORTED)
            assertTrue("API $sdk 不应获得设备执行权", capability is DeviceExecutionCapability.Unavailable)
            assertEquals(
                DeviceExecutionBlocker.SDK_TOO_OLD,
                (capability as DeviceExecutionCapability.Unavailable).blocker,
            )
            assertFalse(capability.isAvailable)
        }
    }

    @Test
    fun `API 33 且密钥可用才允许设备执行`() {
        val capability = DeviceExecution.evaluate(33, DeviceKeyProbe.SUPPORTED)
        assertTrue(capability is DeviceExecutionCapability.Available)
        assertTrue(capability.isAvailable)
        assertEquals("", capability.reasonOrEmpty)
    }

    @Test
    fun `API 33 但未探测时给出等待原因`() {
        val capability = DeviceExecution.evaluate(33, DeviceKeyProbe.NOT_PROBED)
        assertEquals(
            DeviceExecutionBlocker.PROBE_PENDING,
            (capability as DeviceExecutionCapability.Unavailable).blocker,
        )
        assertTrue(capability.reasonOrEmpty.isNotBlank())
    }

    @Test
    fun `系统不支持与生成失败要区分文案`() {
        val unsupported = DeviceExecution.evaluate(34, DeviceKeyProbe.UNSUPPORTED)
        val failed = DeviceExecution.evaluate(34, DeviceKeyProbe.FAILED)
        assertEquals(
            DeviceExecutionBlocker.KEYSTORE_UNSUPPORTED,
            (unsupported as DeviceExecutionCapability.Unavailable).blocker,
        )
        assertEquals(
            DeviceExecutionBlocker.KEY_GENERATION_FAILED,
            (failed as DeviceExecutionCapability.Unavailable).blocker,
        )
        assertTrue(unsupported.reasonOrEmpty != failed.reasonOrEmpty)
    }

    @Test
    fun `最低版本常量与 AndroidKeyStore 的 Ed25519 上线版本一致`() {
        assertEquals(33, DeviceExecution.MIN_ED25519_SDK)
    }
}
