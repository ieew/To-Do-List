package com.todo.android.core.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity

/**
 * 「指定设备执行」的本地检查点。
 *
 * 每个计划一行，记录本机上一次看到的服务端触发点、上一次提交用的幂等键，
 * 以及本地时钟水位。作用是 App 重启/被冻结后不重复提交同一轮
 * （服务端 `trigger_key` 幂等是第二道保险）。
 *
 * 只存控制面的标识与时间：**不存计划正文、不存设备私钥**。
 * 主键用 `(workspace_id, plan_id)`：同一账号可能切换工作区，计划 ID 不跨工作区复用。
 */
@Entity(tableName = "recurrence_checkpoint", primaryKeys = ["workspace_id", "plan_id"])
data class RecurrenceCheckpointEntity(
    @ColumnInfo(name = "workspace_id") val workspaceId: String,
    @ColumnInfo(name = "plan_id") val planId: String,
    /** 服务端算好的下次触发时刻（UTC 毫秒）；为空表示服务端没给。 */
    @ColumnInfo(name = "next_due_at_ms") val nextDueAtMs: Long? = null,
    /** 上一次已提交（或服务端已接受）的触发键，形如 `sched:1700000000000`。 */
    @ColumnInfo(name = "last_trigger_key") val lastTriggerKey: String? = null,
    /** 上一次提交时的执行版本；与计划当前版本不同说明换了执行方，检查点作废。 */
    @ColumnInfo(name = "executor_epoch") val executorEpoch: Int = 0,
    @ColumnInfo(name = "last_submitted_at_ms") val lastSubmittedAtMs: Long? = null,
    @ColumnInfo(name = "last_checked_at_ms") val lastCheckedAtMs: Long? = null,
    /** `submitted` / `duplicate` / `rejected` / `network_failure` / `skipped`。 */
    @ColumnInfo(name = "last_result") val lastResult: String? = null,
    @ColumnInfo(name = "last_error_code") val lastErrorCode: String? = null,
    @ColumnInfo(name = "failures") val failures: Int = 0,
    @ColumnInfo(name = "updated_at_ms") val updatedAtMs: Long = 0,
)
