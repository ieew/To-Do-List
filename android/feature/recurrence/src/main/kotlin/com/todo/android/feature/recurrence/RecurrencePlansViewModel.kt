package com.todo.android.feature.recurrence

import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.todo.android.core.data.ProjectionHolder
import com.todo.android.core.data.schedule.CandidateRecord
import com.todo.android.core.data.schedule.LocalScheduleState
import com.todo.android.core.data.schedule.LocalScheduleStateStore
import com.todo.android.core.data.schedule.RecurrenceCandidateStore
import com.todo.android.core.dsh.DshManager
import com.todo.android.core.domain.DeviceExecution
import com.todo.android.core.domain.DeviceExecutionBlocker
import com.todo.android.core.domain.DeviceExecutionCapability
import com.todo.android.core.domain.DeviceSchedulePolicy
import com.todo.android.core.domain.LocalScheduleAvailability
import com.todo.android.core.domain.PlanAction
import com.todo.android.core.domain.PlanActionPolicy
import com.todo.android.core.domain.PlanRun
import com.todo.android.core.domain.PlanRunRequest
import com.todo.android.core.domain.PlanRunRequestPolicy
import com.todo.android.core.domain.RecurrencePlan
import com.todo.android.core.domain.recurrenceErrorFor
import com.todo.android.core.network.ApiResult
import com.todo.android.core.sync.DeviceSigner
import com.todo.android.core.sync.TemplateManager
import com.todo.android.core.sync.TemplateSummary
import com.todo.android.core.sync.ManualRunOutcome
import com.todo.android.core.sync.RecurrenceManager
import com.todo.android.core.sync.SyncEngine
import com.todo.android.core.sync.SyncStatus
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/** 列表行：计划 + 最近一轮（服务端只给计数，最近一轮单独按需取）。 */
data class PlanRow(
    val plan: RecurrencePlan,
    val latestRun: PlanRun?,
)

data class RecurrencePlansUiState(
    val loading: Boolean = true,
    val signedIn: Boolean = false,
    val workspaceId: String = "",
    val workspaceName: String = "",
    val rows: List<PlanRow> = emptyList(),
    /** 本机能否承担设备执行；`null` 表示还没探测完。 */
    val capability: DeviceExecutionCapability? = null,
    val isOwner: Boolean = false,
    val canEdit: Boolean = false,
    val taskLists: List<Pair<String, String>> = emptyList(),
    val tasks: List<Pair<String, String>> = emptyList(),
    val templates: List<TemplateSummary> = emptyList(),
    val templatesError: String? = null,
    val templatesLoading: Boolean = false,
    val creating: Boolean = false,
    val createError: String? = null,
    val createdPlanId: String? = null,
    val error: String? = null,
    val toast: String? = null,
    /** 本机已登记的设备 ID；为空表示还没取到（或未登记）。 */
    val thisDeviceId: String = "",
    /** 本机调度的最近状态（上次检查时间与结果），来自本地存储。 */
    val localSchedule: LocalScheduleState = LocalScheduleState(),
    /** 各计划最近一次「离线候选」生成结果（local_prefs），按计划 ID 索引。 */
    val candidateRecords: Map<String, CandidateRecord> = emptyMap(),
    /** 各计划待处理的手动请求（协议 19.5），按计划 ID 索引；空列表不占位。 */
    val requests: Map<String, List<PlanRunRequest>> = emptyMap(),
    /** 本机本次会话发起、仍在等待的请求 ID（用于给出「可取消」提示）。 */
    val localRequestIds: Set<String> = emptySet(),
) {
    /** 某个计划的候选状态；没有生成过时为 `null`。 */
    fun candidateFor(planId: String): CandidateRecord? = candidateRecords[planId]

    val deviceExecutionHint: String
        get() = capability?.reasonOrEmpty ?: "正在检查本机设备能力"

    /** 本机调度是否启用：列表页据此显示一行摘要。 */
    val localScheduleAvailability: LocalScheduleAvailability
        get() = DeviceSchedulePolicy.localAvailability(
            plans = rows.map { it.plan },
            capability = capability
                ?: DeviceExecutionCapability.Unavailable(DeviceExecutionBlocker.PROBE_PENDING),
            thisDeviceId = thisDeviceId,
        )

    /** 某个计划的排队摘要；没有待处理请求时为 null（列表卡不占位）。 */
    fun requestSummary(planId: String): String? =
        PlanRunRequestPolicy.summaryLine(requests[planId].orEmpty(), localRequestIds)

    /** 该计划是否能「请求执行方运行」：执行方必须是另一台设备。 */
    fun canRequestExecutor(plan: RecurrencePlan): Boolean =
        PlanActionPolicy.availability(
            plan = plan,
            action = PlanAction.REQUEST_EXECUTOR_RUN,
            capability = capability
                ?: DeviceExecutionCapability.Unavailable(DeviceExecutionBlocker.PROBE_PENDING),
            thisDeviceId = thisDeviceId,
            isOwner = isOwner,
            canEdit = canEdit,
        ).allowed
}

/**
 * 计划列表。
 *
 * 数据全部来自服务端 HTTP（`GET /v1/recurrence/plans` + 每个计划最近一轮），
 * 与本地 op 投影无关：计划控制记录不进 op_log，本页也不写 op_log。
 */
@HiltViewModel
class RecurrencePlansViewModel @Inject constructor(
    private val manager: RecurrenceManager,
    private val projectionHolder: ProjectionHolder,
    private val signer: DeviceSigner,
    private val templateManager: TemplateManager,
    private val syncEngine: SyncEngine,
    private val scheduleState: LocalScheduleStateStore,
    private val candidateStore: RecurrenceCandidateStore,
    private val dsh: DshManager,
) : ViewModel() {
    private val _state = MutableStateFlow(RecurrencePlansUiState())
    val state: StateFlow<RecurrencePlansUiState> = _state.asStateFlow()

    private var workspaceId: String = ""
    private var bound = false
    private var scheduleBound = false

    /** 候选状态订阅：切换工作区时要换 key，旧订阅必须取消。 */
    private var candidateJob: Job? = null

    fun start(id: String) {
        val target = id.ifBlank { projectionHolder.projection.value.activeWorkspaceId }
        if (bound && workspaceId == target) {
            refresh()
            return
        }
        workspaceId = target
        bound = true
        applyLocal()
        _state.value = _state.value.copy(loading = true, error = null)
        detectCapability()
        bindLocalSchedule()
        bindCandidateRecords()
        loadDeviceId()
        refresh()
    }

    /** 刷新：联网取计划列表，再并发取每个计划的最近一轮。 */
    fun refresh() {
        if (workspaceId.isBlank()) {
            _state.value = _state.value.copy(loading = false)
            return
        }
        viewModelScope.launch {
            _state.value = _state.value.copy(loading = true, error = null)
            when (val result = manager.loadPlans(workspaceId)) {
                is com.todo.android.core.network.ApiResult.Success -> {
                    val rows = result.value.map { plan ->
                        PlanRow(plan = plan, latestRun = latestRunOrNull(plan.planId))
                    }
                    // 待处理请求只对「设备执行」有意义；一次批量取回，按 plan_id 分发到各计划卡。
                    // 原先对每个计划各发一次（N+1），计划多时请求数线性增长。
                    val requests = workspaceRequestsOrEmpty()
                    _state.value = _state.value.copy(loading = false, rows = rows, requests = requests)
                }

                is com.todo.android.core.network.ApiResult.Failure -> {
                    val message = recurrenceErrorFor(result.failure.code, result.failure.message).message
                        ?: "加载重演计划失败"
                    _state.value = _state.value.copy(loading = false, error = message)
                }
            }
        }
    }

    suspend fun previewSchedule(cron: String, timezone: String, untilAt: String?, countLimit: Int?) =
        manager.previewSchedule(workspaceId, cron, timezone, untilAt, countLimit)

    fun preparePlanForm() {
        if (_state.value.creating) return
        applyLocal()
        _state.value = _state.value.copy(createdPlanId = null, createError = null)
    }

    fun loadPlanTemplates() {
        if (_state.value.templatesLoading) return
        val target = workspaceId
        _state.value = _state.value.copy(templatesLoading = true, templatesError = null, templates = emptyList())
        viewModelScope.launch {
            val result = templateManager.loadTemplates(target)
            if (workspaceId != target) return@launch
            _state.value = when (result) {
                is ApiResult.Success -> _state.value.copy(templates = result.value, templatesLoading = false)
                is ApiResult.Failure -> _state.value.copy(
                    templatesLoading = false,
                    templatesError = result.failure.message ?: "无法读取模板",
                )
            }
        }
    }

    fun createPlan(body: JsonObject, executorDeviceId: String?) {
        val state = _state.value
        if (!state.canEdit || state.creating) return
        if (executorDeviceId != null && (!state.isOwner || executorDeviceId != state.thisDeviceId)) return
        _state.value = state.copy(creating = true, createError = null)
        viewModelScope.launch {
            if (executorDeviceId != null) {
                val proof = manager.ensureProofToken(executorDeviceId)
                if (proof is ApiResult.Failure) {
                    _state.value = _state.value.copy(creating = false, createError = proof.failure.message)
                    return@launch
                }
            }
            when (val result = manager.createPlan(body)) {
                is ApiResult.Success -> {
                    _state.value = _state.value.copy(
                        creating = false,
                        createdPlanId = (result.value["plan_id"] as? kotlinx.serialization.json.JsonPrimitive)?.content,
                        toast = "已创建重演计划",
                    )
                    refresh()
                }
                is ApiResult.Failure -> _state.value = _state.value.copy(
                    creating = false,
                    createError = recurrenceErrorFor(result.failure.code, result.failure.message).message ?: "创建计划失败",
                )
            }
        }
    }

    fun showToast(message: String?) {
        _state.value = _state.value.copy(toast = message)
    }

    /**
     * 丢弃某个计划的离线候选草稿。
     *
     * 只清掉本地草稿本体（`local_prefs`，不参与同步），保留「上次候选结果」摘要，
     * 用户仍然看得到曾经发生过 `candidate_conflict`；已提交的轮次在服务端，不受影响。
     * 草稿里有任务标题等正文，因此这里不做任何展示，也不写日志。
     */
    fun discardDraft(planId: String) {
        val record = _state.value.candidateFor(planId) ?: return
        if (!record.isDraft) return
        val target = workspaceId.ifBlank { _state.value.workspaceId }
        if (target.isBlank()) return
        viewModelScope.launch {
            candidateStore.save(target, record.copy(draft = null))
            showToast("已丢弃该计划的候选草稿")
        }
    }

    /** 计划行被点击后详情页会自己拉数据，这里只做入口。 */

    private fun applyLocal() {
        val projection = projectionHolder.projection.value
        val role = projection.members.firstOrNull { it.userId == projection.currentUserId }?.role.orEmpty()
        _state.value = _state.value.copy(
            // 与设置页同一判据：只有同步状态机认为已登录时才去请求计划。
            signedIn = syncEngine.state.value.status != SyncStatus.SIGNED_OUT,
            workspaceId = workspaceId,
            workspaceName = projection.workspaces.firstOrNull { it.id == workspaceId }?.name.orEmpty(),
            isOwner = role == ROLE_OWNER,
            canEdit = role == ROLE_OWNER || role == ROLE_EDITOR,
            taskLists = projection.taskLists.map { it.id to it.name },
            tasks = projection.tasks.map { it.id to it.title },
        )
    }

    /** 本机能力探测：低版本设备在领域层被判定为不可执行，界面据此隐藏设备操作。 */
    /** 订阅本机调度状态（local_prefs，不进 op_log）。 */
    private fun bindLocalSchedule() {
        if (scheduleBound) return
        scheduleBound = true
        viewModelScope.launch {
            scheduleState.observe().collect { schedule ->
                _state.value = _state.value.copy(localSchedule = schedule)
            }
        }
    }

    /**
     * 订阅离线候选结果（local_prefs，不进 op_log）。
     *
     * 界面只读这份状态：候选生成、冲突草稿都由同步层写入，UI 不直接碰数据库。
     * 候选按工作区隔离，切换工作区时先取消旧订阅再换 key。
     */
    private fun bindCandidateRecords() {
        val target = workspaceId
        if (target.isBlank()) return
        candidateJob?.cancel()
        candidateJob = viewModelScope.launch {
            candidateStore.observe(target).collect { records ->
                _state.value = _state.value.copy(candidateRecords = records)
            }
        }
    }

    /** 取本机设备 ID：列表页的判断要区分「本机是执行方」与「其它设备」两种情况。 */
    private fun loadDeviceId() {
        viewModelScope.launch {
            val id = withContext(Dispatchers.IO) {
                runCatching { dsh.ensureRegisteredDeviceId() }
                    .getOrNull()
            }.orEmpty()
            _state.value = _state.value.copy(thisDeviceId = id)
        }
    }

    private fun detectCapability() {
        viewModelScope.launch {
            val probe = withContext(Dispatchers.Default) { signer.ensureKey() }
            _state.value = _state.value.copy(
                capability = DeviceExecution.evaluate(Build.VERSION.SDK_INT, probe),
            )
        }
    }

    private suspend fun latestRunOrNull(planId: String): PlanRun? =
        when (val result = manager.loadRuns(workspaceId, planId, limit = 1)) {
            is com.todo.android.core.network.ApiResult.Success -> result.value.firstOrNull()
            // 最近一轮取不到不影响列表主体：计数和执行方仍然可用。
            is com.todo.android.core.network.ApiResult.Failure -> null
        }

    /**
     * 整个工作区待处理的手动请求（一条批量请求，而不是每个计划一次）。
     *
     * 取不到按「没有排队」处理：排队状态只是列表卡的附加信息，不该拖垮计划列表。
     * 空组不占位——没有待处理请求的计划不出现在表里。
     */
    private suspend fun workspaceRequestsOrEmpty(): Map<String, List<PlanRunRequest>> =
        when (val result = manager.loadWorkspaceRequests(workspaceId)) {
            is com.todo.android.core.network.ApiResult.Success -> result.value
            is com.todo.android.core.network.ApiResult.Failure -> emptyMap()
        }

    /**
     * 请求执行方运行一轮（协议 19.5）。
     *
     * 执行方是另一台设备时服务端只排队：提示「已排队」并记下 request_id，
     * 不触发同步 —— 此时服务端还没有生成任何任务。
     */
    fun requestExecutorRun(planId: String) {
        if (workspaceId.isBlank()) return
        viewModelScope.launch {
            when (val result = manager.requestRun(workspaceId, planId)) {
                is com.todo.android.core.network.ApiResult.Success -> {
                    when (val outcome = result.value) {
                        is ManualRunOutcome.Submitted ->
                            showToast("已请求执行一轮（由服务器执行）")

                        is ManualRunOutcome.Queued -> {
                            _state.value = _state.value.copy(
                                localRequestIds = _state.value.localRequestIds + outcome.requestId,
                            )
                            showToast(PlanRunRequestPolicy.QUEUED_MESSAGE)
                        }
                    }
                    refresh()
                }

                is com.todo.android.core.network.ApiResult.Failure ->
                    showToast(recurrenceErrorFor(result.failure.code, result.failure.message).message ?: "请求失败")
            }
        }
    }

    /** 取消一条还在等待的手动请求。 */
    fun cancelRunRequest(planId: String, requestId: String) {
        if (workspaceId.isBlank() || requestId.isBlank()) return
        viewModelScope.launch {
            when (val result = manager.cancelRequest(workspaceId, planId, requestId)) {
                is com.todo.android.core.network.ApiResult.Success -> {
                    _state.value = _state.value.copy(
                        localRequestIds = _state.value.localRequestIds - requestId,
                    )
                    showToast(if (result.value) "已取消排队请求" else "请求已被处理，无需取消")
                    refresh()
                }

                is com.todo.android.core.network.ApiResult.Failure ->
                    showToast(recurrenceErrorFor(result.failure.code, result.failure.message).message ?: "取消失败")
            }
        }
    }

    private companion object {
        const val ROLE_OWNER = "owner"
        const val ROLE_EDITOR = "editor"
    }
}
