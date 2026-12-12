package com.todo.android.core.reminder

import com.todo.android.core.domain.TaskItem

/** 本地提醒账本快照（`task_local` 表的两列），由调用方从存储读出后传入。 */
data class LocalReminderState(
    /** 幂等键：最近一次已处理的 `remind_at`。 */
    val lastFiredAt: Long? = null,
    /** 稍后提醒的下次响铃时刻。 */
    val snoozeUntil: Long? = null,
)

/** 单个任务在本次全量重建里的处置。 */
sealed interface ReminderDecision {
    /** 预约到 [fireAtMs]（已含提前量与稍后提醒；幂等键仍是 [remindAtMs]）。 */
    data class Schedule(val fireAtMs: Long, val remindAtMs: Long) : ReminderDecision

    /** 已过点但在补发窗口内：立即补发并记账。 */
    data class CatchUp(val remindAtMs: Long) : ReminderDecision

    /** 窗口外或当前不能弹：只记账，避免恢复时炸屏或重复补发。 */
    data class MarkFired(val remindAtMs: Long) : ReminderDecision

    /** 不该有预约（分支关闭 / 已完成 / 通知总开关关掉）：清掉可能存在的闹钟。 */
    data class Cancel(val remindAtMs: Long) : ReminderDecision

    /** 不需要任何动作。 */
    data object Skip : ReminderDecision
}

/** 一条决策：任务身份 + 展示标题 + 处置。 */
data class ReminderPlanEntry(
    val taskId: String,
    val title: String,
    val decision: ReminderDecision,
)

/** 全量重建的决策结果：纯函数产物，Android 侧只负责执行。 */
data class ReminderPlan(val entries: List<ReminderPlanEntry>) {
    val scheduledCount: Int get() = entries.count { it.decision is ReminderDecision.Schedule }
}

/**
 * 本地提醒的候选与投递判定。
 *
 * 只依赖投影与本地账本，不碰 Android 框架：**任务自身开关 + 全部祖先开关**
 * 合成的 `effectiveEnabled` 是唯一判据，关闭的分支既不预约也不投递；恢复后
 * 按原有的补发窗口与去重账本处理，不改 `remind_at`，也不抹掉已发送记录。
 */
object ReminderPlanner {
    /**
     * 全量重建：返回每个带提醒时间的任务的处置。
     *
     * 关闭分支的任务会得到 [ReminderDecision.Cancel]，调度器据此取消已经排上的
     * 闹钟——这是「关闭后不再响」的关键，光跳过预约并不会清掉旧闹钟。
     */
    fun plan(
        tasks: List<TaskItem>,
        local: Map<String, LocalReminderState>,
        nowMs: Long,
        leadMs: Long,
        catchUpWindowMs: Long,
        notificationsEnabled: Boolean,
        canNotify: Boolean,
        inDnd: Boolean,
    ): ReminderPlan {
        val entries = tasks.mapNotNull { task ->
            val remindAt = task.remindAtMs ?: return@mapNotNull null
            val state = local[task.id] ?: LocalReminderState()
            val decision = decide(
                task = task,
                state = state,
                remindAt = remindAt,
                nowMs = nowMs,
                leadMs = leadMs,
                catchUpWindowMs = catchUpWindowMs,
                notificationsEnabled = notificationsEnabled,
                canNotify = canNotify,
                inDnd = inDnd,
            )
            if (decision == ReminderDecision.Skip) null else ReminderPlanEntry(task.id, task.title, decision)
        }
        return ReminderPlan(entries)
    }

    /**
     * 单个任务的判定顺序：
     * 1. 通知总开关关闭：一律取消预约（等价于原来的全量取消）。
     * 2. 任务已完成 / 有效分支关闭：取消预约。`effectiveEnabled` 同时覆盖
     *    「自身关闭」与「任一祖先关闭」两种来源。
     * 3. 稍后提醒优先：还没到 snooze 时刻就按它排队。
     * 4. 已经处理过同一个 `remind_at`：跳过（去重账本）。
     * 5. 到点之前预约；已过点时窗口内补发，窗口外只记账。
     */
    private fun decide(
        task: TaskItem,
        state: LocalReminderState,
        remindAt: Long,
        nowMs: Long,
        leadMs: Long,
        catchUpWindowMs: Long,
        notificationsEnabled: Boolean,
        canNotify: Boolean,
        inDnd: Boolean,
    ): ReminderDecision {
        if (!notificationsEnabled) return ReminderDecision.Cancel(remindAt)
        if (task.done) return ReminderDecision.Cancel(remindAt)
        if (!task.effectiveEnabled) return ReminderDecision.Cancel(remindAt)

        val snoozeUntil = state.snoozeUntil
        if (snoozeUntil != null && snoozeUntil > nowMs) {
            return ReminderDecision.Schedule(snoozeUntil, remindAt)
        }
        val fired = state.lastFiredAt
        if (fired != null && fired >= remindAt) return ReminderDecision.Skip

        val fireAt = remindAt - leadMs
        if (fireAt > nowMs) return ReminderDecision.Schedule(fireAt, remindAt)
        val lateBy = nowMs - fireAt
        return if (lateBy <= catchUpWindowMs && canNotify && !inDnd) {
            ReminderDecision.CatchUp(remindAt)
        } else {
            ReminderDecision.MarkFired(remindAt)
        }
    }
}
