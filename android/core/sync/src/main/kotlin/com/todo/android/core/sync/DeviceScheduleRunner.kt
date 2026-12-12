package com.todo.android.core.sync

import android.util.Log
import com.todo.android.core.data.repository.DeviceIdentity
import com.todo.android.core.data.repository.WallClock
import com.todo.android.core.data.schedule.LocalScheduleState
import com.todo.android.core.data.schedule.LocalScheduleStateStore
import com.todo.android.core.data.schedule.RecurrenceCheckpointStore
import com.todo.android.core.domain.DeviceKeyProbe
import com.todo.android.core.domain.DeviceSchedulePolicy
import com.todo.android.core.domain.RecurrencePlan
import com.todo.android.core.domain.ScheduleBackoff
import com.todo.android.core.domain.ScheduleCheckpoint
import com.todo.android.core.domain.ScheduleSkip
import com.todo.android.core.network.ApiResult
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 一次设备提交的服务端回执。
 *
 * 只保留调度需要的字段：是否新生成（`created=false` 表示服务端按幂等键返回原轮次）、
 * 推进后的下次触发、累计用量。界面与日志都不需要轮次正文。
 */
data class ScheduledRunAck(
    val created: Boolean = false,
    val nextDueAtMs: Long? = null,
    val countUsed: Int? = null,
    val status: String = "",
)

/**
 * 本机调度依赖的「读计划 + 提交轮次」端口。
 *
 * 由 [RecurrenceManager] 实现；抽成接口是为了让调度用例能在单测里用内存 fake
 * 跑完整流程（成功、网络失败、业务拒绝、去重），不必起 HTTP。
 */
interface DevicePlanGateway {
    suspend fun loadPlans(workspaceId: String): ApiResult<List<RecurrencePlan>>

    /**
     * 按协议 19.7 提交一轮（`trigger_kind` 固定为 `cron`）。
     *
     * [plan] 带着来源定义：设备作为执行方时要先在本地展开候选，模板来源还要按
     * [RecurrencePlan.sourceId] 另取模板定义。`referenceMs` 是本轮触发时刻
     * （`next_due_ms`），相对时间以它换算，保证同一触发点重复提交得到同一棵树。
     */
    suspend fun submitScheduledRun(
        workspaceId: String,
        plan: RecurrencePlan,
        deviceId: String,
        triggerKey: String,
        referenceMs: Long,
    ): ApiResult<ScheduledRunAck>
}

/** 检查来源：前台每分钟、后台 WorkManager 兜底。两者共用一套判定与检查点。 */
enum class ScheduleTriggerSource(val code: String, val label: String) {
    FOREGROUND("foreground", "前台检查"),
    BACKGROUND("background", "后台兜底"),
}

/** 本轮检查的汇总，供 Worker 决定是否重试、供界面展示。 */
data class ScheduleRunReport(
    val submitted: Int = 0,
    val duplicates: Int = 0,
    val rejected: Int = 0,
    val skipped: Int = 0,
    val retryableFailure: Boolean = false,
    val deferred: Boolean = false,
    val message: String = "",
    val lastError: String? = null,
) {
    val submittedAnything: Boolean get() = submitted > 0 || duplicates > 0
}

/**
 * 指定设备执行的本地调度用例。
 *
 * 职责边界很清楚：判定交给领域层纯函数 [DeviceSchedulePolicy]，这里只负责
 * 「取输入 → 提交 → 落检查点 → 记日志与状态」。
 *
 * 日志只写计划 ID、触发键与结果，**不写任务正文、不写设备私钥**；
 * 私钥始终留在 AndroidKeyStore，本类只经 [DeviceSigner] 拿到签名。
 */
@Singleton
class DeviceScheduleRunner @Inject constructor(
    private val gateway: DevicePlanGateway,
    private val checkpointStore: RecurrenceCheckpointStore,
    private val stateStore: LocalScheduleStateStore,
    private val identity: DeviceIdentity,
    private val signer: DeviceSigner,
    private val clock: WallClock,
) {
    /** 前台与后台可能同时醒来：串行化，避免同一触发点被并发提交两次。 */
    private val mutex = Mutex()

    suspend fun run(source: ScheduleTriggerSource): ScheduleRunReport = mutex.withLock {
        val now = clock.nowMs()
        runLocked(source, now)
    }

    private suspend fun runLocked(source: ScheduleTriggerSource, nowMs: Long): ScheduleRunReport {
        // 1. 低版本/密钥不可用的设备按既有降级逻辑不参与设备执行。
        val probe = signer.ensureKey()
        if (probe != DeviceKeyProbe.SUPPORTED) {
            Log.i(TAG, "结果=跳过（本机不能作为执行设备 probe=$probe）")
            return finish(
                source = source,
                nowMs = nowMs,
                report = ScheduleRunReport(message = "本机不能作为执行设备，未参与调度"),
            )
        }

        // 2. 没有账号/工作区时无事可做；这不算失败，也不要退避。
        val workspaceId = identity.activeWorkspaceId().orEmpty()
        if (workspaceId.isBlank()) {
            Log.i(TAG, "结果=跳过（未登录或没有活动工作区）")
            return finish(
                source = source,
                nowMs = nowMs,
                report = ScheduleRunReport(message = "未登录，本机调度未运行"),
            )
        }
        val deviceId = identity.deviceId()
        if (deviceId.isBlank()) {
            Log.i(TAG, "结果=跳过（本机设备标识为空）")
            return finish(
                source = source,
                nowMs = nowMs,
                report = ScheduleRunReport(message = "尚未登记本机设备，本机调度未运行"),
            )
        }

        // 3. 退避期内连请求都不发：失败后不该每分钟撞一次服务器。
        val state = stateStore.current()
        if (!state.canAttemptAt(nowMs)) {
            Log.i(TAG, "结果=跳过（退避中，下次允许 $state.nextAttemptAtMs）")
            return ScheduleRunReport(
                deferred = true,
                message = "调度失败后退避中，稍后自动重试",
            )
        }

        // 4. 拉计划：失败按可重试/不可重试区分，并记状态。
        val plans = when (val result = gateway.loadPlans(workspaceId)) {
            is ApiResult.Success -> result.value
            is ApiResult.Failure -> {
                Log.w(
                    TAG,
                    "结果=网络失败（拉取计划 code=${result.failure.code} retryable=${result.failure.retryable}）",
                )
                return finish(
                    source = source,
                    nowMs = nowMs,
                    report = ScheduleRunReport(
                        retryableFailure = result.failure.retryable,
                        message = "拉取计划失败：${result.failure.message}",
                        lastError = result.failure.message,
                    ),
                    // 拉取失败同样要退避：否则前台每分钟都会再撞一次服务端。
                    failures = state.consecutiveFailures + 1,
                )
            }
        }

        // 5. 判定（纯函数），再逐个提交到点的那一轮。
        val checkpoints = checkpointStore.load(workspaceId)
        val decision = DeviceSchedulePolicy.decide(plans, deviceId, nowMs, checkpoints)

        decision.skipped.forEach { skip ->
            Log.i(TAG, describeSkip(skip))
        }

        var submitted = 0
        var duplicates = 0
        var rejected = 0
        var retryableFailure = false
        var lastError: String? = null
        var failures = state.consecutiveFailures

        // 本地展开候选需要计划来源（定义、模板 ID），先按 ID 建索引。
        val plansById = plans.associateBy { it.planId }

        for (trigger in decision.toSubmit) {
            val plan = plansById[trigger.planId] ?: continue
            when (
                val result = gateway.submitScheduledRun(
                    workspaceId = workspaceId,
                    plan = plan,
                    deviceId = deviceId,
                    triggerKey = trigger.triggerKey,
                    referenceMs = trigger.nextDueAtMs,
                )
            ) {
                is ApiResult.Success -> {
                    val ack = result.value
                    if (ack.created) submitted++ else duplicates++
                    failures = 0
                    checkpointStore.save(
                        workspaceId,
                        ScheduleCheckpoint(
                            planId = trigger.planId,
                            nextDueAtMs = ack.nextDueAtMs ?: trigger.nextDueAtMs,
                            lastTriggerKey = trigger.triggerKey,
                            executorEpoch = trigger.executorEpoch,
                            lastSubmittedAtMs = nowMs,
                            lastCheckedAtMs = nowMs,
                            lastResult = if (ack.created) RESULT_SUBMITTED else RESULT_DUPLICATE,
                            lastErrorCode = null,
                            failures = 0,
                        ),
                    )
                    Log.i(
                        TAG,
                        "计划 ${trigger.planId} 触发键 ${trigger.triggerKey} " +
                            "结果=${if (ack.created) "已提交" else "服务端已存在（幂等重放）"} " +
                            "nextDue=${ack.nextDueAtMs ?: trigger.nextDueAtMs}",
                    )
                }

                is ApiResult.Failure -> {
                    lastError = result.failure.message
                    if (result.failure.retryable) {
                        // 可重试：不写 lastTriggerKey，下次用同一个幂等键重来。
                        retryableFailure = true
                        failures += 1
                        checkpointStore.save(
                            workspaceId,
                            checkpointAfterFailure(
                                planId = trigger.planId,
                                triggerKey = null,
                                nextDueAtMs = trigger.nextDueAtMs,
                                executorEpoch = trigger.executorEpoch,
                                nowMs = nowMs,
                                failures = failures,
                                result = RESULT_NETWORK_FAILURE,
                                errorCode = result.failure.code,
                                previous = checkpoints[trigger.planId],
                            ),
                        )
                        Log.w(
                            TAG,
                            "计划 ${trigger.planId} 触发键 ${trigger.triggerKey} " +
                                "结果=网络失败 code=${result.failure.code}",
                        )
                    } else {
                        // 业务拒绝：服务端给出明确结论，不退避内狂撞，但也不永久屏蔽该触发点，
                        // 否则用户补额度/恢复计划后这一轮会被本地静默吞掉。
                        rejected++
                        failures += 1
                        checkpointStore.save(
                            workspaceId,
                            checkpointAfterFailure(
                                planId = trigger.planId,
                                triggerKey = null,
                                nextDueAtMs = trigger.nextDueAtMs,
                                executorEpoch = trigger.executorEpoch,
                                nowMs = nowMs,
                                failures = failures,
                                result = RESULT_REJECTED,
                                errorCode = result.failure.code,
                                previous = checkpoints[trigger.planId],
                            ),
                        )
                        Log.w(
                            TAG,
                            "计划 ${trigger.planId} 触发键 ${trigger.triggerKey} " +
                                "结果=被拒绝 code=${result.failure.code} message=${result.failure.message}",
                        )
                    }
                }
            }
        }

        // 6. 清理服务端已经没有的计划，避免检查点无限增长。
        checkpointStore.pruneExcept(workspaceId, plans.map { it.planId })

        val message = summary(submitted, duplicates, rejected, decision.skipped.size)
        Log.i(TAG, "本轮结束：$message（来源=${source.label}）")

        return finish(
            source = source,
            nowMs = nowMs,
            report = ScheduleRunReport(
                submitted = submitted,
                duplicates = duplicates,
                rejected = rejected,
                skipped = decision.skipped.size,
                retryableFailure = retryableFailure,
                message = message,
                lastError = lastError,
            ),
            failures = if (retryableFailure || rejected > 0) failures else 0,
        )
    }

    /** 失败后写检查点：保留上一次的成功键，只更新本地水位与失败计数。 */
    private fun checkpointAfterFailure(
        planId: String,
        triggerKey: String?,
        nextDueAtMs: Long,
        executorEpoch: Int,
        nowMs: Long,
        failures: Int,
        result: String,
        errorCode: String,
        previous: ScheduleCheckpoint?,
    ): ScheduleCheckpoint = ScheduleCheckpoint(
        planId = planId,
        nextDueAtMs = nextDueAtMs,
        lastTriggerKey = triggerKey ?: previous?.lastTriggerKey,
        executorEpoch = executorEpoch,
        lastSubmittedAtMs = previous?.lastSubmittedAtMs,
        lastCheckedAtMs = nowMs,
        lastResult = result,
        lastErrorCode = errorCode,
        failures = failures,
    )

    /** 统一落状态：界面读到的「上次检查时间 / 上次结果」只来自这里。 */
    private suspend fun finish(
        source: ScheduleTriggerSource,
        nowMs: Long,
        report: ScheduleRunReport,
        failures: Int = 0,
    ): ScheduleRunReport {
        stateStore.update { previous ->
            LocalScheduleState(
                // 时钟回拨时不要用「更早」的时间覆盖界面：展示保留较新的那条记录时间。
                lastCheckAtMs = maxOf(previous.lastCheckAtMs ?: nowMs, nowMs),
                lastResult = report.message,
                lastSubmitted = report.submitted + report.duplicates,
                lastSkipped = report.skipped,
                lastError = report.lastError,
                consecutiveFailures = failures,
                nextAttemptAtMs = if (failures > 0) nowMs + ScheduleBackoff.delayFor(failures) else null,
                lastSource = source.code,
            )
        }
        return report
    }

    private fun describeSkip(skip: ScheduleSkip): String =
        "计划 ${skip.planId} 触发键 ${skip.nextDueAtMs?.let { "sched:$it" } ?: "-"} " +
            "结果=跳过（${skip.reason.label}）"

    private fun summary(submitted: Int, duplicates: Int, rejected: Int, skipped: Int): String {
        val parts = ArrayList<String>(4)
        if (submitted > 0) parts += "提交 $submitted 轮"
        if (duplicates > 0) parts += "幂等重放 $duplicates 轮"
        if (rejected > 0) parts += "被拒绝 $rejected 轮"
        if (skipped > 0) parts += "跳过 $skipped 个计划"
        if (parts.isEmpty()) return "本次检查没有需要提交的轮次"
        return parts.joinToString("，")
    }

    private companion object {
        const val TAG = "RecurrenceSchedule"
        const val RESULT_SUBMITTED = "submitted"
        const val RESULT_DUPLICATE = "duplicate"
        const val RESULT_REJECTED = "rejected"
        const val RESULT_NETWORK_FAILURE = "network_failure"
    }
}
