package com.todo.android.core.domain

import kotlinx.serialization.json.JsonObject

/**
 * 重演计划的领域模型与「哪些操作现在能做」的判定。
 *
 * 数据来源是服务端 HTTP（`GET /v1/recurrence/plans`），**不进入 op_log / 投影**：
 * 计划与轮次是服务端控制实体，客户端只读，写操作一律走专用命令。
 */

/** 计划状态：由服务端控制记录推进，客户端不能通过普通写入改变。 */
enum class PlanStatus(val code: String, val label: String) {
    ACTIVE("active", "运行中"),
    PAUSE_REQUESTED("pause_requested", "等待暂停确认"),
    PAUSED("paused", "已暂停"),
    EXHAUSTED("exhausted", "额度用尽"),
    BLOCKED("blocked", "已阻塞"),
    TRANSFERRING("transferring", "等待执行方交接"),

    /** 服务端新增了本端不认识的状态：按不可执行处理，但仍可暂停/删除。 */
    UNKNOWN("", "状态未知"),
    ;

    /** 只有运行中的计划才允许生成新一轮。 */
    val runnable: Boolean get() = this == ACTIVE

    companion object {
        fun fromCode(code: String?): PlanStatus {
            val text = code?.trim().orEmpty()
            if (text.isEmpty()) return UNKNOWN
            return entries.firstOrNull { it.code == text && it.code.isNotEmpty() } ?: UNKNOWN
        }
    }
}

/** 执行方：服务器或某一台具体设备。 */
enum class ExecutorKind(val code: String, val label: String) {
    SERVER("server", "服务器"),
    DEVICE("device", "设备"),
    UNKNOWN("", "未知"),
    ;

    companion object {
        fun fromCode(code: String?): ExecutorKind {
            val text = code?.trim().orEmpty()
            if (text.isEmpty()) return UNKNOWN
            return entries.firstOrNull { it.code == text && it.code.isNotEmpty() } ?: UNKNOWN
        }
    }
}

/** 计划当前的执行方。`epoch` 是执行版本，每次交接确认后加一。 */
data class PlanExecutor(
    val kind: ExecutorKind = ExecutorKind.UNKNOWN,
    val id: String? = null,
    val epoch: Int = 0,
) {
    /** 界面展示：服务器 / 设备名或 ID。 */
    fun displayName(deviceLabel: String? = null): String = when (kind) {
        ExecutorKind.SERVER -> "服务器"
        ExecutorKind.DEVICE -> deviceLabel?.takeIf { it.isNotBlank() } ?: (id ?: "某台设备")
        ExecutorKind.UNKNOWN -> "未知"
    }
}

/** 一轮重演的历史记录（`GET /v1/recurrence/plans/{id}/runs`）。 */
data class PlanRun(
    val runId: String,
    val triggerKind: String,
    val triggerKey: String,
    val scheduledAtMs: Long,
    val rootTaskId: String?,
    val status: String,
    val submittedAt: String?,
) {
    val manualTriggered: Boolean get() = triggerKind == "manual"

    /** 触发方式的中文说明。 */
    val triggerLabel: String get() = if (manualTriggered) "手动触发" else "定时触发"

    /** 轮次状态的中文说明；未知值原样展示，避免吞掉服务端新状态。 */
    val statusLabel: String
        get() = when (status) {
            "submitted" -> "已生成"
            "skipped" -> "已跳过"
            "failed" -> "失败"
            "" -> "未知"
            else -> status
        }
}

/** 一个重演计划的只读快照。 */
data class RecurrencePlan(
    val planId: String,
    val workspaceId: String,
    val name: String,
    val status: PlanStatus,
    val statusReason: String?,
    val executor: PlanExecutor,
    /** 交接等待中的目标执行方（`transferring` 状态时非空）。 */
    val pendingExecutor: PlanExecutor?,
    /** 次数上限；`null` 表示不限次数。 */
    val countLimit: Int?,
    val countUsed: Int,
    /** 已提交轮次数量（`recurrence_run_key` 计数）。 */
    val runCount: Int,
    val nextDueAtMs: Long?,
    val trigger: String,
    val cron: String?,
    val timezone: String?,
    val mountTaskId: String?,
    val sourceKind: String,
    val revision: Int,
    val skipIfRunning: Boolean,
    val pausedAtMs: Long?,
    val resumedAtMs: Long?,
    val untilAt: String?,
    /** 计划来源 ID：`template` 来源时是模板 ID，`inline` / `snapshot` 为空。 */
    val sourceId: String? = null,
    /**
     * 计划自带的来源定义。
     *
     * `inline` / `snapshot` 来源可以直接用它本地展开候选；`template` 来源这里可能为空，
     * 需要按 [sourceId] 另取模板的 `definition` 与 `revision`（模板会被别处更新）。
     */
    val definition: JsonObject? = null,
) {
    /** 来源是否为可随时更新的模板（修订校验只对模板来源生效）。 */
    val isTemplateSource: Boolean get() = sourceKind == "template" && !sourceId.isNullOrBlank()

    val isCron: Boolean get() = trigger == "cron"
    val isTransferring: Boolean get() = status == PlanStatus.TRANSFERRING

    /** 剩余额度；不限次数时为 `null`。 */
    val remainingQuota: Int?
        get() = countLimit?.let { (it - countUsed).coerceAtLeast(0) }

    /** 额度展示文案。 */
    val quotaLabel: String
        get() {
            val limit = countLimit ?: return "已用 $countUsed 次 · 不限次数"
            return "已用 $countUsed / $limit 次"
        }

    /** 状态原因：服务端原因优先，否则按状态给出固定说明。 */
    val statusHint: String
        get() = statusReason?.takeIf { it.isNotBlank() } ?: when (status) {
            PlanStatus.ACTIVE -> if (isCron) "按规则等待下一次触发" else "仅手动触发，不会自动生成"
            PlanStatus.PAUSE_REQUESTED -> "暂停请求已提交，等待执行方确认"
            PlanStatus.PAUSED -> "暂停中：这期间的定时点不会补建"
            PlanStatus.EXHAUSTED -> "额度或截止时间已到，追加额度后可继续"
            PlanStatus.BLOCKED -> "挂载分支关闭或目标已删除，需要修复后才能继续"
            PlanStatus.TRANSFERRING -> "执行方交接中，确认后才能由新执行方生成"
            PlanStatus.UNKNOWN -> "状态未知，请刷新"
        }
}

/** 计划列表项：计划本身 + 最近一轮摘要（服务端只有轮次计数，详情页再拉轮次）。 */
data class PlanWithRuns(
    val plan: RecurrencePlan,
    val latestRun: PlanRun? = null,
)

/** 界面可以发起的计划操作。 */
enum class PlanAction {
    PAUSE,
    RESUME,
    RUN_MANUAL,
    ADD_QUOTA,
    DELETE,
    TRANSFER_REQUEST,
    TRANSFER_CONFIRM,
    TRANSFER_ABORT,
    SUBMIT_FROM_DEVICE,

    /**
     * 请执行方跑一轮（协议 19.5）。
     *
     * 只在「执行方是另一台设备」时可用：本机不是执行方，提交轮次需要设备持有证明，
     * 本机拿不到；服务端允许把请求排进队列，由执行方自己处理。
     */
    REQUEST_EXECUTOR_RUN,
}

/** 单个操作的可用性：不可用时给出可直接展示的中文原因。 */
data class PlanActionAvailability(val allowed: Boolean, val reason: String? = null) {
    companion object {
        val Allowed = PlanActionAvailability(true)
        fun denied(reason: String) = PlanActionAvailability(false, reason)
    }
}

/**
 * 操作可用性判定。
 *
 * 判定依据全部来自服务端契约（协议 19.5–19.7）与本地能力检测，纯函数、可单测：
 * - 交接（request/confirm/abort）只有工作区 owner 能做；
 * - 计划管理与手动请求要求编辑权限；
 * - 「用本机提交一轮」还要求：本机设备正是当前绑定执行方、计划运行中、本机具备设备执行能力。
 */
object PlanActionPolicy {
    /**
     * @param plan 计划快照
     * @param action 要判定的操作
     * @param capability 本机设备执行能力
     * @param thisDeviceId 本机已登记的设备 ID（未登记时为空串）
     * @param isOwner 当前用户是否为工作区 owner
     * @param canEdit 当前用户是否能维护计划（owner/editor）
     */
    fun availability(
        plan: RecurrencePlan,
        action: PlanAction,
        capability: DeviceExecutionCapability,
        thisDeviceId: String,
        isOwner: Boolean,
        canEdit: Boolean,
    ): PlanActionAvailability = when (action) {
        PlanAction.TRANSFER_REQUEST -> when {
            !isOwner -> PlanActionAvailability.denied("只有工作区所有者可以切换执行方")
            // 交接进行中时再请求会被服务端拒绝（transfer_in_progress），界面先拦下。
            plan.isTransferring -> PlanActionAvailability.denied("已有进行中的交接，请先确认或放弃")
            else -> PlanActionAvailability.Allowed
        }

        PlanAction.TRANSFER_CONFIRM,
        PlanAction.TRANSFER_ABORT,
        -> when {
            !isOwner -> PlanActionAvailability.denied("只有工作区所有者可以切换执行方")
            !plan.isTransferring -> PlanActionAvailability.denied("没有等待确认的执行方交接")
            else -> PlanActionAvailability.Allowed
        }

        PlanAction.PAUSE,
        PlanAction.RESUME,
        PlanAction.RUN_MANUAL,
        PlanAction.ADD_QUOTA,
        PlanAction.DELETE,
        -> when {
            !canEdit -> PlanActionAvailability.denied("当前角色只能查看计划")
            action == PlanAction.RESUME && plan.status == PlanStatus.PAUSED &&
                plan.countLimit != null && plan.remainingQuota == 0 ->
                PlanActionAvailability.denied("额度已用尽，请先追加次数")
            else -> PlanActionAvailability.Allowed
        }

        PlanAction.REQUEST_EXECUTOR_RUN -> when {
            !canEdit -> PlanActionAvailability.denied("当前角色只能查看计划")
            // 服务器执行：直接「手动运行一轮」就会生成，不需要排队。
            plan.executor.kind != ExecutorKind.DEVICE ->
                PlanActionAvailability.denied("该计划由服务器执行，直接手动运行即可")
            // 本机就是执行方：走「用本机设备提交一轮」，排队只会多绕一圈。
            thisDeviceId.isNotBlank() && plan.executor.id == thisDeviceId ->
                PlanActionAvailability.denied("本机就是执行设备，请用「用本机设备提交一轮」")
            plan.isTransferring -> PlanActionAvailability.denied("执行方交接中，确认后才能请求运行")
            !plan.status.runnable ->
                PlanActionAvailability.denied("计划当前不可运行：${plan.statusHint}")
            else -> PlanActionAvailability.Allowed
        }

        PlanAction.SUBMIT_FROM_DEVICE -> when {
            !capability.isAvailable ->
                PlanActionAvailability.denied(capability.reasonOrEmpty.ifBlank { "本机不能作为执行设备" })

            plan.executor.kind != ExecutorKind.DEVICE ->
                PlanActionAvailability.denied("该计划的执行方是服务器，本机不能提交轮次")

            thisDeviceId.isBlank() || plan.executor.id != thisDeviceId ->
                PlanActionAvailability.denied("该计划当前绑定的执行设备不是本机")

            plan.isTransferring -> PlanActionAvailability.denied("执行方交接中，确认后才能提交")

            !plan.status.runnable ->
                PlanActionAvailability.denied("计划当前不可运行：${plan.statusHint}")

            else -> PlanActionAvailability.Allowed
        }
    }
}
