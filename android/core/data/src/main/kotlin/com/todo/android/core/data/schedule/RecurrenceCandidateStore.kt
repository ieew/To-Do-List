package com.todo.android.core.data.schedule

import com.todo.android.core.data.db.LocalPrefDao
import com.todo.android.core.data.db.LocalPrefEntity
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * 某个计划「最近一次离线候选」的生成结果。
 *
 * 设备执行的重演计划要在本地展开任务树再提交，服务端可能因为模板修订过期
 * （`revision_conflict`）或本地 ID 被占用（`candidate_conflict`）拒收。
 * 这些结论要能被界面看到，`candidate_conflict` 还要保留一份草稿供用户重试，
 * 因此放进 local_prefs：不进 op_log、不参与同步，换设备不会被带过去。
 *
 * **草稿含任务正文**（标题、备注），只允许留在本地存储，日志一律不写。
 */
@Serializable
data class CandidateRecord(
    @SerialName("plan_id") val planId: String,
    /** 最近一次生成/提交的时刻（本地时钟毫秒）。 */
    @SerialName("generated_at_ms") val generatedAtMs: Long,
    /** 结果标签：`ready` / `submitted` / `candidate_conflict` / `invalid` / `failed`。 */
    @SerialName("result") val result: String,
    /** 可直接展示的中文说明（生成了几节点、失败原因等）。 */
    @SerialName("message") val message: String,
    /** 候选节点数；失败时为已展开出的节点数或 0。 */
    @SerialName("node_count") val nodeCount: Int = 0,
    /** 生成候选时的来源修订（模板来源为模板修订，其他来源为 0）。 */
    @SerialName("revision") val revision: Int = 0,
    /** `candidate_conflict` 时保留的候选草稿（JSON 文本，仅本地）。 */
    @SerialName("draft") val draft: String? = null,
    /** 是否已因 `revision_conflict` 重新取模板并重试过一次。 */
    @SerialName("retried") val retried: Boolean = false,
) {
    /** 是否为需要用户处理的失败草稿（界面据此显示「草稿」）。 */
    val isDraft: Boolean get() = draft != null

    /** 结果的中文标签，未知值原样展示避免吞掉新状态。 */
    val resultLabel: String
        get() = when (result) {
            RESULT_READY -> "已生成候选"
            RESULT_SUBMITTED -> "已提交"
            RESULT_CANDIDATE_CONFLICT -> "候选冲突"
            RESULT_INVALID -> "结构不合法"
            RESULT_FAILED -> "提交失败"
            else -> result
        }

    companion object {
        const val RESULT_READY = "ready"
        const val RESULT_SUBMITTED = "submitted"
        const val RESULT_CANDIDATE_CONFLICT = "candidate_conflict"
        const val RESULT_INVALID = "invalid"
        const val RESULT_FAILED = "failed"
    }
}

/**
 * 离线候选结果的读写端口。
 *
 * 抽象成接口是为了让同步层的调度用例能用内存 fake 跑完整流程
 * （与 [RecurrenceCheckpointStore] 同样的分层考虑）。
 */
interface RecurrenceCandidateStore {
    /** 某个工作区下全部计划的最近候选结果，按 `plan_id` 索引。 */
    suspend fun load(workspaceId: String): Map<String, CandidateRecord>

    /** 订阅同一份数据，供界面实时刷新「候选状态」。 */
    fun observe(workspaceId: String): Flow<Map<String, CandidateRecord>>

    /** 覆盖写入一个计划的结果。 */
    suspend fun save(workspaceId: String, record: CandidateRecord)

    /** 清除一个计划的结果（例如计划已删除或下一轮成功）。 */
    suspend fun clear(workspaceId: String, planId: String)
}

@Singleton
class LocalPrefRecurrenceCandidateStore @Inject constructor(
    private val dao: LocalPrefDao,
) : RecurrenceCandidateStore {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val serializer = MapSerializer(String.serializer(), CandidateRecord.serializer())

    private val mutex = Mutex()

    override suspend fun load(workspaceId: String): Map<String, CandidateRecord> =
        decode(dao.get(key(workspaceId)))

    override fun observe(workspaceId: String): Flow<Map<String, CandidateRecord>> =
        dao.observe(key(workspaceId)).map { decode(it) }

    override suspend fun save(workspaceId: String, record: CandidateRecord) {
        mutex.withLock {
            val next = decode(dao.get(key(workspaceId))).toMutableMap()
            next[record.planId] = record
            dao.put(LocalPrefEntity(key(workspaceId), json.encodeToString(serializer, next)))
        }
    }

    override suspend fun clear(workspaceId: String, planId: String) {
        mutex.withLock {
            val current = decode(dao.get(key(workspaceId)))
            if (!current.containsKey(planId)) return@withLock
            val next = current.toMutableMap()
            next.remove(planId)
            dao.put(LocalPrefEntity(key(workspaceId), json.encodeToString(serializer, next)))
        }
    }

    private fun decode(raw: String?): Map<String, CandidateRecord> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching { json.decodeFromString(serializer, raw) }
            .getOrElse { emptyMap() }
    }

    companion object {
        /** 按工作区隔离：切号后不会看到另一个工作区的候选状态与草稿。 */
        fun key(workspaceId: String): String = "recurrence_candidates_$workspaceId"
    }
}
