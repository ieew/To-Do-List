package com.todo.android.core.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/** 设备本地调度的检查点读写。全部按 workspace 隔离，避免切号后串用。 */
@Dao
interface RecurrenceCheckpointDao {
    @Query("SELECT * FROM recurrence_checkpoint WHERE workspace_id = :workspaceId")
    suspend fun load(workspaceId: String): List<RecurrenceCheckpointEntity>

    @Query("SELECT * FROM recurrence_checkpoint WHERE workspace_id = :workspaceId AND plan_id = :planId")
    suspend fun get(workspaceId: String, planId: String): RecurrenceCheckpointEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(entity: RecurrenceCheckpointEntity)

    @Query("DELETE FROM recurrence_checkpoint WHERE workspace_id = :workspaceId AND plan_id = :planId")
    suspend fun delete(workspaceId: String, planId: String)

    /** 清理已经不在计划列表里的行；调用方必须保证 [planIds] 非空。 */
    @Query("DELETE FROM recurrence_checkpoint WHERE workspace_id = :workspaceId AND plan_id NOT IN (:planIds)")
    suspend fun deleteMissing(workspaceId: String, planIds: List<String>)

    @Query("DELETE FROM recurrence_checkpoint WHERE workspace_id = :workspaceId")
    suspend fun deleteWorkspace(workspaceId: String)
}
