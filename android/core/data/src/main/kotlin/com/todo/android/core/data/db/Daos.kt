package com.todo.android.core.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface OpLogDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entity: OpLogEntity): Long

    /** 参与投影的 op：过滤 rejected。 */
    @Query("SELECT * FROM op_log WHERE sync_state != 'rejected'")
    fun observeLive(): Flow<List<OpLogEntity>>

    @Query("SELECT * FROM op_log WHERE sync_state != 'rejected'")
    suspend fun loadLive(): List<OpLogEntity>

    @Query("SELECT * FROM op_log ORDER BY physical_ms, counter, node_id, op_id")
    suspend fun loadAll(): List<OpLogEntity>

    @Query("SELECT * FROM op_log WHERE sync_state = 'pending' ORDER BY created_at, row_id LIMIT :limit")
    suspend fun loadPending(limit: Int): List<OpLogEntity>

    @Query("SELECT * FROM op_log WHERE sync_state = 'pending' ORDER BY created_at, row_id")
    suspend fun loadAllPending(): List<OpLogEntity>

    @Query("SELECT * FROM op_log WHERE op_id = :opId")
    suspend fun loadById(opId: String): OpLogEntity?

    @Query("DELETE FROM op_log WHERE op_id = :opId")
    suspend fun deleteById(opId: String)

    @Query("UPDATE op_log SET sync_state = 'synced', server_seq = :seq, sync_error = NULL WHERE op_id = :opId")
    suspend fun confirmReauth(opId: String, seq: Long?)

    @Query("SELECT COUNT(*) FROM op_log WHERE sync_state = 'pending'")
    suspend fun pendingCount(): Int

    @Query("SELECT COUNT(*) FROM op_log WHERE sync_state = 'rejected'")
    suspend fun rejectedCount(): Int

    @Query("SELECT op_id FROM op_log")
    suspend fun allOpIds(): List<String>

    @Query("UPDATE op_log SET sync_state = 'synced', server_seq = :seq, sync_error = NULL WHERE op_id = :opId")
    suspend fun markSynced(opId: String, seq: Long)

    /** 自己 push 出去的 op 若已存在，pull 到时只推进状态，不重复写入。 */
    @Query(
        "UPDATE op_log SET sync_state = 'synced', server_seq = :seq, sync_error = NULL " +
            "WHERE op_id = :opId AND sync_state = 'pending'",
    )
    suspend fun markSyncedIfPending(opId: String, seq: Long)

    @Query("UPDATE op_log SET sync_state = 'rejected', sync_error = :error WHERE op_id = :opId")
    suspend fun markRejected(opId: String, error: String)

    /** 整批被拒（HTTP 级错误只有一条响应体）：一次事务内标记，避免部分成功。 */
    @Query("UPDATE op_log SET sync_state = 'rejected', sync_error = :error WHERE op_id IN (:opIds)")
    suspend fun markRejectedAll(opIds: List<String>, error: String)

    /** 被拒但保留在库里的 op，供「重试被拒操作」入口展示与导出。 */
    @Query("SELECT * FROM op_log WHERE sync_state = 'rejected' ORDER BY created_at, row_id LIMIT :limit")
    suspend fun loadRejected(limit: Int): List<OpLogEntity>

    /** 被拒 op 重新进入待推送队列；错误信息随之清空。 */
    @Query("UPDATE op_log SET sync_state = 'pending', sync_error = NULL WHERE sync_state = 'rejected'")
    suspend fun retryRejected(): Int

    @Query("DELETE FROM op_log")
    suspend fun deleteAll()

    @Query("SELECT MAX(server_seq) FROM op_log WHERE server_seq IS NOT NULL")
    suspend fun maxServerSeq(): Long?
}

@Dao
interface MetaDao {
    @Query("SELECT value FROM meta WHERE key = :key")
    suspend fun get(key: String): String?

    @Query("SELECT value FROM meta WHERE key = :key")
    fun observe(key: String): Flow<String?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(entity: MetaEntity)

    @Query("DELETE FROM meta WHERE key = :key")
    suspend fun delete(key: String)

    @Query("DELETE FROM meta")
    suspend fun deleteAll()
}

@Dao
interface PreferenceDao {
    @Query("SELECT value FROM preferences WHERE key = :key")
    suspend fun get(key: String): String?

    @Query("SELECT value FROM preferences WHERE key = :key")
    fun observe(key: String): Flow<String?>

    @Query("SELECT * FROM preferences")
    fun observeAll(): Flow<List<PreferenceEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(entity: PreferenceEntity)

    @Query("DELETE FROM preferences WHERE key = :key")
    suspend fun delete(key: String)
}

@Dao
interface LocalPrefDao {
    @Query("SELECT value FROM local_prefs WHERE key = :key")
    suspend fun get(key: String): String?

    @Query("SELECT value FROM local_prefs WHERE key = :key")
    fun observe(key: String): Flow<String?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(entity: LocalPrefEntity)
}

@Dao
interface TaskLocalDao {
    @Query("SELECT * FROM task_local WHERE task_id = :taskId")
    suspend fun get(taskId: String): TaskLocalEntity?

    @Query("SELECT * FROM task_local")
    suspend fun all(): List<TaskLocalEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(entity: TaskLocalEntity)
}

@Dao
interface LocalHlcDao {
    @Query("SELECT * FROM local_hlc WHERE id = 1")
    suspend fun get(): LocalHlcEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(entity: LocalHlcEntity)
}

/** 提醒认领：`INSERT OR IGNORE` 返回 -1 表示已有人展示过。 */
@Dao
interface DshClaimDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun claim(entity: DshClaimEntity): Long

    @Query("SELECT COUNT(*) FROM dsh_claim WHERE dedupe_key = :key")
    suspend fun count(key: String): Int

    @Query("DELETE FROM dsh_claim WHERE claimed_at < :before")
    suspend fun prune(before: Long)
}

/** dsh 本地投递队列（§6.1）。写必须幂等：服务端重投是正常现象，不是异常。 */
@Dao
interface DshInboxDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(rows: List<DshInboxEntity>): List<Long>

    @Query(
        "SELECT * FROM dsh_inbox WHERE displayed_at IS NULL AND expires_at > :now " +
            "ORDER BY seq ASC LIMIT :limit",
    )
    suspend fun pending(now: Long, limit: Int = 50): List<DshInboxEntity>

    @Query("SELECT COUNT(*) FROM dsh_inbox WHERE displayed_at IS NULL")
    suspend fun pendingCount(): Int

    @Query(
        "UPDATE dsh_inbox SET displayed_at = :at, display_result = :result, " +
            "attempts = attempts + 1 WHERE msg_id = :msgId",
    )
    suspend fun markDisplayed(msgId: String, at: Long, result: String)

    /**
     * 清理已过期且已展示的记录。
     *
     * **不能只按 received_at 定期清理**：服务端允许 `ttl_s` 长达 30 天
     * （见 schemas.py 的 `le=30*24*3600`），固定窗口会把尚未过期的消息删掉。
     * 这里要求两个条件同时满足：已过 expires_at，且已展示过（或从未展示但确认过期）。
     * `expires_at <= now` 保证不会删掉待展示的消息。
     */
    @Query("DELETE FROM dsh_inbox WHERE expires_at <= :now")
    suspend fun purgeExpired(now: Long): Int
}
