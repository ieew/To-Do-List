package com.todo.android.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 本地定时调度判定：这里决定「这一刻本机要不要提交、用哪个幂等键」。
 *
 * 每个用例对应验收清单里的一条排除规则，避免规则在实现里悄悄失效。
 */
class RecurrenceScheduleTest {
    private val due = 1_700_000_000_000L
    private val atDue = due + 1_000L

    private fun plan(
        planId: String = "plan-1",
        status: PlanStatus = PlanStatus.ACTIVE,
        executorKind: ExecutorKind = ExecutorKind.DEVICE,
        executorId: String? = "dev-1",
        executorEpoch: Int = 1,
        nextDueAtMs: Long? = due,
    ) = RecurrencePlan(
        planId = planId,
        workspaceId = "ws-1",
        name = "耗材检查",
        status = status,
        statusReason = null,
        executor = PlanExecutor(executorKind, executorId, executorEpoch),
        pendingExecutor = null,
        countLimit = 10,
        countUsed = 0,
        runCount = 0,
        nextDueAtMs = nextDueAtMs,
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

    private fun decide(
        plans: List<RecurrencePlan>,
        checkpoints: Map<String, ScheduleCheckpoint> = emptyMap(),
        thisDeviceId: String = "dev-1",
        nowMs: Long = atDue,
    ) = DeviceSchedulePolicy.decide(plans, thisDeviceId, nowMs, checkpoints)

    @Test
    fun `到点的本机计划提交一次且使用服务端给的下次触发作为幂等键`() {
        val decision = decide(listOf(plan()))

        assertEquals(1, decision.toSubmit.size)
        val trigger = decision.toSubmit.single()
        assertEquals("plan-1", trigger.planId)
        assertEquals("sched:$due", trigger.triggerKey)
        assertEquals(due, trigger.nextDueAtMs)
        assertTrue(decision.skipped.isEmpty())
    }

    @Test
    fun `执行方是服务器的计划本机不提交`() {
        val decision = decide(listOf(plan(executorKind = ExecutorKind.SERVER, executorId = null)))

        assertTrue(decision.toSubmit.isEmpty())
        assertEquals(
            ScheduleSkipReason.NOT_THIS_DEVICE,
            decision.skipped.single().reason,
        )
    }

    @Test
    fun `执行方是另一台设备时本机不提交`() {
        val decision = decide(listOf(plan(executorId = "dev-2")))

        assertTrue(decision.toSubmit.isEmpty())
        assertEquals(ScheduleSkipReason.NOT_THIS_DEVICE, decision.skipped.single().reason)
    }

    @Test
    fun `拿不到本机设备标识时一律不提交`() {
        val decision = decide(listOf(plan()), thisDeviceId = "")

        assertTrue(decision.toSubmit.isEmpty())
        assertEquals(ScheduleSkipReason.NOT_THIS_DEVICE, decision.skipped.single().reason)
    }

    @Test
    fun `非运行状态的计划不提交`() {
        val statuses = listOf(
            PlanStatus.PAUSED,
            PlanStatus.PAUSE_REQUESTED,
            PlanStatus.EXHAUSTED,
            PlanStatus.BLOCKED,
            PlanStatus.TRANSFERRING,
            PlanStatus.UNKNOWN,
        )
        statuses.forEach { status ->
            val decision = decide(listOf(plan(status = status)))
            assertTrue("$status 不应提交", decision.toSubmit.isEmpty())
            assertEquals("$status 跳过原因", ScheduleSkipReason.NOT_ACTIVE, decision.skipped.single().reason)
        }
    }

    @Test
    fun `没有下次触发时间的计划不提交`() {
        val decision = decide(listOf(plan(nextDueAtMs = null)))

        assertTrue(decision.toSubmit.isEmpty())
        assertEquals(ScheduleSkipReason.NO_NEXT_DUE, decision.skipped.single().reason)
    }

    @Test
    fun `未到点不提交`() {
        val decision = decide(listOf(plan()), nowMs = due - 1)

        assertTrue(decision.toSubmit.isEmpty())
        assertEquals(ScheduleSkipReason.NOT_DUE, decision.skipped.single().reason)
    }

    @Test
    fun `正好到点算到点`() {
        val decision = decide(listOf(plan()), nowMs = due)

        assertEquals(1, decision.toSubmit.size)
    }

    @Test
    fun `本地检查点里已提交过的键不再提交`() {
        val checkpoint = ScheduleCheckpoint(
            planId = "plan-1",
            nextDueAtMs = due,
            lastTriggerKey = "sched:$due",
            executorEpoch = 1,
            lastSubmittedAtMs = due - 1_000,
            lastCheckedAtMs = due - 1_000,
        )
        val decision = decide(listOf(plan()), checkpoints = mapOf("plan-1" to checkpoint))

        assertTrue(decision.toSubmit.isEmpty())
        assertEquals(ScheduleSkipReason.ALREADY_SUBMITTED, decision.skipped.single().reason)
    }

    @Test
    fun `服务端推进到下一个触发点后重新提交`() {
        // 上一轮已提交 sched:due，服务端把 next_due 推进到第二天。
        val nextDue = due + 86_400_000L
        val checkpoint = ScheduleCheckpoint(
            planId = "plan-1",
            nextDueAtMs = due,
            lastTriggerKey = "sched:$due",
            executorEpoch = 1,
            lastSubmittedAtMs = due,
            lastCheckedAtMs = due,
        )
        val decision = decide(
            plans = listOf(plan(nextDueAtMs = nextDue)),
            checkpoints = mapOf("plan-1" to checkpoint),
            nowMs = nextDue + 1,
        )

        assertEquals("sched:$nextDue", decision.toSubmit.single().triggerKey)
    }

    @Test
    fun `时钟回拨则本轮跳过`() {
        val checkpoint = ScheduleCheckpoint(
            planId = "plan-1",
            nextDueAtMs = due,
            lastTriggerKey = "sched:${due - 86_400_000L}",
            executorEpoch = 1,
            lastSubmittedAtMs = atDue,
            lastCheckedAtMs = atDue,
        )
        // 现在时间比上次检查水位早了 10 分钟：明显不是抖动。
        val decision = decide(
            plans = listOf(plan()),
            checkpoints = mapOf("plan-1" to checkpoint),
            nowMs = atDue - 600_000L,
        )

        assertTrue(decision.toSubmit.isEmpty())
        assertEquals(ScheduleSkipReason.CLOCK_ROLLBACK, decision.skipped.single().reason)
    }

    @Test
    fun `小幅时钟抖动不算回拨`() {
        val checkpoint = ScheduleCheckpoint(
            planId = "plan-1",
            lastTriggerKey = "sched:${due - 86_400_000L}",
            executorEpoch = 1,
            lastCheckedAtMs = atDue,
        )
        val decision = decide(
            plans = listOf(plan(nextDueAtMs = due - 10_000L)),
            checkpoints = mapOf("plan-1" to checkpoint),
            nowMs = atDue - 5_000L,
        )

        assertEquals(1, decision.toSubmit.size)
    }


    @Test
    fun `执行版本变化后旧检查点作废`() {
        // 交接确认后 epoch 加一：旧检查点里的「已提交键」不能继续抑制新一轮。
        val checkpoint = ScheduleCheckpoint(
            planId = "plan-1",
            nextDueAtMs = due,
            lastTriggerKey = "sched:$due",
            executorEpoch = 0,
            lastSubmittedAtMs = due,
            lastCheckedAtMs = due,
        )
        val decision = decide(
            plans = listOf(plan(executorEpoch = 1)),
            checkpoints = mapOf("plan-1" to checkpoint),
        )

        assertEquals("sched:$due", decision.toSubmit.single().triggerKey)
    }

    @Test
    fun `长时间未被唤醒时只提交当前触发点而不是补建历史触发点`() {
        // App 被冻结了三天：next_due 是一个已经过去很久的触发点，仍然只有一条提交。
        val frozen = due + 3 * 86_400_000L
        val decision = decide(listOf(plan()), nowMs = frozen)

        assertEquals(1, decision.toSubmit.size)
        assertEquals("sched:$due", decision.toSubmit.single().triggerKey)
    }

    @Test
    fun `多个计划混合时逐计划给出提交与跳过`() {
        val plans = listOf(
            plan(planId = "p-due"),
            plan(planId = "p-later", nextDueAtMs = due + 60_000L),
            plan(planId = "p-paused", status = PlanStatus.PAUSED),
            plan(planId = "p-server", executorKind = ExecutorKind.SERVER, executorId = null),
        )
        val decision = decide(plans)

        assertEquals(listOf("p-due"), decision.toSubmit.map { it.planId })
        assertEquals(
            listOf(
                "p-later" to ScheduleSkipReason.NOT_DUE,
                "p-paused" to ScheduleSkipReason.NOT_ACTIVE,
                "p-server" to ScheduleSkipReason.NOT_THIS_DEVICE,
            ),
            decision.skipped.map { it.planId to it.reason },
        )
    }

    @Test
    fun `计划顺序不影响判定结果`() {
        val plans = listOf(
            plan(planId = "p-a"),
            plan(planId = "p-b"),
        )
        val forward = decide(plans).toSubmit.map { it.planId }.toSet()
        val backward = decide(plans.reversed()).toSubmit.map { it.planId }.toSet()

        // 判定结果与输入顺序无关：同一批计划无论先后，提交集合相同。
        assertEquals(forward, backward)
    }

    @Test
    fun `触发键按协议格式生成与解析`() {
        assertEquals("sched:1700000000000", TriggerKeys.scheduled(1_700_000_000_000L))
        assertEquals(1_700_000_000_000L, TriggerKeys.scheduledAt("sched:1700000000000"))
        assertEquals("manual:abc", TriggerKeys.manual("abc"))

        assertNull(TriggerKeys.scheduledAt("manual:abc"))
        assertNull(TriggerKeys.scheduledAt("sched:"))
        assertNull(TriggerKeys.scheduledAt("sched:not-a-number"))
        assertFalse(TriggerKeys.isScheduled("manual:abc"))
        assertTrue(TriggerKeys.isScheduled("sched:1"))
    }

    @Test
    fun `整体时钟回拨检测跨计划生效`() {
        val checkpoints = mapOf(
            "p-a" to ScheduleCheckpoint(planId = "p-a", lastCheckedAtMs = atDue),
        )

        assertTrue(DeviceSchedulePolicy.isClockRolledBack(atDue - 3_600_000L, checkpoints))
        assertFalse(DeviceSchedulePolicy.isClockRolledBack(atDue + 1, checkpoints))
    }

    @Test
    fun `没有计划时什么也不提交`() {
        val decision = decide(emptyList())

        assertTrue(decision.toSubmit.isEmpty())
        assertTrue(decision.skipped.isEmpty())
        assertFalse(decision.hasWork)
    }

    @Test
    fun `本机调度状态与本机能力和计划状态一致`() {
        val available: DeviceExecutionCapability = DeviceExecutionCapability.Available
        val unavailable = DeviceExecutionCapability.Unavailable(DeviceExecutionBlocker.SDK_TOO_OLD)

        assertEquals(
            LocalScheduleAvailability.Enabled,
            DeviceSchedulePolicy.localAvailability(plan(), available, "dev-1"),
        )

        val lowSdk = DeviceSchedulePolicy.localAvailability(plan(), unavailable, "dev-1")
        assertTrue(lowSdk is LocalScheduleAvailability.Disabled)
        assertEquals(unavailable.reasonOrEmpty, lowSdk.reasonOrEmpty)

        assertEquals(
            "执行方不是本机",
            DeviceSchedulePolicy.localAvailability(plan(executorId = "dev-2"), available, "dev-1")
                .reasonOrEmpty,
        )
        assertEquals(
            "计划当前不可运行",
            DeviceSchedulePolicy.localAvailability(plan(status = PlanStatus.PAUSED), available, "dev-1")
                .reasonOrEmpty,
        )
    }

    @Test
    fun `失败退避从五分钟起逐次翻倍并封顶一小时`() {
        assertEquals(5 * 60_000L, ScheduleBackoff.delayFor(1))
        assertEquals(10 * 60_000L, ScheduleBackoff.delayFor(2))
        assertEquals(20 * 60_000L, ScheduleBackoff.delayFor(3))
        assertEquals(40 * 60_000L, ScheduleBackoff.delayFor(4))
        assertEquals(ScheduleBackoff.MAX_DELAY_MS, ScheduleBackoff.delayFor(5))
        assertEquals(ScheduleBackoff.MAX_DELAY_MS, ScheduleBackoff.delayFor(100))
        assertEquals(ScheduleBackoff.BASE_DELAY_MS, ScheduleBackoff.delayFor(0))
    }

    @Test
    fun `列表级本机调度状态只看有无所属本机的活动计划`() {
        val available: DeviceExecutionCapability = DeviceExecutionCapability.Available

        assertEquals(
            LocalScheduleAvailability.Enabled,
            DeviceSchedulePolicy.localAvailability(listOf(plan()), available, "dev-1"),
        )
        assertEquals(
            "尚未登记本机设备",
            DeviceSchedulePolicy.localAvailability(listOf(plan()), available, "").reasonOrEmpty,
        )
        // 本机有计划的副本但都暂停了：仍视为未启用。
        assertEquals(
            "当前没有指定本机执行的活动计划",
            DeviceSchedulePolicy.localAvailability(
                listOf(plan(status = PlanStatus.PAUSED), plan(planId = "p-2", executorId = "dev-2")),
                available,
                "dev-1",
            ).reasonOrEmpty,
        )
    }
}
