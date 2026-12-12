package com.todo.android.core.data.schedule

import com.todo.android.core.data.db.RecurrenceCheckpointDao
import com.todo.android.core.data.db.RecurrenceCheckpointEntity
import com.todo.android.core.domain.ScheduleCheckpoint
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 设备本地调度检查点的读写端口。
 *
 * 把它抽成接口是为了让同步层的调度用例能在内存 fake 上做集成测试，
 * 与「UI 不直接访问数据库」的分层约束一致：界面只经领域层暴露的接口读到状态。
 */
interface RecurrenceCheckpointStore {
    /** 某个工作区下全部计划的检查点，按 `plan_id` 索引。 */
    suspend fun load(workspaceId: String): Map<String, ScheduleCheckpoint>

    /** 覆盖写入一个计划的检查点。 */
    suspend fun save(workspaceId: String, checkpoint: ScheduleCheckpoint)

    /** 清理已经不在服务端计划列表里的行（[planIds] 为空时什么也不做）。 */
    suspend fun pruneExcept(workspaceId: String, planIds: List<String>)
}

@Singleton
class RoomRecurrenceCheckpointStore @Inject constructor(
    private val dao: RecurrenceCheckpointDao,
) : RecurrenceCheckpointStore {

    override suspend fun load(workspaceId: String): Map<String, ScheduleCheckpoint> =
        dao.load(workspaceId).associate { it.planId to it.toDomain() }

    override suspend fun save(workspaceId: String, checkpoint: ScheduleCheckpoint) {
        dao.put(checkpoint.toEntity(workspaceId))
    }

    override suspend fun pruneExcept(workspaceId: String, planIds: List<String>) {
        if (planIds.isEmpty()) return
        dao.deleteMissing(workspaceId, planIds)
    }
}

private fun RecurrenceCheckpointEntity.toDomain(): ScheduleCheckpoint = ScheduleCheckpoint(
    planId = planId,
    nextDueAtMs = nextDueAtMs,
    lastTriggerKey = lastTriggerKey,
    executorEpoch = executorEpoch,
    lastSubmittedAtMs = lastSubmittedAtMs,
    lastCheckedAtMs = lastCheckedAtMs,
    lastResult = lastResult,
    lastErrorCode = lastErrorCode,
    failures = failures,
)

private fun ScheduleCheckpoint.toEntity(workspaceId: String): RecurrenceCheckpointEntity =
    RecurrenceCheckpointEntity(
        workspaceId = workspaceId,
        planId = planId,
        nextDueAtMs = nextDueAtMs,
        lastTriggerKey = lastTriggerKey,
        executorEpoch = executorEpoch,
        lastSubmittedAtMs = lastSubmittedAtMs,
        lastCheckedAtMs = lastCheckedAtMs,
        lastResult = lastResult,
        lastErrorCode = lastErrorCode,
        failures = failures,
        updatedAtMs = lastSubmittedAtMs ?: lastCheckedAtMs ?: 0,
    )
