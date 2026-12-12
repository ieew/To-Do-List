package com.todo.android.core.domain

/**
 * 「指定设备执行」的本地定时调度判定（纯函数，可单测）。
 *
 * 移动端不承诺后台准点，也不自己算 cron：触发点由服务端算好并放在 `next_due_ms`，
 * 本机只回答「此刻应该为哪些计划提交哪一轮」。按协议 19.7，触发键就是
 * `sched:{next_due_ms}`，它同时是**幂等键**：同一次触发无论重试多少次，
 * 服务端都只生成一棵树、并把后续请求当作重放返回原轮次。
 *
 * 因此本地不做「补建历史触发点」：即便 App 被冻结了一整天，本次检查也只会提交
 * 服务端当前给的那一个 `next_due_ms`，跨过的历史触发点由服务端在自己的推进里放弃。
 *
 * 这里不读物理时钟、不碰 Android API，`nowMs` 由调用方显式传入。
 */

/** 触发键约定（协议 19.7）。定时用 `sched:{next_due_ms}`，手动用 `manual:{uuid}`。 */
object TriggerKeys {
    const val SCHEDULE_PREFIX = "sched:"
    const val MANUAL_PREFIX = "manual:"

    /** 定时触发的键：直接取服务端算好的 UTC 毫秒，保证「同一触发点 → 同一幂等键」。 */
    fun scheduled(nextDueAtMs: Long): String = SCHEDULE_PREFIX + nextDueAtMs

    /** 手动触发的键：一次用户动作一个 UUID，网络重试复用同一键。 */
    fun manual(requestId: String): String = MANUAL_PREFIX + requestId

    /** 解析定时触发键里的触发时刻；不符合 `sched:{ms}` 约定时返回 `null`。 */
    fun scheduledAt(triggerKey: String): Long? {
        val text = triggerKey.trim()
        if (!text.startsWith(SCHEDULE_PREFIX)) return null
        return text.removePrefix(SCHEDULE_PREFIX).toLongOrNull()?.takeIf { it >= 0 }
    }

    /** 是否为定时触发键。 */
    fun isScheduled(triggerKey: String): Boolean = scheduledAt(triggerKey) != null
}

/**
 * 本地检查点：本机对某个计划上一次观察到的服务端状态与上一次提交结果。
 *
 * 存在的意义只有两个：
 * 1. App 重启后不把同一个 `trigger_key` 再提交一次（服务端幂等键是第二道保险）；
 * 2. 记录本地时钟水位，用于识别「时钟回拨」这种会让判定失真的情况。
 *
 * 不存计划正文、不存私钥；字段全部是控制面的标识与时间。
 */
data class ScheduleCheckpoint(
    val planId: String,
    /** 上一次服务端返回的 `next_due_ms`。 */
    val nextDueAtMs: Long? = null,
    /** 上一次已被本机提交（或服务端已接受）的触发键。 */
    val lastTriggerKey: String? = null,
    /** 上一次提交时的执行版本；与计划当前 `executor_epoch` 不同时检查点作废。 */
    val executorEpoch: Int = 0,
    /** 上一次提交时刻（本地时钟毫秒），用于识别时钟回拨。 */
    val lastSubmittedAtMs: Long? = null,
    /** 上一次检查时刻（本地时钟毫秒），用于识别时钟回拨。 */
    val lastCheckedAtMs: Long? = null,
    /** 上一次结果的机器可读标签，例如 `submitted` / `rejected` / `network_failure`。 */
    val lastResult: String? = null,
    /** 上一次失败的错误码（英文 code），成功时为空。 */
    val lastErrorCode: String? = null,
    /** 连续失败次数，用于退避。 */
    val failures: Int = 0,
)

/** 本轮应当提交的一次定时触发。 */
data class ScheduledTrigger(
    val planId: String,
    /** 交给服务端的幂等键，固定为 `sched:{nextDueAtMs}`。 */
    val triggerKey: String,
    /** 服务端算好的触发时刻（UTC 毫秒）。 */
    val nextDueAtMs: Long,
    /** 提交时的执行版本，用于检查点校验。 */
    val executorEpoch: Int,
)

/** 被跳过的计划及其原因；原因直接带中文标签，日志与界面共用。 */
data class ScheduleSkip(
    val planId: String,
    val reason: ScheduleSkipReason,
    /** 便于日志定位：跳过的触发点（未知时为空）。 */
    val nextDueAtMs: Long? = null,
) {
    val label: String get() = reason.label
}

/** 判定结果：本轮要提交的触发 + 被跳过的计划。 */
data class ScheduleDecision(
    val toSubmit: List<ScheduledTrigger> = emptyList(),
    val skipped: List<ScheduleSkip> = emptyList(),
) {
    val hasWork: Boolean get() = toSubmit.isNotEmpty()
}

/**
 * 跳过原因。顺序与判定顺序一致：
 * 先排除「不该由本机做」的计划，再排除「现在还不能做」的，最后才看时钟。
 */
enum class ScheduleSkipReason(val label: String) {
    /** 执行方不是本机设备。 */
    NOT_THIS_DEVICE("执行方不是本机"),

    /** 计划不在运行中（暂停/额度用尽/阻塞/交接中）。 */
    NOT_ACTIVE("计划当前不可运行"),

    /** 服务端没有给出下次触发时间（例如没有 cron 或已到期末尾）。 */
    NO_NEXT_DUE("没有下次触发时间"),

    /** 本地时钟早于上一次检查/提交的水位：判定不可信，本轮整体跳过。 */
    CLOCK_ROLLBACK("检测到时钟回拨"),

    /** 该触发键在本地检查点里已提交过。 */
    ALREADY_SUBMITTED("该触发点已提交"),

    /** 还没到 `next_due_ms`。 */
    NOT_DUE("尚未到点"),
}


/**
 * 失败退避：设备提交失败后不要每 15 分钟准时再撞一次服务器。
 *
 * 5 分钟起、逐次翻倍、上限 1 小时。前台每分钟的检查会读到同一份退避时间，
 * 所以在退避期内连网络请求都不会发出。
 */
object ScheduleBackoff {
    const val BASE_DELAY_MS = 5 * 60_000L
    const val MAX_DELAY_MS = 60 * 60_000L

    fun delayFor(failures: Int): Long {
        if (failures <= 1) return BASE_DELAY_MS
        var delay = BASE_DELAY_MS
        repeat(failures - 1) { delay = (delay * 2).coerceAtMost(MAX_DELAY_MS) }
        return delay
    }
}


/** 单个计划在本机上的调度可用性（界面展示与判定共用同一套规则）。 */
sealed interface LocalScheduleAvailability {
    /** 本机会在到点时自动提交该计划。 */
    data object Enabled : LocalScheduleAvailability

    /** 本机不会自动提交，[reason] 是可直接展示的中文原因。 */
    data class Disabled(val reason: String) : LocalScheduleAvailability

    val isEnabled: Boolean get() = this is Enabled

    val reasonOrEmpty: String get() = (this as? Disabled)?.reason.orEmpty()
}

/**
 * 设备本地调度判定。
 *
 * 逐计划按以下顺序判定（命中第一条即记跳过，不再往下看）：
 * 1. 执行方必须是 `device` 且 `executor_id` 等于本机 `device_id`；
 * 2. 计划状态必须是 `active`（交接中 / 暂停 / 阻塞 / 额度用尽都不提交）；
 * 3. `next_due_ms` 必须存在；
 * 4. 本地时钟不得回拨（`nowMs` 明显早于检查点水位）；
 * 5. 该 `sched:{next_due_ms}` 不得已在本地提交过；
 * 6. `next_due_ms` 必须已经到达。
 *
 * 注意顺序：时钟回拨排在「已提交」之前，因为回拨时检查点水位本身不可信，
 * 报「回拨」比报「已提交」更接近真实原因。
 */
object DeviceSchedulePolicy {
    /**
     * 允许的时钟抖动。设备在提交与落盘之间会有毫秒级延迟，同一批计划里
     * 也可能顺序提交，因此用一个「容差」而不是严格比较，避免把正常抖动误判成回拨。
     */
    const val DEFAULT_CLOCK_TOLERANCE_MS = 60_000L

    /**
     * 单个计划「本机调度是否启用」。
     *
     * 与 [decide] 用的是同一套排除条件，只是不涉及时间：界面据此显示
     * 「已启用 / 为什么不启用」，避免 UI 自己复制一遍业务判断。
     */
    fun localAvailability(
        plan: RecurrencePlan,
        capability: DeviceExecutionCapability,
        thisDeviceId: String,
    ): LocalScheduleAvailability = when {
        !capability.isAvailable ->
            LocalScheduleAvailability.Disabled(capability.reasonOrEmpty.ifBlank { "本机不能作为执行设备" })
        !plan.assignedTo(thisDeviceId) -> LocalScheduleAvailability.Disabled("执行方不是本机")
        !plan.status.runnable -> LocalScheduleAvailability.Disabled("计划当前不可运行")
        else -> LocalScheduleAvailability.Enabled
    }

    /**
     * 列表级「本机调度是否启用」：给计划列表页的一行摘要用。
     *
     * 判定只看能力与「是否存在指定本机执行且运行中的计划」——单个计划不可运行是常态，
     * 不能因为某个计划暂停就报「本机调度未启用」。
     */
    fun localAvailability(
        plans: List<RecurrencePlan>,
        capability: DeviceExecutionCapability,
        thisDeviceId: String,
    ): LocalScheduleAvailability = when {
        !capability.isAvailable ->
            LocalScheduleAvailability.Disabled(capability.reasonOrEmpty.ifBlank { "本机不能作为执行设备" })
        thisDeviceId.isBlank() -> LocalScheduleAvailability.Disabled("尚未登记本机设备")
        plans.none { it.assignedTo(thisDeviceId) && it.status.runnable } ->
            LocalScheduleAvailability.Disabled("当前没有指定本机执行的活动计划")
        else -> LocalScheduleAvailability.Enabled
    }

    fun decide(
        plans: List<RecurrencePlan>,
        thisDeviceId: String,
        nowMs: Long,
        checkpoints: Map<String, ScheduleCheckpoint> = emptyMap(),
        clockToleranceMs: Long = DEFAULT_CLOCK_TOLERANCE_MS,
    ): ScheduleDecision {
        val toSubmit = ArrayList<ScheduledTrigger>()
        val skipped = ArrayList<ScheduleSkip>()

        for (plan in plans) {
            val nextDue = plan.nextDueAtMs
            val checkpoint = checkpoints[plan.planId].validFor(plan)

            if (!plan.assignedTo(thisDeviceId)) {
                skipped += ScheduleSkip(plan.planId, ScheduleSkipReason.NOT_THIS_DEVICE, nextDue)
                continue
            }
            if (!plan.status.runnable) {
                skipped += ScheduleSkip(plan.planId, ScheduleSkipReason.NOT_ACTIVE, nextDue)
                continue
            }
            if (nextDue == null) {
                skipped += ScheduleSkip(plan.planId, ScheduleSkipReason.NO_NEXT_DUE)
                continue
            }
            if (checkpoint != null && checkpoint.isClockRolledBack(nowMs, clockToleranceMs)) {
                skipped += ScheduleSkip(plan.planId, ScheduleSkipReason.CLOCK_ROLLBACK, nextDue)
                continue
            }
            val triggerKey = TriggerKeys.scheduled(nextDue)
            if (checkpoint?.lastTriggerKey == triggerKey) {
                skipped += ScheduleSkip(plan.planId, ScheduleSkipReason.ALREADY_SUBMITTED, nextDue)
                continue
            }
            if (nowMs < nextDue) {
                skipped += ScheduleSkip(plan.planId, ScheduleSkipReason.NOT_DUE, nextDue)
                continue
            }
            toSubmit += ScheduledTrigger(
                planId = plan.planId,
                triggerKey = triggerKey,
                nextDueAtMs = nextDue,
                executorEpoch = plan.executor.epoch,
            )
        }

        return ScheduleDecision(toSubmit = toSubmit, skipped = skipped)
    }

    /**
     * 判断本轮检查是否应该整体放弃（时间被大幅回拨时，所有计划都不提交）。
     *
     * 与逐计划判定同源：只看检查点里最大的本地时间水位。
     */
    fun isClockRolledBack(
        nowMs: Long,
        checkpoints: Map<String, ScheduleCheckpoint>,
        clockToleranceMs: Long = DEFAULT_CLOCK_TOLERANCE_MS,
    ): Boolean = checkpoints.values.any { it.isClockRolledBack(nowMs, clockToleranceMs) }
}

/** 计划的执行方是否为本机设备。 */
private fun RecurrencePlan.assignedTo(thisDeviceId: String): Boolean =
    executor.kind == ExecutorKind.DEVICE &&
        thisDeviceId.isNotBlank() &&
        executor.id == thisDeviceId

/**
 * 检查点是否仍然对当前计划有效。
 *
 * 执行版本（`executor_epoch`）在每次交接确认后加一：换了执行方，旧检查点里的
 * 「已提交键」就失去意义，必须当作不存在，否则新执行方会永远跳过一轮。
 */
private fun ScheduleCheckpoint?.validFor(plan: RecurrencePlan): ScheduleCheckpoint? {
    val value = this ?: return null
    return if (value.executorEpoch == plan.executor.epoch) value else null
}

/** 本地时钟是否早于检查点水位（超出容差）。 */
private fun ScheduleCheckpoint.isClockRolledBack(nowMs: Long, toleranceMs: Long): Boolean {
    val watermark = maxOf(lastCheckedAtMs ?: Long.MIN_VALUE, lastSubmittedAtMs ?: Long.MIN_VALUE)
    if (watermark == Long.MIN_VALUE) return false
    return nowMs < watermark - toleranceMs
}
