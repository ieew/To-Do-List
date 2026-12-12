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
import kotlinx.serialization.json.Json

/**
 * 本机调度的全局状态（计划界面用它显示「本机调度」的启用与最近一次结果）。
 *
 * 只放可展示的运行状态，不含任何计划正文；写入方是同步层的调度用例，
 * 读取方是界面，因此放在 local_prefs（不进 op_log，也不参与同步）。
 */
@Serializable
data class LocalScheduleState(
    /** 最近一次检查的时刻（本地时钟毫秒）；为空表示还没跑过。 */
    @SerialName("last_check_at_ms") val lastCheckAtMs: Long? = null,
    /** 最近一次检查的中文结果摘要，例如「提交 1 轮，跳过 3」。 */
    @SerialName("last_result") val lastResult: String = "",
    /** 最近一次检查提交了几轮。 */
    @SerialName("last_submitted") val lastSubmitted: Int = 0,
    /** 最近一次检查跳过了几个计划。 */
    @SerialName("last_skipped") val lastSkipped: Int = 0,
    /** 最近一次失败的中文原因；成功时为空。 */
    @SerialName("last_error") val lastError: String? = null,
    /** 连续失败次数，成功一次即清零。 */
    @SerialName("consecutive_failures") val consecutiveFailures: Int = 0,
    /** 失败退避到的下一次允许检查时刻。 */
    @SerialName("next_attempt_at_ms") val nextAttemptAtMs: Long? = null,
    /** 最近一次检查的触发来源：`foreground` / `background`。 */
    @SerialName("last_source") val lastSource: String = "",
) {
    /** 后台检查是否可以继续尝试（退避期内直接跳过，避免打服务器）。 */
    fun canAttemptAt(nowMs: Long): Boolean = nextAttemptAtMs?.let { nowMs >= it } ?: true
}

@Singleton
class LocalScheduleStateStore @Inject constructor(
    private val dao: LocalPrefDao,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val mutex = Mutex()

    @Volatile
    private var cached: LocalScheduleState = LocalScheduleState()

    fun currentSync(): LocalScheduleState = cached

    fun observe(): Flow<LocalScheduleState> = dao.observe(KEY).map { raw ->
        decode(raw).also { cached = it }
    }

    suspend fun current(): LocalScheduleState = decode(dao.get(KEY)).also { cached = it }

    /** 读-改-写串行化，避免前后台检查同时更新时互相覆盖。 */
    suspend fun update(transform: (LocalScheduleState) -> LocalScheduleState): LocalScheduleState =
        mutex.withLock {
            val next = transform(decode(dao.get(KEY)))
            dao.put(LocalPrefEntity(KEY, json.encodeToString(LocalScheduleState.serializer(), next)))
            cached = next
            next
        }

    private fun decode(raw: String?): LocalScheduleState {
        if (raw.isNullOrBlank()) return LocalScheduleState()
        return runCatching { json.decodeFromString(LocalScheduleState.serializer(), raw) }
            .getOrElse { LocalScheduleState() }
    }

    companion object {
        const val KEY = "recurrence_local_schedule"
    }
}
