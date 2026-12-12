package com.todo.android.core.sync

import com.todo.android.core.data.repository.WallClock
import com.todo.android.core.data.schedule.CandidateRecord
import com.todo.android.core.data.schedule.RecurrenceCandidateStore
import com.todo.android.core.domain.CandidateBuildResult
import com.todo.android.core.domain.DeviceKeyProbe
import com.todo.android.core.domain.RecurrenceCandidate
import com.todo.android.core.domain.RecurrenceCandidateBuilder
import com.todo.android.core.domain.ExecutorKind
import com.todo.android.core.domain.PlanExecutor
import com.todo.android.core.domain.PlanRun
import com.todo.android.core.domain.PlanRunRequest
import com.todo.android.core.domain.PlanStatus
import com.todo.android.core.domain.RecurrenceErrorCodes
import com.todo.android.core.domain.RecurrencePlan
import com.todo.android.core.domain.TriggerKeys
import com.todo.android.core.network.ApiFailure
import com.todo.android.core.network.ApiResult
import com.todo.android.core.network.api.RecurrenceApi
import com.todo.android.core.network.apiCall
import com.todo.android.core.network.wire.WireDeviceRunRequest
import com.todo.android.core.network.wire.WirePlanEntry
import com.todo.android.core.network.wire.WirePlanExecutorRequest
import com.todo.android.core.network.wire.WirePlanExecutorResponse
import com.todo.android.core.network.wire.WirePlanQuotaRequest
import com.todo.android.core.network.wire.WirePlanQuotaResponse
import com.todo.android.core.network.wire.WirePlanRequestEntry
import com.todo.android.core.network.wire.WirePlanRun
import com.todo.android.core.network.wire.WirePlanRunRequest
import com.todo.android.core.network.wire.WirePlanRunResponse
import com.todo.android.core.network.wire.WirePlanStatusRequest
import com.todo.android.core.network.wire.WirePlanStatusResponse
import com.todo.android.core.network.wire.WireSchedulePreview
import com.todo.android.core.network.api.DeviceApi
import com.todo.android.core.network.wire.WireDeviceChallengeRequest
import com.todo.android.core.network.wire.WireDeviceKeyRequest
import com.todo.android.core.network.wire.WireDeviceProveRequest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 重演计划与设备执行的仓库。
 *
 * 数据源是服务端 HTTP（协议 19.5–19.7），**不写 op_log**：计划控制、额度、执行权
 * 都由服务端 Writer 串行推进，客户端只读 + 发命令。
 *
 * 设备证明按需获取并在内存里缓存到临近过期：`proof_token` 只有 10 分钟，
 * 缓存时间远小于它，过期后自动重新走「挑战 → 签名 → 换取」。
 * 私钥始终留在 AndroidKeyStore，这里只能看到公钥与签名结果。
 */
@Singleton
class RecurrenceManager @Inject constructor(
    private val api: RecurrenceApi,
    private val deviceApi: DeviceApi,
    private val templates: TemplateSource,
    private val candidates: RecurrenceCandidateStore,
    private val signer: DeviceSigner,
    private val clock: WallClock,
    private val json: Json,
) : DevicePlanGateway {
    @Volatile
    private var proofToken: String? = null

    @Volatile
    private var proofExpiresAtMs: Long = 0

    /** 公钥是否已在本进程内向服务端登记过；失败时复位以便下次重试。 */
    @Volatile
    private var keyRegistered: Boolean = false

    private val proofMutex = Mutex()

    /**
     * 手动轮次的幂等键：网络失败时保留同一个 key，重试不会生成第二棵树。
     * 业务拒绝（不可重试）时清掉，用户下次点按钮视为新的请求。
     */
    private val pendingManualKeys = HashMap<String, String>()

    // ---- 读取 ----

    override suspend fun loadPlans(workspaceId: String): ApiResult<List<RecurrencePlan>> =
        when (val result = apiCall(json) { api.listPlans(workspaceId) }) {
            is ApiResult.Success -> ApiResult.Success(result.value.plans.map { it.toDomain() })
            is ApiResult.Failure -> result
        }

    suspend fun loadRuns(
        workspaceId: String,
        planId: String,
        limit: Int = 30,
    ): ApiResult<List<PlanRun>> =
        when (val result = apiCall(json) { api.listRuns(planId, workspaceId, limit) }) {
            is ApiResult.Success -> ApiResult.Success(result.value.runs.map { it.toDomain() })
            is ApiResult.Failure -> result
        }

    // ---- 计划管理 ----

    suspend fun previewSchedule(
        workspaceId: String,
        cron: String,
        timezone: String,
        untilAt: String?,
        countLimit: Int?,
    ): ApiResult<WireSchedulePreview> = apiCall(json) {
        api.previewSchedule(buildJsonObject {
            put("workspace_id", workspaceId)
            put("cron", cron)
            put("timezone", timezone)
            if (untilAt != null) put("until_at", untilAt)
            if (countLimit != null) put("count_limit", countLimit)
        })
    }

    suspend fun createPlan(body: JsonObject): ApiResult<JsonObject> =
        apiCall(json) { api.createPlan(body) }

    suspend fun pause(workspaceId: String, planId: String): ApiResult<WirePlanStatusResponse> =
        apiCall(json) { api.setStatus(planId, WirePlanStatusRequest(workspaceId, "pause")) }

    suspend fun resume(workspaceId: String, planId: String): ApiResult<WirePlanStatusResponse> =
        apiCall(json) { api.setStatus(planId, WirePlanStatusRequest(workspaceId, "resume")) }

    suspend fun confirmPause(workspaceId: String, planId: String): ApiResult<WirePlanStatusResponse> =
        apiCall(json) { api.setStatus(planId, WirePlanStatusRequest(workspaceId, "ack_pause")) }

    suspend fun extendDeadline(workspaceId: String, planId: String, revision: Int, untilAt: String): ApiResult<JsonObject> =
        apiCall(json) {
            api.updatePlan(planId, buildJsonObject {
                put("workspace_id", workspaceId)
                put("expected_revision", revision)
                put("until_at", untilAt)
            })
        }

    suspend fun addQuota(
        workspaceId: String,
        planId: String,
        extra: Int,
        resume: Boolean = true,
    ): ApiResult<WirePlanQuotaResponse> =
        apiCall(json) { api.addQuota(planId, WirePlanQuotaRequest(workspaceId, extra, resume)) }

    /**
     * 手动请求一轮（协议 19.5）。
     *
     * 服务端按执行方分流，返回两种结果：
     * - 服务器 / 本机执行：直接生成轮次，返回 [ManualRunOutcome.Submitted]；
     * - 另一台设备执行：本机排队，返回 [ManualRunOutcome.Queued]，需要设备持有
     *   证明的是**执行方提交轮次**，排队本身不需要，所以这里不带 `X-Device-Proof`。
     *
     * `requestId` 也是排队请求的幂等键：网络失败后用同一个 ID 重试不会排两次。
     */
    suspend fun requestRun(
        workspaceId: String,
        planId: String,
        requestId: String = newRequestId(),
    ): ApiResult<ManualRunOutcome> =
        when (val result = apiCall(json) { api.requestRun(planId, WirePlanRunRequest(workspaceId, requestId)) }) {
            is ApiResult.Success -> ApiResult.Success(ManualRunOutcome.from(result.value, requestId))
            is ApiResult.Failure -> result
        }

    /**
     * 列出计划的手动请求（`GET /v1/recurrence/plans/{id}/requests`）。
     *
     * 默认只取 `pending`：界面的「已排队」状态只关心还在等待的请求。
     */
    suspend fun loadRequests(
        workspaceId: String,
        planId: String,
        includeHandled: Boolean = false,
    ): ApiResult<List<PlanRunRequest>> =
        when (
            val result = apiCall(json) {
                api.listRequests(planId, workspaceId, includeHandled)
            }
        ) {
            is ApiResult.Success -> ApiResult.Success(
                PlanRunRequest.sortByCreated(
                    result.value.requests.map { entry -> entry.toDomainPlanRequest(planId) },
                ),
            )

            is ApiResult.Failure -> result
        }

    /**
     * 一次取回工作区所有计划的手动请求，按计划 ID 分组。
     *
     * 计划列表原先对每个计划各发一次 `GET .../plans/{id}/requests`（N+1），
     * 这里换成服务端的批量端点：请求数从「计划数 + 1」降到 1。
     * 没有待处理请求的计划不会出现在结果里，界面据此决定是否占位。
     */
    suspend fun loadWorkspaceRequests(
        workspaceId: String,
        includeHandled: Boolean = false,
    ): ApiResult<Map<String, List<PlanRunRequest>>> =
        when (
            val result = apiCall(json) {
                api.listWorkspaceRequests(workspaceId, includeHandled)
            }
        ) {
            is ApiResult.Success -> ApiResult.Success(
                result.value.requests
                    .mapValues { (planId, entries) ->
                        PlanRunRequest.sortByCreated(entries.map { entry -> entry.toDomainPlanRequest(planId) })
                    }
                    .filterValues { it.isNotEmpty() },
            )

            is ApiResult.Failure -> result
        }

    /**
     * 一条请求的线上字段 → 领域模型。
     *
     * `plan_id` 正常总在返回里；缺失时回退到外层已知的计划 ID，
     * 否则界面拿到空 ID 就分不到正确的计划卡。
     */
    private fun WirePlanRequestEntry.toDomainPlanRequest(knownPlanId: String): PlanRunRequest = PlanRunRequest(
        requestId = requestId,
        planId = planId.ifBlank { knownPlanId },
        requestedBy = requestedBy,
        status = status,
        createdAtMs = createdAtMs,
        handledAtMs = handledAtMs,
    )

    /**
     * 取消一条还在等待的手动请求（`DELETE .../requests/{request_id}`）。
     *
     * 只有发起者或 owner/editor 能取消；已处理的请求服务端会原样返回 `cancelled: false`。
     */
    suspend fun cancelRequest(
        workspaceId: String,
        planId: String,
        requestId: String,
    ): ApiResult<Boolean> =
        when (val result = apiCall(json) { api.cancelRequest(planId, requestId, workspaceId) }) {
            is ApiResult.Success -> ApiResult.Success(result.value.cancelled)
            is ApiResult.Failure -> result
        }

    suspend fun deletePlan(workspaceId: String, planId: String): ApiResult<Boolean> =
        when (val result = apiCall(json) { api.deletePlan(planId, workspaceId) }) {
            is ApiResult.Success -> ApiResult.Success(result.value.deleted)
            is ApiResult.Failure -> result
        }

    /** 执行方交接：`request` 停调度待确认，`confirm` 才切换并推进执行版本，`abort` 放弃。 */
    suspend fun setExecutor(
        workspaceId: String,
        planId: String,
        action: String,
        executorKind: ExecutorKind,
        executorId: String? = null,
    ): ApiResult<WirePlanExecutorResponse> = apiCall(json) {
        api.setExecutor(
            planId,
            WirePlanExecutorRequest(
                workspaceId = workspaceId,
                action = action,
                executorKind = executorKind.code,
                executorId = executorId,
            ),
        )
    }

    // ---- 设备提交 ----

    /**
     * 用本机设备提交一轮（协议 19.7）。
     *
     * 设备是执行方时，服务端不再替它展开任务树：本类先在本地展开候选
     * （`candidates` + `id_map`），服务端校验结构、来源修订与 ID 后采纳。
     *
     * - 模板来源先取模板的当前定义与修订；`inline` / `snapshot` 直接用计划里的定义；
     * - 服务端回 `revision_conflict` 时重新取模板并展开，**只重试一次**；
     * - 服务端回 `candidate_conflict` 时把候选存成本地草稿并**不自动重试**
     *   （同一份 ID 重试一定还是冲突，需要用户介入）；
     * - 日志只写计划 ID 与结果，草稿里的任务正文只留在本地存储。
     *
     * @param referenceMs 本轮触发时刻（定时轮次用服务端给的 `next_due_ms`，手动轮次用当前时间），
     *   相对时间以它换算成绝对时间。
     */
    suspend fun submitDeviceRun(
        workspaceId: String,
        plan: RecurrencePlan,
        deviceId: String,
        triggerKey: String,
        triggerKind: String = TRIGGER_KIND_MANUAL,
        referenceMs: Long,
    ): ApiResult<WirePlanRunResponse> {
        val candidate = when (val prepared = prepareCandidate(workspaceId, plan, referenceMs)) {
            is ApiResult.Success -> prepared.value
            is ApiResult.Failure -> {
                recordCandidate(
                    workspaceId = workspaceId,
                    plan = plan,
                    result = CandidateRecord.RESULT_INVALID,
                    message = prepared.failure.message,
                    candidate = null,
                )
                return prepared
            }
        }

        val proof = when (val token = ensureProofToken(deviceId)) {
            is ApiResult.Success -> token.value
            is ApiResult.Failure -> {
                recordCandidate(
                    workspaceId = workspaceId,
                    plan = plan,
                    result = CandidateRecord.RESULT_FAILED,
                    message = token.failure.message,
                    candidate = candidate,
                )
                return token
            }
        }

        var used = candidate
        var retried = false
        var result = postDeviceRun(workspaceId, plan.planId, proof, triggerKind, triggerKey, used)
        if (result is ApiResult.Failure && result.failure.code == RecurrenceErrorCodes.REVISION_CONFLICT) {
            // 模板已被其它设备更新：重新取模板 → 重新展开 → 重试一次（不无限重试）。
            when (val reloaded = prepareCandidate(workspaceId, plan, referenceMs)) {
                is ApiResult.Success -> {
                    used = reloaded.value
                    retried = true
                    result = postDeviceRun(workspaceId, plan.planId, proof, triggerKind, triggerKey, used)
                }

                is ApiResult.Failure -> {
                    recordCandidate(
                        workspaceId = workspaceId,
                        plan = plan,
                        result = CandidateRecord.RESULT_FAILED,
                        message = reloaded.failure.message,
                        candidate = used,
                        retried = true,
                    )
                    return reloaded
                }
            }
        }

        when (result) {
            is ApiResult.Success -> recordCandidate(
                workspaceId = workspaceId,
                plan = plan,
                result = CandidateRecord.RESULT_SUBMITTED,
                message = "已用本机提交一轮（本轮 ${used.nodeCount} 个节点）",
                candidate = used,
                retried = retried,
            )

            is ApiResult.Failure -> recordCandidate(
                workspaceId = workspaceId,
                plan = plan,
                result = if (result.failure.code == RecurrenceErrorCodes.CANDIDATE_CONFLICT) {
                    CandidateRecord.RESULT_CANDIDATE_CONFLICT
                } else {
                    CandidateRecord.RESULT_FAILED
                },
                message = result.failure.message,
                candidate = used,
                retried = retried,
            )
        }
        return result
    }

    /** 按协议提交：请求体带本地展开的候选树与 ID 映射。 */
    private suspend fun postDeviceRun(
        workspaceId: String,
        planId: String,
        proof: String,
        triggerKind: String,
        triggerKey: String,
        candidate: RecurrenceCandidate,
    ): ApiResult<WirePlanRunResponse> {
        val result = apiCall(json) {
            api.submitDeviceRun(
                planId = planId,
                proofToken = proof,
                body = WireDeviceRunRequest(
                    workspaceId = workspaceId,
                    triggerKind = triggerKind,
                    triggerKey = triggerKey,
                    candidates = candidate.document,
                    // 只有模板来源需要带修订；非模板来源传 0，服务端也不用它校验。
                    candidateRevision = candidate.revision.takeIf { it > 0 },
                    idMap = candidate.idMap.takeIf { it.isNotEmpty() },
                ),
            )
        }
        // 证明被拒时立刻丢弃缓存：下次提交会重新挑战+签名，而不是一直拿坏令牌撞墙。
        if (result is ApiResult.Failure && result.failure.code in PROOF_REJECT_CODES) {
            invalidateProof()
        }
        return result
    }

    /**
     * 取本轮要提交的候选。
     *
     * 模板来源每次都重新取模板：模板可能已被别的设备更新，只有取到当前修订，
     * 服务端的 `candidate_revision` 校验才会通过。
     */
    private suspend fun prepareCandidate(
        workspaceId: String,
        plan: RecurrencePlan,
        referenceMs: Long,
    ): ApiResult<RecurrenceCandidate> =
        if (plan.isTemplateSource) {
            loadTemplateCandidate(workspaceId, plan, referenceMs)
        } else {
            buildCandidate(plan.definition, referenceMs, revision = 0)
        }

    /** 模板来源：取当前模板定义与修订后本地展开。 */
    private suspend fun loadTemplateCandidate(
        workspaceId: String,
        plan: RecurrencePlan,
        referenceMs: Long,
    ): ApiResult<RecurrenceCandidate> {
        val templateId = plan.sourceId?.takeIf { it.isNotBlank() }
            ?: return ApiResult.Failure(
                ApiFailure(
                    code = RecurrenceErrorCodes.PLAN_SOURCE_MISSING,
                    message = "计划缺少模板来源 ID，无法在本机生成候选",
                    retryable = false,
                ),
            )
        return when (val snapshot = templates.loadTemplate(workspaceId, templateId)) {
            is ApiResult.Success -> buildCandidate(
                definition = snapshot.value.definition,
                referenceMs = referenceMs,
                revision = snapshot.value.revision,
            )

            is ApiResult.Failure -> snapshot
        }
    }

    /** 纯函数展开：结构不合法转成不可重试的 [ApiFailure]，界面按错误码展示原因。 */
    private fun buildCandidate(
        definition: JsonObject?,
        referenceMs: Long,
        revision: Int,
    ): ApiResult<RecurrenceCandidate> =
        when (
            val built = RecurrenceCandidateBuilder.build(
                definition = definition,
                referenceMs = referenceMs,
                revision = revision,
                newLocalId = ::newCandidateId,
            )
        ) {
            is CandidateBuildResult.Ready -> ApiResult.Success(built.candidate)

            is CandidateBuildResult.Invalid -> ApiResult.Failure(
                ApiFailure(
                    code = built.error.code,
                    message = built.error.message ?: "本机无法生成候选",
                    retryable = false,
                ),
            )
        }

    /**
     * 记下本轮候选结果（local_prefs，不进 op_log）。
     *
     * `candidate_conflict` 时把候选文档作为草稿一起保存：用户能在界面上看到并手动重试，
     * 但本类不会自动重试同一份 ID。**不写日志**：草稿里有任务标题等正文。
     */
    private suspend fun recordCandidate(
        workspaceId: String,
        plan: RecurrencePlan,
        result: String,
        message: String,
        candidate: RecurrenceCandidate?,
        retried: Boolean = false,
    ) {
        val target = workspaceId.ifBlank { plan.workspaceId }.ifBlank { return }
        candidates.save(
            target,
            CandidateRecord(
                planId = plan.planId,
                generatedAtMs = clock.nowMs(),
                result = result,
                message = message,
                nodeCount = candidate?.nodeCount ?: 0,
                revision = candidate?.revision ?: 0,
                draft = if (result == CandidateRecord.RESULT_CANDIDATE_CONFLICT) {
                    candidate?.documentText()
                } else {
                    null
                },
                retried = retried,
            ),
        )
    }

    /**
     * 定时提交一轮（协议 19.7，`trigger_kind = "cron"`）。
     *
     * 触发键由调用方按 `sched:{next_due_ms}` 约定给出，它同时是幂等键：
     * 网络重试、前后台重复触发都会返回服务端原有的那一轮（`created = false`）。
     * 参考时刻取该触发点，保证同一次触发无论重试几次都展开同一棵树。
     */
    override suspend fun submitScheduledRun(
        workspaceId: String,
        plan: RecurrencePlan,
        deviceId: String,
        triggerKey: String,
        referenceMs: Long,
    ): ApiResult<ScheduledRunAck> =
        when (
            val result = submitDeviceRun(
                workspaceId = workspaceId,
                plan = plan,
                deviceId = deviceId,
                triggerKey = triggerKey,
                triggerKind = TRIGGER_KIND_CRON,
                referenceMs = referenceMs,
            )
        ) {
            is ApiResult.Success -> ApiResult.Success(
                ScheduledRunAck(
                    created = result.value.created,
                    nextDueAtMs = result.value.nextDueMs,
                    countUsed = result.value.countUsed,
                    status = result.value.status,
                ),
            )

            is ApiResult.Failure -> result
        }

    /**
     * 本机手动提交一轮，使用稳定的幂等键。
     *
     * 网络失败后重试复用同一个 `trigger_key`，服务端返回原轮次而不是再生成一棵树。
     * 参考时刻用当前时间：手动轮的相对时间从「点击这一刻」开始算。
     */
    suspend fun submitDeviceManualRun(
        workspaceId: String,
        plan: RecurrencePlan,
        deviceId: String,
    ): ApiResult<WirePlanRunResponse> {
        val key = synchronized(pendingManualKeys) {
            pendingManualKeys.getOrPut(plan.planId) { TriggerKeys.manual(newRequestId()) }
        }
        val result = submitDeviceRun(
            workspaceId = workspaceId,
            plan = plan,
            deviceId = deviceId,
            triggerKey = key,
            triggerKind = TRIGGER_KIND_MANUAL,
            referenceMs = clock.nowMs(),
        )
        synchronized(pendingManualKeys) {
            when {
                result is ApiResult.Success -> pendingManualKeys.remove(plan.planId)
                result is ApiResult.Failure && !result.failure.retryable -> pendingManualKeys.remove(plan.planId)
            }
        }
        return result
    }

    /** 本地候选 ID：`cand-<uuid>`（41 字符，落在服务端 1–64 的限制内）。 */
    private fun newCandidateId(): String = "cand-" + UUID.randomUUID()

    /**
     * 取一个可用的 `proof_token`。
     *
     * 流程严格按协议：登记公钥 → 取一次性挑战 → 本地签名 `"{device_id}:{nonce}"` → 换取证明。
     * 任何一步失败都返回带中文原因的 [ApiResult.Failure]，不会退化成「无凭据提交」。
     */
    suspend fun ensureProofToken(deviceId: String): ApiResult<String> {
        if (deviceId.isBlank()) return deviceExecutionFailure("设备标识为空，无法提交轮次")
        cachedProof()?.let { return ApiResult.Success(it) }
        return proofMutex.withLock {
            cachedProof()?.let { return@withLock ApiResult.Success(it) }
            refreshProofLocked(deviceId)
        }
    }

    /** 丢弃缓存的证明（例如收到 401 之后），下次调用会重新换取。 */
    fun invalidateProof() {
        proofToken = null
        proofExpiresAtMs = 0
    }

    private fun cachedProof(): String? {
        val token = proofToken ?: return null
        if (proofExpiresAtMs - PROOF_SAFETY_MS <= System.currentTimeMillis()) return null
        return token
    }

    private suspend fun refreshProofLocked(deviceId: String): ApiResult<String> {
        val probe = signer.ensureKey()
        if (probe != DeviceKeyProbe.SUPPORTED) {
            return deviceExecutionFailure(
                "本机无法生成设备密钥（$probe），只能管理计划或手动请求",
            )
        }
        val publicKey = signer.publicKeyHex()
            ?: return deviceExecutionFailure("读取设备公钥失败，无法完成设备登记")

        if (!keyRegistered) {
            val registered = apiCall(json) { deviceApi.registerKey(WireDeviceKeyRequest(deviceId, publicKey)) }
            if (registered is ApiResult.Failure) {
                // 设备未登记/已吊销是服务端给予的明确结论，原样交给上层映射成中文。
                return registered
            }
            keyRegistered = true
        }

        val challenge = when (
            val result = apiCall(json) { deviceApi.challenge(WireDeviceChallengeRequest(deviceId)) }
        ) {
            is ApiResult.Success -> result.value
            is ApiResult.Failure -> {
                // 服务端说「还没有公钥」：说明登记记录被清过（重装/轮换），
                // 下次必须重新走登记，否则会一直卡在 device_key_missing。
                if (result.failure.code == RecurrenceErrorCodes.DEVICE_KEY_MISSING) {
                    keyRegistered = false
                }
                return result
            }
        }
        if (challenge.nonce.isBlank()) {
            return deviceExecutionFailure("服务端没有返回设备挑战，请稍后重试")
        }

        val signature = signer.signHex("$deviceId:${challenge.nonce}")
            ?: return deviceExecutionFailure("设备签名失败，请重新登记设备密钥")

        val proof = when (
            val result = apiCall(json) {
                deviceApi.prove(WireDeviceProveRequest(deviceId, challenge.nonce, signature))
            }
        ) {
            is ApiResult.Success -> result.value
            is ApiResult.Failure -> return result
        }
        if (proof.proofToken.isBlank()) {
            return deviceExecutionFailure("服务端没有返回设备证明，请稍后重试")
        }
        proofToken = proof.proofToken
        proofExpiresAtMs = proof.expiresAtMs
        return ApiResult.Success(proof.proofToken)
    }

    private fun deviceExecutionFailure(message: String): ApiResult.Failure = ApiResult.Failure(
        ApiFailure(
            code = RecurrenceErrorCodes.DEVICE_EXECUTION_UNAVAILABLE,
            message = message,
            retryable = false,
        ),
    )

    private fun newRequestId(): String = UUID.randomUUID().toString().replace("-", "")

    private companion object {
        /** 定时触发的 `trigger_kind`。 */
        const val TRIGGER_KIND_CRON = "cron"

        /** 手动触发的 `trigger_kind`。 */
        const val TRIGGER_KIND_MANUAL = "manual"

        /** 提前 60 秒判定过期，避免拿到一个「刚好过期」的证明。 */
        const val PROOF_SAFETY_MS = 60_000L

        /** 这些错误码说明「证明本身不被接受」，必须重新换取。 */
        val PROOF_REJECT_CODES = setOf("invalid_signature", "unauthorized", "invalid_access_token")
    }
}

/** wire → 领域模型。归一化 int/double 与未知状态，界面只读领域模型。 */
internal fun WirePlanEntry.toDomain(): RecurrencePlan {
    val plan = plan
    val limit = plan.countLimit.takeIf { it >= 0 }?.toInt()
    return RecurrencePlan(
        planId = plan.planId,
        workspaceId = plan.workspaceId,
        name = plan.name.ifBlank { "未命名计划" },
        status = PlanStatus.fromCode(status),
        statusReason = statusReason,
        executor = PlanExecutor(ExecutorKind.fromCode(executorKind), executorId, executorEpoch),
        pendingExecutor = pendingExecutorKind
            ?.takeIf { it.isNotBlank() }
            ?.let { PlanExecutor(ExecutorKind.fromCode(it), pendingExecutorId, executorEpoch) },
        countLimit = limit,
        countUsed = countUsed,
        runCount = runs,
        nextDueAtMs = nextDueMs,
        trigger = plan.trigger,
        cron = plan.cron,
        timezone = plan.timezone,
        mountTaskId = plan.mountTaskId,
        sourceKind = plan.sourceKind,
        revision = plan.revision,
        skipIfRunning = plan.skipIfRunning,
        pausedAtMs = pausedAtMs,
        resumedAtMs = resumedAtMs,
        untilAt = plan.untilAt,
        // 本地展开候选要用计划来源：inline / snapshot 直接可用，template 要另取模板。
        sourceId = plan.sourceId,
        definition = plan.definition as? JsonObject,
    )
}

internal fun WirePlanRun.toDomain(): PlanRun = PlanRun(
    runId = runId,
    triggerKind = triggerKind,
    triggerKey = triggerKey,
    scheduledAtMs = scheduledAtMs,
    rootTaskId = rootTaskId,
    status = status,
    submittedAt = submittedAt,
)
