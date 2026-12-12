package com.todo.android.core.sync

import com.todo.android.core.data.db.LocalPrefDao
import com.todo.android.core.data.db.LocalPrefEntity
import com.todo.android.core.data.repository.DeviceIdentity
import com.todo.android.core.data.repository.WallClock
import com.todo.android.core.data.schedule.LocalScheduleState
import com.todo.android.core.data.schedule.LocalScheduleStateStore
import com.todo.android.core.data.schedule.RecurrenceCheckpointStore
import com.todo.android.core.domain.DeviceKeyProbe
import com.todo.android.core.domain.ExecutorKind
import com.todo.android.core.domain.PlanExecutor
import com.todo.android.core.domain.PlanStatus
import com.todo.android.core.domain.RecurrencePlan
import com.todo.android.core.domain.ScheduleCheckpoint
import com.todo.android.core.domain.ScheduleBackoff
import com.todo.android.core.network.ApiFailure
import com.todo.android.core.network.ApiResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设备本地调度用例：用内存 fake 跑完整流程。
 *
 * 覆盖「提交成功 → 检查点落盘 → 重启后不重复提交」这条主路径，以及
 * 网络失败退避、业务拒绝、低版本降级、未登录这几种边界。
 */
class DeviceScheduleRunnerTest {
    private val due = 1_700_000_000_000L
    private val now = due + 1_000L

    private val gateway = FakeGateway()
    private val checkpoints = FakeCheckpointStore()
    private val stateDao = FakeLocalPrefDao()
    private val stateStore = LocalScheduleStateStore(stateDao)
    private val identity = FakeIdentity()
    private val signer = FakeSigner()

    private fun runner(clockMs: Long = now) = DeviceScheduleRunner(
        gateway = gateway,
        checkpointStore = checkpoints,
        stateStore = stateStore,
        identity = identity,
        signer = signer,
        clock = WallClock { clockMs },
    )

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

    @Test
    fun `到点计划提交一次并写入检查点与本地状态`() = runBlocking {
        gateway.plans = listOf(plan())
        gateway.ack = ScheduledRunAck(created = true, nextDueAtMs = due + 86_400_000L, countUsed = 1)

        val report = runner().run(ScheduleTriggerSource.FOREGROUND)

        assertEquals(1, report.submitted)
        assertEquals(0, report.skipped)
        assertEquals(listOf("plan-1" to "sched:$due"), gateway.submitted)
        // 本地展开候选的参考时刻就是本轮触发点：重试不会算出另一棵树。
        assertEquals(listOf(due), gateway.submittedReferenceMs)
        val checkpoint = checkpoints.stored["plan-1"]
        assertNotNull(checkpoint)
        assertEquals("sched:$due", checkpoint!!.lastTriggerKey)
        assertEquals(due + 86_400_000L, checkpoint.nextDueAtMs)
        assertEquals(1, checkpoint.executorEpoch)

        val state = stateStore.current()
        assertEquals(now, state.lastCheckAtMs)
        assertEquals(1, state.lastSubmitted)
        assertNull(state.nextAttemptAtMs)
        assertEquals("foreground", state.lastSource)
    }

    @Test
    fun `App 重启后不会重复提交同一个触发点`() = runBlocking {
        gateway.plans = listOf(plan())
        gateway.ack = ScheduledRunAck(created = true, nextDueAtMs = due + 86_400_000L)

        runner().run(ScheduleTriggerSource.FOREGROUND)
        // 新实例 = 进程重启：检查点仍在，因此这一轮只跳过，不发第二次提交。
        val second = runner(clockMs = now + 1_000L).run(ScheduleTriggerSource.BACKGROUND)

        assertEquals(1, gateway.submitted.size)
        assertEquals(1, second.skipped)
        assertTrue(second.deferred.not())
    }

    @Test
    fun `服务端推进到下一个触发点后再次提交`() = runBlocking {
        gateway.plans = listOf(plan())
        gateway.ack = ScheduledRunAck(created = true, nextDueAtMs = due + 86_400_000L)
        runner().run(ScheduleTriggerSource.FOREGROUND)

        // 服务端把 next_due 推到第二天，时间也走到那之后。
        val nextDue = due + 86_400_000L
        gateway.plans = listOf(plan(nextDueAtMs = nextDue))
        val later = runner(clockMs = nextDue + 500L).run(ScheduleTriggerSource.BACKGROUND)

        assertEquals(1, later.submitted)
        assertEquals(
            listOf("sched:$due", "sched:$nextDue"),
            gateway.submitted.map { it.second },
        )
    }

    @Test
    fun `网络失败进入退避且不写已提交键`() = runBlocking {
        gateway.plans = listOf(plan())
        gateway.submitFailure = ApiFailure(code = "network_error", message = "连接超时", retryable = true)

        val report = runner().run(ScheduleTriggerSource.FOREGROUND)

        assertTrue(report.retryableFailure)
        assertEquals(0, report.submitted)
        val checkpoint = checkpoints.stored["plan-1"]
        assertNotNull(checkpoint)
        assertNull("网络失败不能把触发点标记为已提交", checkpoint!!.lastTriggerKey)

        val state = stateStore.current()
        assertEquals(1, state.consecutiveFailures)
        assertNotNull(state.nextAttemptAtMs)
        assertEquals(now + ScheduleBackoff.delayFor(1), state.nextAttemptAtMs)
    }

    @Test
    fun `退避期内不再发请求`() = runBlocking {
        gateway.plans = listOf(plan())
        gateway.submitFailure = ApiFailure(code = "network_error", message = "连接超时", retryable = true)
        runner().run(ScheduleTriggerSource.FOREGROUND)
        val callsAfterFailure = gateway.loadCalls

        val second = runner(clockMs = now + 30_000L).run(ScheduleTriggerSource.FOREGROUND)

        assertTrue(second.deferred)
        assertEquals("退避期内不应该再拉计划", callsAfterFailure, gateway.loadCalls)
        assertEquals(1, gateway.submitted.size)
    }

    @Test
    fun `业务拒绝记入状态但下次仍会用同一个幂等键重试`() = runBlocking {
        gateway.plans = listOf(plan())
        gateway.submitFailure = ApiFailure(
            code = "plan_quota_exhausted",
            message = "额度已用尽",
            retryable = false,
        )

        val report = runner().run(ScheduleTriggerSource.FOREGROUND)

        assertEquals(1, report.rejected)
        assertEquals("额度已用尽", report.lastError)
        assertNull(checkpoints.stored["plan-1"]?.lastTriggerKey)

        // 退避结束后再检查：同一个 sched 键会重新提交（服务端幂等，不怕重复）。
        gateway.submitFailure = null
        gateway.ack = ScheduledRunAck(created = true, nextDueAtMs = due + 86_400_000L)
        val retry = runner(clockMs = now + ScheduleBackoff.delayFor(1) + 1).run(
            ScheduleTriggerSource.FOREGROUND,
        )

        assertEquals(1, retry.submitted)
        assertEquals(listOf("sched:$due", "sched:$due"), gateway.submitted.map { it.second })
    }

    @Test
    fun `拉取计划失败时按可重试标记返回`() = runBlocking {
        gateway.loadFailure = ApiFailure(code = "network_error", message = "网络不可用", retryable = true)

        val report = runner().run(ScheduleTriggerSource.BACKGROUND)

        assertTrue(report.retryableFailure)
        assertEquals(0, gateway.submitted.size)
        assertEquals("网络不可用", stateStore.current().lastError)
    }

    @Test
    fun `低版本设备不参与设备执行`() = runBlocking {
        gateway.plans = listOf(plan())
        signer.probe = DeviceKeyProbe.UNSUPPORTED

        val report = runner().run(ScheduleTriggerSource.FOREGROUND)

        assertEquals(0, report.submitted)
        assertTrue(gateway.submitted.isEmpty())
        assertEquals("低版本设备不应该去拉计划", 0, gateway.loadCalls)
        assertTrue(stateStore.current().lastResult.contains("不能作为执行设备"))
    }

    @Test
    fun `未登录时什么也不做`() = runBlocking {
        identity.workspaceId = null
        gateway.plans = listOf(plan())

        val report = runner().run(ScheduleTriggerSource.FOREGROUND)

        assertEquals(0, report.submitted)
        assertTrue(gateway.submitted.isEmpty())
        assertEquals(0, gateway.loadCalls)
    }

    @Test
    fun `执行方不是本机时不提交`() = runBlocking {
        gateway.plans = listOf(plan(executorId = "dev-2"))

        val report = runner().run(ScheduleTriggerSource.FOREGROUND)

        assertEquals(0, report.submitted)
        assertEquals(1, report.skipped)
        assertTrue(gateway.submitted.isEmpty())
    }

    @Test
    fun `服务端按幂等键返回原轮次时记为重放而不是新提交`() = runBlocking {
        gateway.plans = listOf(plan())
        gateway.ack = ScheduledRunAck(created = false, nextDueAtMs = due + 86_400_000L)

        val report = runner().run(ScheduleTriggerSource.BACKGROUND)

        assertEquals(0, report.submitted)
        assertEquals(1, report.duplicates)
        assertEquals("sched:$due", checkpoints.stored["plan-1"]?.lastTriggerKey)
    }

    // ---- fakes ----

    private class FakeGateway : DevicePlanGateway {
        var plans: List<RecurrencePlan> = emptyList()
        var ack: ScheduledRunAck = ScheduledRunAck()
        var loadFailure: ApiFailure? = null
        var submitFailure: ApiFailure? = null
        var loadCalls = 0
        val submitted = ArrayList<Pair<String, String>>()

        /** 每次提交带的候选参考时刻（应为该触发点 `next_due_ms`）。 */
        val submittedReferenceMs = ArrayList<Long>()

        override suspend fun loadPlans(workspaceId: String): ApiResult<List<RecurrencePlan>> {
            loadCalls += 1
            loadFailure?.let { return ApiResult.Failure(it) }
            return ApiResult.Success(plans)
        }

        override suspend fun submitScheduledRun(
            workspaceId: String,
            plan: RecurrencePlan,
            deviceId: String,
            triggerKey: String,
            referenceMs: Long,
        ): ApiResult<ScheduledRunAck> {
            submitted += plan.planId to triggerKey
            submittedReferenceMs += referenceMs
            submitFailure?.let { return ApiResult.Failure(it) }
            return ApiResult.Success(ack)
        }
    }

    private class FakeCheckpointStore : RecurrenceCheckpointStore {
        val stored = HashMap<String, ScheduleCheckpoint>()

        override suspend fun load(workspaceId: String): Map<String, ScheduleCheckpoint> =
            stored.toMap()

        override suspend fun save(workspaceId: String, checkpoint: ScheduleCheckpoint) {
            stored[checkpoint.planId] = checkpoint
        }

        override suspend fun pruneExcept(workspaceId: String, planIds: List<String>) {
            if (planIds.isEmpty()) return
            stored.keys.retainAll(planIds.toSet())
        }
    }

    private class FakeLocalPrefDao : LocalPrefDao {
        private val values = HashMap<String, String>()
        private val flow = MutableStateFlow<String?>(null)

        override suspend fun get(key: String): String? = values[key]

        override fun observe(key: String): Flow<String?> = flow

        override suspend fun put(entity: LocalPrefEntity) {
            values[entity.key] = entity.value
            flow.value = entity.value
        }
    }

    private class FakeIdentity : DeviceIdentity {
        var workspaceId: String? = "ws-1"
        var device: String = "dev-1"

        override suspend fun deviceId(): String = device

        override suspend fun activeWorkspaceId(): String? = workspaceId
    }

    private class FakeSigner : DeviceSigner {
        var probe: DeviceKeyProbe = DeviceKeyProbe.SUPPORTED

        override suspend fun ensureKey(): DeviceKeyProbe = probe

        override suspend fun publicKeyHex(): String? = "00".repeat(32)

        override suspend fun signHex(message: String): String? = "11".repeat(64)
    }
}
