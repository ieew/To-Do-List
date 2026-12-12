package com.todo.android.core.sync

import com.todo.android.core.data.repository.OpRepository
import com.todo.android.core.data.repository.PulledOp
import com.todo.android.core.data.repository.ReauthCloudLocalChangedException
import com.todo.android.core.data.repository.ReauthPendingSnapshot
import com.todo.android.core.data.repository.ReauthReceipt
import com.todo.android.core.domain.Hlc
import com.todo.android.core.domain.OpSource
import com.todo.android.core.network.ApiResult
import com.todo.android.core.network.BaseUrl
import com.todo.android.core.network.ServerConfig
import com.todo.android.core.network.api.AuthApi
import com.todo.android.core.network.apiCall
import com.todo.android.core.network.session.SessionManager
import com.todo.android.core.network.session.SessionTokens
import com.todo.android.core.network.wire.*
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json

sealed interface RecoveryOutcome {
    /** [discarded] 是服务端逐条隔离掉的、无法恢复的本机修改数量。 */
    data class Success(val discarded: Int = 0) : RecoveryOutcome
    data class Review(val conflicts: List<RecoveryConflict>) : RecoveryOutcome
    data class Failure(val message: String) : RecoveryOutcome
}

@Singleton
class RecoveryManager @Inject constructor(
    private val auth: AuthApi,
    private val sessions: SessionManager,
    private val repository: OpRepository,
    private val engine: SyncEngine,
    private val config: ServerConfig,
    private val json: Json,
) {
    private data class Attempt(val requestId: String, val snapshot: ReauthPendingSnapshot)
    private var attempt: Attempt? = null
    private var review: RecoveryConflicts? = null
    private var cloudRequestId: String? = null
    private var owner: String? = null

    suspend fun start(password: String): RecoveryOutcome = recover { session ->
        repository.reauthCloudToken()?.let { return@recover activateCloud(session, it) }
        val snapshot = repository.reauthPendingSnapshot()
        val current = attempt?.takeIf { it.snapshot == snapshot }
            ?: Attempt(UUID.randomUUID().toString(), snapshot).also { attempt = it; review = null }
        accept(session, apiCall(json) {
            auth.reauth(RecoveryRequest(session.username, password, session.userId, session.deviceId,
                current.requestId, current.snapshot.baseSeq, current.snapshot.ops.map { WireMapper.toOut(it.op) }))
        })
    }

    suspend fun resolve(choices: List<RecoveryChoice>): RecoveryOutcome = recover { session ->
        repository.reauthCloudToken()?.let { return@recover activateCloud(session, it) }
        val current = requireNotNull(review)
        if (repository.reauthPendingSnapshot() != attempt?.snapshot) {
            return@recover RecoveryOutcome.Failure("本机待同步数据已变化，请取消并重新登录后再处理冲突")
        }
        val byId = choices.associateBy { it.id }
        require(choices.size == current.conflicts.size && byId.size == choices.size)
        require(current.conflicts.all { row ->
            val selected = byId[row.id]
            selected != null && selected.version == row.version &&
                (selected.choice == "cloud" || selected.choice == "local" && row.canKeepLocal)
        })
        accept(session, apiCall(json) { auth.resolveReauth(RecoveryResolveRequest(current.resolutionToken, choices)) })
    }

    suspend fun useCloud(password: String): RecoveryOutcome = recover { session ->
        repository.reauthCloudToken()?.let { return@recover activateCloud(session, it) }
        val original = repository.reauthCloudLocalSnapshot()
        run {
            val id = cloudRequestId ?: UUID.randomUUID().toString().also { cloudRequestId = it }
            val first = when (val result = apiCall(json) {
                auth.startCloudRecovery(RecoveryCloudRequest(session.username, password, session.userId, session.deviceId, id))
            }) {
                is ApiResult.Success -> result.value
                is ApiResult.Failure -> return@recover cloudFailure(result)
            }
            val allowed = first.workspaces.map { it.workspaceId }
            require(first.snapshotToken.isNotBlank() && first.serverSeq >= 0)
            require(allowed.none { it.isBlank() } && allowed.toSet().size == allowed.size)
            val serverHlc = validatedCloudHlc(first.serverHlc)
            val allowedSet = allowed.toSet()
            val ops = mutableListOf<PulledOp>()
            val seen = mutableSetOf<String>()
            var after = 0L
            var page = first
            while (true) {
                require(page.snapshotToken == first.snapshotToken && page.serverSeq == first.serverSeq &&
                    page.serverHlc == first.serverHlc && page.workspaces == first.workspaces)
                var lastSeq = after
                for (wire in page.ops) {
                    val seq = requireNotNull(wire.seq)
                    val op = requireNotNull(WireMapper.toDomain(wire))
                    validatedCloudHlc(wire.hlc)
                    require(seq > lastSeq && seq <= page.nextAfterSeq && seen.add(op.opId))
                    require(op.opId.isNotBlank() && op.entityId.isNotBlank() && op.workspaceId in allowedSet &&
                        OpSource.fromWire(wire.source) != null)
                    lastSeq = seq
                    ops += PulledOp(op, seq)
                }
                // 授权工作区之间允许全局序号有空洞；服务端的游标就是末项序号。
                require(page.nextAfterSeq == lastSeq && lastSeq <= page.serverSeq)
                if (!page.hasMore) break
                require(page.nextAfterSeq > after)
                after = page.nextAfterSeq
                page = when (val result = apiCall(json) { auth.pageCloudRecovery(RecoveryCloudPageRequest(first.snapshotToken, after)) }) {
                    is ApiResult.Success -> result.value
                    is ApiResult.Failure -> return@recover cloudFailure(result)
                }
            }
            requireNotNull(repository.backupNow()) { "无法备份原本机数据库" }
            val response = when (val result = requestCloudActivation(first.snapshotToken)) {
                is ApiResult.Success -> result.value
                is ApiResult.Failure -> return@recover cloudFailure(result)
            }
            validateCloudActivation(session, response)
            require(response.serverSeq == first.serverSeq && response.serverHlc == first.serverHlc &&
                response.workspaces.map { it.workspaceId }.let { it.size == allowed.size && it.toSet() == allowedSet })
            try {
                repository.replaceFromReauthCloud(original, ops, first.serverSeq, serverHlc,
                    session.userId, key(session), allowed, first.snapshotToken)
            } catch (e: ReauthCloudLocalChangedException) {
                cloudRequestId = null
                return@recover RecoveryOutcome.Failure(requireNotNull(e.message))
            }
            admitInstalledCloud(session, response)
        }
    }

    private suspend fun requestCloudActivation(token: String) =
        apiCall(json) { auth.activateCloudRecovery(RecoveryCloudActivation(token)) }

    // 兼容旧版本在激活前写入的 token，以及新版本安装提交后、保存会话前被中断的情况。
    private suspend fun activateCloud(session: SessionTokens, token: String): RecoveryOutcome =
        when (val result = requestCloudActivation(token)) {
            is ApiResult.Success -> {
                validateCloudActivation(session, result.value)
                require(repository.syncAccount() == key(session) && repository.currentUserId() == session.userId &&
                    repository.syncCursor() == result.value.serverSeq)
                admitInstalledCloud(session, result.value)
            }
            is ApiResult.Failure -> {
                if (isUnusableCloudAttempt(result)) repository.clearReauthCloudToken()
                val failure = cloudFailure(result)
                RecoveryOutcome.Failure("${failure.message}；原本机数据已备份")
            }
        }

    private fun isUnusableCloudAttempt(result: ApiResult.Failure) =
        result.failure.code in setOf("reauth_snapshot_stale", "reauth_expired")

    private fun cloudFailure(result: ApiResult.Failure): RecoveryOutcome.Failure {
        if (isUnusableCloudAttempt(result)) cloudRequestId = null
        return RecoveryOutcome.Failure(result.failure.message)
    }

    private fun validateCloudActivation(session: SessionTokens, response: RecoveryResponse) {
        require(response.user.userId == session.userId && response.serverSeq >= 0 && response.results.isEmpty())
        validatedCloudHlc(response.serverHlc)
        val tokens = response.tokens
        require(tokens.accessToken.isNotBlank() && tokens.refreshToken.isNotBlank() &&
            tokens.accessExpiresAt > 0 && tokens.refreshExpiresAt > 0)
    }

    private fun validatedCloudHlc(hlc: WireHlc): Hlc {
        require(hlc.physicalMs >= 0 && hlc.counter in 0 until Long.MAX_VALUE && hlc.nodeId.isNotBlank())
        return WireMapper.toDomain(hlc)
    }

    private suspend fun admitInstalledCloud(session: SessionTokens, response: RecoveryResponse): RecoveryOutcome {
        val outcome = finish(session, response)
        repository.clearReauthCloudToken()
        return outcome
    }

    private companion object {
        /** 这些失败说明当前恢复尝试本身已不可用，必须丢弃后重建。 */
        val INVALID_ATTEMPT_CODES = setOf("reauth_expired", "reauth_invalid_op")
    }

    private suspend fun accept(session: SessionTokens, result: ApiResult<RecoveryResponse>): RecoveryOutcome = when (result) {
        is ApiResult.Success -> {
            val response = result.value
            require(response.user.userId == session.userId)
            repository.applyReauthReceipts(requireNotNull(attempt).snapshot,
                response.results.map { ReauthReceipt(it.opId, it.status, it.seq, it.replacementOpId) },
                WireMapper.toDomain(response.serverHlc))
            finish(session, response)
        }
        is ApiResult.Failure -> {
            val next = result.failure.recoveryConflicts
            if (next != null && next.conflicts.isNotEmpty()) {
                review = next
                RecoveryOutcome.Review(next.conflicts)
            } else {
                // 凭证过期、或本机待恢复数据被服务端判为不合法时，旧尝试已经没用：
                // 清掉它，下次重新输入密码会用新的请求 ID 重建，否则会一直按同一条记录被拒
                // （Windows 端此前正是这样卡在「待恢复操作无效」上）。
                if (result.failure.code in INVALID_ATTEMPT_CODES) clearAttempt()
                RecoveryOutcome.Failure(result.failure.message)
            }
        }
    }

    private suspend fun finish(session: SessionTokens, response: RecoveryResponse): RecoveryOutcome {
        require(response.user.userId == session.userId)
        val tokens = response.tokens
        sessions.save(session.copy(accessToken = tokens.accessToken, refreshToken = tokens.refreshToken,
            accessExpiresAt = tokens.accessExpiresAt, refreshExpiresAt = tokens.refreshExpiresAt,
            username = response.user.username, displayName = response.user.displayName))
        clearAttempt()
        return RecoveryOutcome.Success(
            response.results.count { it.status == "discarded" },
        )
    }

    fun cancel() = clearAttempt()

    private fun clearAttempt() {
        attempt = null
        review = null
        cloudRequestId = null
        owner = null
    }

    private fun key(session: SessionTokens) = "${BaseUrl.normalize(session.serverUrl)}|${session.userId}"

    private suspend fun recover(block: suspend (SessionTokens) -> RecoveryOutcome): RecoveryOutcome {
        return try {
            val outcome = engine.withRecovery {
                val session = sessions.load()
                if (session == null || session.hasCredentials || engine.state.value.status != SyncStatus.AUTH_REQUIRED) {
                    return@withRecovery RecoveryOutcome.Failure("只有登录已过期时才能恢复原账号")
                }
                val key = key(session)
                if (owner != key) clearAttempt()
                owner = key
                config.update(session.serverUrl)
                block(session)
            }
            if (outcome is RecoveryOutcome.Success) {
                engine.bootstrap()
                engine.runOnce()
            }
            outcome
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            RecoveryOutcome.Failure("无法完成登录恢复，请重试")
        }
    }
}
