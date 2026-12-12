package com.todo.android.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 计划操作可用性：界面按钮的启用/禁用完全由这里决定，避免 UI 各自判断。
 */
class PlanActionPolicyTest {
    private val available: DeviceExecutionCapability = DeviceExecutionCapability.Available
    private val unavailable: DeviceExecutionCapability =
        DeviceExecutionCapability.Unavailable(DeviceExecutionBlocker.SDK_TOO_OLD)

    private fun plan(
        status: PlanStatus = PlanStatus.ACTIVE,
        executorKind: ExecutorKind = ExecutorKind.DEVICE,
        executorId: String? = "dev-1",
        countLimit: Int? = 10,
        countUsed: Int = 0,
    ) = RecurrencePlan(
        planId = "plan-1",
        workspaceId = "ws-1",
        name = "耗材检查",
        status = status,
        statusReason = null,
        executor = PlanExecutor(executorKind, executorId, 1),
        pendingExecutor = null,
        countLimit = countLimit,
        countUsed = countUsed,
        runCount = countUsed,
        nextDueAtMs = 1_700_000_000_000,
        trigger = "cron",
        cron = "0 9 * * 1",
        timezone = "Asia/Shanghai",
        mountTaskId = null,
        sourceKind = "inline",
        revision = 1,
        skipIfRunning = false,
        pausedAtMs = null,
        resumedAtMs = null,
        untilAt = null,
    )

    @Test
    fun `运行中且执行方是本机的设备才能提交轮次`() {
        val allowed = PlanActionPolicy.availability(
            plan(),
            PlanAction.SUBMIT_FROM_DEVICE,
            available,
            thisDeviceId = "dev-1",
            isOwner = true,
            canEdit = true,
        )
        assertTrue(allowed.allowed)
    }

    @Test
    fun `低版本设备即使被绑定也不能提交轮次`() {
        val denied = PlanActionPolicy.availability(
            plan(),
            PlanAction.SUBMIT_FROM_DEVICE,
            unavailable,
            thisDeviceId = "dev-1",
            isOwner = true,
            canEdit = true,
        )
        assertFalse(denied.allowed)
        assertEquals(DeviceExecutionBlocker.SDK_TOO_OLD.label, denied.reason)
    }

    @Test
    fun `执行方是服务器时本机不能提交`() {
        val denied = PlanActionPolicy.availability(
            plan(executorKind = ExecutorKind.SERVER, executorId = null),
            PlanAction.SUBMIT_FROM_DEVICE,
            available,
            thisDeviceId = "dev-1",
            isOwner = true,
            canEdit = true,
        )
        assertFalse(denied.allowed)
        assertTrue(denied.reason!!.contains("服务器"))
    }

    @Test
    fun `计划绑定的是另一台设备时本机不能提交`() {
        val denied = PlanActionPolicy.availability(
            plan(executorId = "dev-other"),
            PlanAction.SUBMIT_FROM_DEVICE,
            available,
            thisDeviceId = "dev-1",
            isOwner = true,
            canEdit = true,
        )
        assertFalse(denied.allowed)
        assertTrue(denied.reason!!.contains("不是本机"))
    }

    @Test
    fun `暂停中或交接中都不允许提交轮次`() {
        listOf(PlanStatus.PAUSED, PlanStatus.TRANSFERRING, PlanStatus.EXHAUSTED, PlanStatus.BLOCKED)
            .forEach { status ->
                val denied = PlanActionPolicy.availability(
                    plan(status = status),
                    PlanAction.SUBMIT_FROM_DEVICE,
                    available,
                    thisDeviceId = "dev-1",
                    isOwner = true,
                    canEdit = true,
                )
                assertFalse("$status 不应允许提交", denied.allowed)
            }
    }

    @Test
    fun `交接只有工作区所有者能做`() {
        // 请求在运行中可用；确认与放弃只在等待交接时可用，所以分两种状态断言。
        val running = plan()
        val transferring = plan(status = PlanStatus.TRANSFERRING)
        assertFalse(
            PlanActionPolicy.availability(running, PlanAction.TRANSFER_REQUEST, available, "dev-1", false, true).allowed,
        )
        assertTrue(
            PlanActionPolicy.availability(running, PlanAction.TRANSFER_REQUEST, available, "dev-1", true, true).allowed,
        )
        listOf(PlanAction.TRANSFER_CONFIRM, PlanAction.TRANSFER_ABORT).forEach { action ->
            assertFalse(
                PlanActionPolicy.availability(transferring, action, available, "dev-1", false, true).allowed,
            )
            assertTrue(
                PlanActionPolicy.availability(transferring, action, available, "dev-1", true, true).allowed,
            )
        }
    }

    @Test
    fun `交接期间不能再请求，确认与放弃只在等待中可用`() {
        val transferring = plan(status = PlanStatus.TRANSFERRING)
        assertFalse(
            PlanActionPolicy.availability(
                transferring,
                PlanAction.TRANSFER_REQUEST,
                available,
                "dev-1",
                isOwner = true,
                canEdit = true,
            ).allowed,
        )
        assertTrue(
            PlanActionPolicy.availability(
                transferring,
                PlanAction.TRANSFER_CONFIRM,
                available,
                "dev-1",
                isOwner = true,
                canEdit = true,
            ).allowed,
        )
        // 没有等待中的交接时，确认/放弃都不可用。
        assertFalse(
            PlanActionPolicy.availability(
                plan(),
                PlanAction.TRANSFER_CONFIRM,
                available,
                "dev-1",
                isOwner = true,
                canEdit = true,
            ).allowed,
        )
        assertFalse(
            PlanActionPolicy.availability(
                plan(),
                PlanAction.TRANSFER_ABORT,
                available,
                "dev-1",
                isOwner = true,
                canEdit = true,
            ).allowed,
        )
    }

    @Test
    fun `只读成员不能暂停或运行`() {
        listOf(PlanAction.PAUSE, PlanAction.RESUME, PlanAction.RUN_MANUAL, PlanAction.ADD_QUOTA, PlanAction.DELETE)
            .forEach { action ->
                val denied = PlanActionPolicy.availability(
                    plan(),
                    action,
                    available,
                    "dev-1",
                    isOwner = false,
                    canEdit = false,
                )
                assertFalse("$action 不应允许只读成员", denied.allowed)
                assertEquals("当前角色只能查看计划", denied.reason)
            }
    }

    @Test
    fun `额度用尽时恢复被拦下并提示追加次数`() {
        val denied = PlanActionPolicy.availability(
            plan(status = PlanStatus.PAUSED, countLimit = 3, countUsed = 3),
            PlanAction.RESUME,
            available,
            "dev-1",
            isOwner = true,
            canEdit = true,
        )
        assertFalse(denied.allowed)
        assertTrue(denied.reason!!.contains("追加次数"))
    }

    @Test
    fun `不限次数的计划剩余额度为空`() {
        val unlimited = plan(countLimit = null, countUsed = 7)
        assertEquals(null, unlimited.remainingQuota)
        assertEquals("已用 7 次 · 不限次数", unlimited.quotaLabel)
    }

    @Test
    fun `状态与执行方解析对未知值安全降级`() {
        assertEquals(PlanStatus.UNKNOWN, PlanStatus.fromCode(null))
        assertEquals(PlanStatus.UNKNOWN, PlanStatus.fromCode(""))
        assertEquals(PlanStatus.UNKNOWN, PlanStatus.fromCode("brand_new_status"))
        assertEquals(PlanStatus.TRANSFERRING, PlanStatus.fromCode("transferring"))
        assertEquals(ExecutorKind.UNKNOWN, ExecutorKind.fromCode("bogus"))
        assertEquals(ExecutorKind.SERVER, ExecutorKind.fromCode("server"))
    }

    @Test
    fun `额度展示与剩余次数按上限扣减`() {
        val snapshot = plan(countLimit = 5, countUsed = 2)
        assertEquals(3, snapshot.remainingQuota)
        assertEquals("已用 2 / 5 次", snapshot.quotaLabel)
        assertEquals(0, plan(countLimit = 5, countUsed = 99).remainingQuota)
    }

    // ---- 非执行方排队请求（协议 19.5） ----

    @Test
    fun `执行方是另一台设备时允许请求执行方运行`() {
        val allowed = PlanActionPolicy.availability(
            plan(executorKind = ExecutorKind.DEVICE, executorId = "dev-other"),
            PlanAction.REQUEST_EXECUTOR_RUN,
            available,
            thisDeviceId = "dev-1",
            isOwner = false,
            canEdit = true,
        )
        assertTrue(allowed.allowed)
    }

    @Test
    fun `本机就是执行方时不让排队，改用设备提交`() {
        val denied = PlanActionPolicy.availability(
            plan(executorKind = ExecutorKind.DEVICE, executorId = "dev-1"),
            PlanAction.REQUEST_EXECUTOR_RUN,
            available,
            thisDeviceId = "dev-1",
            isOwner = true,
            canEdit = true,
        )
        assertFalse(denied.allowed)
        assertTrue(denied.reason!!.contains("本机就是执行设备"))
    }

    @Test
    fun `服务器执行的计划不需要排队请求`() {
        val denied = PlanActionPolicy.availability(
            plan(executorKind = ExecutorKind.SERVER, executorId = null),
            PlanAction.REQUEST_EXECUTOR_RUN,
            available,
            thisDeviceId = "",
            isOwner = true,
            canEdit = true,
        )
        assertFalse(denied.allowed)
        assertTrue(denied.reason!!.contains("服务器执行"))
    }

    @Test
    fun `只读成员不能请求执行方运行`() {
        val denied = PlanActionPolicy.availability(
            plan(executorKind = ExecutorKind.DEVICE, executorId = "dev-other"),
            PlanAction.REQUEST_EXECUTOR_RUN,
            available,
            thisDeviceId = "dev-1",
            isOwner = false,
            canEdit = false,
        )
        assertFalse(denied.allowed)
        assertEquals("当前角色只能查看计划", denied.reason)
    }

    @Test
    fun `交接中或不可运行的计划不能排队请求`() {
        val transferring = PlanActionPolicy.availability(
            plan(status = PlanStatus.TRANSFERRING, executorKind = ExecutorKind.DEVICE, executorId = "dev-other"),
            PlanAction.REQUEST_EXECUTOR_RUN,
            available,
            thisDeviceId = "dev-1",
            isOwner = true,
            canEdit = true,
        )
        assertFalse(transferring.allowed)
        assertTrue(transferring.reason!!.contains("交接"))

        val paused = PlanActionPolicy.availability(
            plan(status = PlanStatus.PAUSED, executorKind = ExecutorKind.DEVICE, executorId = "dev-other"),
            PlanAction.REQUEST_EXECUTOR_RUN,
            available,
            thisDeviceId = "dev-1",
            isOwner = true,
            canEdit = true,
        )
        assertFalse(paused.allowed)
        assertTrue(paused.reason!!.contains("不可运行"))
    }
}
