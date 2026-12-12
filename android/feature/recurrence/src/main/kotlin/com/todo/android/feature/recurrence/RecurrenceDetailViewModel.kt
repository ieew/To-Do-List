package com.todo.android.feature.recurrence

import android.os.Build
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.todo.android.core.data.ProjectionHolder
import com.todo.android.core.data.schedule.LocalScheduleState
import com.todo.android.core.data.schedule.LocalScheduleStateStore
import com.todo.android.core.dsh.DshManager
import com.todo.android.core.domain.DeviceExecution
import com.todo.android.core.domain.DeviceExecutionBlocker
import com.todo.android.core.domain.DeviceExecutionCapability
import com.todo.android.core.domain.DeviceSchedulePolicy
import com.todo.android.core.domain.ExecutorKind
import com.todo.android.core.domain.LocalScheduleAvailability
import com.todo.android.core.domain.PlanAction
import com.todo.android.core.domain.PlanActionAvailability
import com.todo.android.core.domain.PlanActionPolicy
import com.todo.android.core.domain.PlanRun
import com.todo.android.core.domain.PlanStatus
import com.todo.android.core.domain.PlanRunRequest
import com.todo.android.core.domain.PlanRunRequestPolicy
import com.todo.android.core.domain.RecurrencePlan
import com.todo.android.core.domain.recurrenceErrorFor
import com.todo.android.core.network.ApiResult
import com.todo.android.core.sync.DeviceSigner
import com.todo.android.core.sync.ManualRunOutcome
import com.todo.android.core.sync.RecurrenceManager
import com.todo.android.core.sync.SyncEngine
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class RecurrenceDetailUiState(
    val loading: Boolean = true,
    val workspaceId: String = "",
    val plan: RecurrencePlan? = null,
    val runs: List<PlanRun> = emptyList(),
    val capability: DeviceExecutionCapability? = null,
    /** 本机已登记的设备 ID；为空表示还没拿到（或本机不是执行设备）。 */
    val thisDeviceId: String = "",
    val isOwner: Boolean = false,
    val canEdit: Boolean = false,
    val busy: Boolean = false,
    val error: String? = null,
    val toast: String? = null,
    /** 删除成功：界面据此返回上一页。 */
    val deleted: Boolean = false,
    /** 本机调度的最近状态：是否已跑过、上次检查时间与结果。 */
    val localSchedule: LocalScheduleState = LocalScheduleState(),
    /** 该计划待处理的手动请求（协议 19.5）；非执行方据此显示「已排队」。 */
    val requests: List<PlanRunRequest> = emptyList(),
    /** 本机本次会话发起、仍在等待的请求 ID：用于给出取消入口。 */
    val localRequestIds: Set<String> = emptySet(),
) {
    val deviceExecutionHint: String
        get() = capability?.reasonOrEmpty ?: "正在检查本机设备能力"

    /** 列表卡/详情页的排队摘要；没有待处理请求时为 null。 */
    val requestSummary: String?
        get() = PlanRunRequestPolicy.summaryLine(requests, localRequestIds)
}

/**
 * 计划详情：状态、执行方、额度、下次触发、最近轮次，以及全部管理操作。
 *
 * 所有写操作都走服务端专用命令（暂停/恢复、额度、手动运行、删除、交接、设备提交），
 * 不改本地 op_log；成功后重新拉一次计划与轮次，由服务端权威状态驱动界面。
 */
@HiltViewModel
class RecurrenceDetailViewModel @Inject constructor(
    private val manager: RecurrenceManager,
    private val projectionHolder: ProjectionHolder,
    private val signer: DeviceSigner,
    private val dsh: DshManager,
    private val syncEngine: SyncEngine,
    private val scheduleState: LocalScheduleStateStore,
) : ViewModel() {
    private val _state = MutableStateFlow(RecurrenceDetailUiState())
    val state: StateFlow<RecurrenceDetailUiState> = _state.asStateFlow()

    private var workspaceId: String = ""
    private var planId: String = ""
    private var capability: DeviceExecutionCapability? = null
    private var thisDeviceId: String = ""
    private var scheduleBound = false

    fun start(workspaceId: String, planId: String) {
        val workspace = workspaceId.ifBlank { projectionHolder.projection.value.activeWorkspaceId }
        if (this.planId == planId && this.workspaceId == workspace) {
            refresh()
            return
        }
        this.workspaceId = workspace
        this.planId = planId
        _state.value = _state.value.copy(workspaceId = workspace, loading = true, error = null)
        applyLocalRoles()
        detectCapability()
        loadDeviceId()
        bindLocalSchedule()
        refresh()
    }

    fun refresh() {
        if (workspaceId.isBlank() || planId.isBlank()) {
            _state.value = _state.value.copy(loading = false)
            return
        }
        viewModelScope.launch {
            _state.value = _state.value.copy(loading = true, error = null)
            val plan = findPlan()
            if (plan == null) {
                _state.value = _state.value.copy(
                    loading = false,
                    error = PLAN_MISSING_MESSAGE,
                )
                return@launch
            }
            val runs = when (val result = manager.loadRuns(workspaceId, planId)) {
                is ApiResult.Success -> result.value
                is ApiResult.Failure -> emptyList()
            }
            // 待处理请求取不到不影响主体：计划与轮次仍然可用。
            val requests = when (val result = manager.loadRequests(workspaceId, planId)) {
                is ApiResult.Success -> result.value
                is ApiResult.Failure -> emptyList()
            }
            _state.value = _state.value.copy(
                loading = false,
                plan = plan,
                runs = runs,
                requests = requests,
            )
        }
    }

    fun showToast(message: String?) {
        _state.value = _state.value.copy(toast = message)
    }

    /** 当前计划能否执行某个操作；结果直接驱动按钮的 enabled 与提示。 */
    /** 本机调度是否启用（与调度用例共用同一套领域判定）。 */
    fun localScheduleAvailability(): LocalScheduleAvailability {
        val plan = _state.value.plan ?: return LocalScheduleAvailability.Disabled("计划尚未加载")
        return DeviceSchedulePolicy.localAvailability(
            plan = plan,
            capability = capability
                ?: DeviceExecutionCapability.Unavailable(DeviceExecutionBlocker.PROBE_PENDING),
            thisDeviceId = _state.value.thisDeviceId,
        )
    }

    /**
     * 订阅本机调度状态。
     *
     * 状态来自 local_prefs（不进 op_log），只用于展示「上次检查时间/上次结果」；
     * 真正提交由同步层的调度用例负责，界面不直接触发。
     */
    private fun bindLocalSchedule() {
        if (scheduleBound) return
        scheduleBound = true
        viewModelScope.launch {
            scheduleState.observe().collect { schedule ->
                _state.value = _state.value.copy(localSchedule = schedule)
            }
        }
    }

    fun availability(action: PlanAction): PlanActionAvailability {
        val plan = _state.value.plan ?: return PlanActionAvailability.denied("计划尚未加载")
        return PlanActionPolicy.availability(
            plan = plan,
            action = action,
            capability = capability ?: DeviceExecutionCapability.Unavailable(DeviceExecutionBlocker.PROBE_PENDING),
            thisDeviceId = _state.value.thisDeviceId,
            isOwner = _state.value.isOwner,
            canEdit = _state.value.canEdit,
        )
    }

    fun pause() = mutate("已提交暂停请求") { manager.pause(workspaceId, planId) }

    fun resume() = mutate("已恢复计划") { manager.resume(workspaceId, planId) }

    fun confirmPause() {
        val state = _state.value
        val plan = state.plan ?: return
        if (state.canEdit && plan.status == PlanStatus.PAUSE_REQUESTED &&
            plan.executor.kind == ExecutorKind.DEVICE && plan.executor.id == state.thisDeviceId
        ) {
            mutate("已确认暂停") { manager.confirmPause(workspaceId, planId) }
        }
    }

    suspend fun previewSchedule(cron: String, timezone: String, untilAt: String?, countLimit: Int?) =
        manager.previewSchedule(workspaceId, cron, timezone, untilAt, countLimit)

    fun extendDeadline(untilAt: String) {
        val plan = _state.value.plan ?: return
        if (_state.value.canEdit) {
            mutate("已延长截止时间") { manager.extendDeadline(workspaceId, planId, plan.revision, untilAt) }
        }
    }

    /**
     * 手动运行一轮（协议 19.5）。
     *
     * 结果按执行方分流：服务器/本机直接生成（要同步拉投影），另一台设备则排队
     * （服务端什么都没生成，同步没有意义，只给「已排队」提示并记下 request_id）。
     */
    fun requestRun() {
        if (_state.value.busy) return
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = true)
            val result = manager.requestRun(workspaceId, planId)
            _state.value = _state.value.copy(busy = false)
            when (result) {
                is ApiResult.Success -> {
                    when (val outcome = result.value) {
                        is ManualRunOutcome.Submitted -> {
                            _state.value = _state.value.copy(toast = "已请求执行一轮")
                            // 服务端生成的任务要通过正常 pull 才进本地投影。
                            runCatching { syncEngine.runOnce() }
                                .onFailure { Log.w(TAG, "提交轮次后同步失败，等待自动同步兜底", it) }
                        }

                        is ManualRunOutcome.Queued -> {
                            _state.value = _state.value.copy(
                                toast = PlanRunRequestPolicy.QUEUED_MESSAGE,
                                localRequestIds = _state.value.localRequestIds + outcome.requestId,
                            )
                        }
                    }
                    refresh()
                }

                is ApiResult.Failure -> {
                    val message = recurrenceErrorFor(result.failure.code, result.failure.message).message
                    _state.value = _state.value.copy(toast = message ?: "操作失败")
                }
            }
        }
    }

    /** 取消一条还在等待的手动请求；只有发起者或 owner/editor 能取消。 */
    fun cancelRunRequest(requestId: String) {
        if (requestId.isBlank() || _state.value.busy) return
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = true)
            val result = manager.cancelRequest(workspaceId, planId, requestId)
            _state.value = _state.value.copy(busy = false)
            when (result) {
                is ApiResult.Success -> {
                    _state.value = _state.value.copy(
                        toast = if (result.value) "已取消排队请求" else "请求已被处理，无需取消",
                        localRequestIds = _state.value.localRequestIds - requestId,
                    )
                    refresh()
                }

                is ApiResult.Failure -> {
                    val message = recurrenceErrorFor(result.failure.code, result.failure.message).message
                    _state.value = _state.value.copy(toast = message ?: "取消失败")
                }
            }
        }
    }

    fun addQuota(extra: Int, resume: Boolean) {
        if (extra <= 0) {
            showToast("追加次数必须是正整数")
            return
        }
        mutate("已追加 $extra 次额度") { manager.addQuota(workspaceId, planId, extra, resume) }
    }

    fun deletePlan() = mutate("计划已删除", deletedAfterSuccess = true) {
        manager.deletePlan(workspaceId, planId)
    }

    /** 请求把执行方切到服务器；需要 owner 权限，确认后才真正切换。 */
    fun requestServerExecutor() = transfer(ExecutorKind.SERVER, null)

    /** 请求把执行方切到本机设备（要求本机具备设备执行能力）。 */
    fun requestThisDeviceExecutor() {
        val deviceId = _state.value.thisDeviceId
        if (deviceId.isBlank()) {
            showToast("尚未取得本机设备标识，请确认已登录并完成设备登记")
            return
        }
        val capabilityNow = capability
        if (capabilityNow == null || !capabilityNow.isAvailable) {
            showToast(capabilityNow?.reasonOrEmpty ?: "本机不能作为执行设备，只能管理计划或手动请求")
            return
        }
        transfer(ExecutorKind.DEVICE, deviceId)
    }

    fun confirmTransfer() = mutate("执行方已切换") {
        manager.setExecutor(workspaceId, planId, "confirm", ExecutorKind.SERVER, null)
    }

    fun abortTransfer() = mutate("已放弃交接") {
        manager.setExecutor(workspaceId, planId, "abort", ExecutorKind.SERVER, null)
    }

    /** 用本机设备提交一轮；本机必须正是计划当前的绑定执行方。 */
    fun submitFromDevice() {
        val deviceId = _state.value.thisDeviceId
        if (deviceId.isBlank()) {
            showToast("尚未取得本机设备标识，无法提交轮次")
            return
        }
        val plan = _state.value.plan
        if (plan == null) {
            // 本地展开候选需要计划来源（定义 / 模板 ID），拿不到就不要发一个没有候选的请求。
            showToast("计划尚未加载，无法生成候选并提交")
            return
        }
        mutate("已用本机提交一轮", syncAfterMutate = true) {
            manager.submitDeviceManualRun(workspaceId, plan, deviceId)
        }
    }

    private fun transfer(kind: ExecutorKind, id: String?) = mutate(
        if (kind == ExecutorKind.SERVER) "已请求切换到服务器执行，等待确认" else "已请求切换到本机执行，等待确认",
    ) { manager.setExecutor(workspaceId, planId, "request", kind, id) }

    /** 统一的写操作执行：成功后刷新，失败按错误码翻译成中文提示。 */
    private fun mutate(
        successMessage: String,
        deletedAfterSuccess: Boolean = false,
        syncAfterMutate: Boolean = false,
        block: suspend () -> ApiResult<*>,
    ) {
        if (_state.value.busy) return
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = true)
            val result = block()
            _state.value = _state.value.copy(busy = false)
            when (result) {
                is ApiResult.Success -> {
                    _state.value = _state.value.copy(toast = successMessage)
                    if (deletedAfterSuccess) {
                        _state.value = _state.value.copy(deleted = true)
                        return@launch
                    }
                    if (syncAfterMutate) {
                        // 服务端生成的任务要通过正常 pull 才进本地投影，否则用户会以为「点了没反应」。
                        runCatching { syncEngine.runOnce() }
                            .onFailure { Log.w(TAG, "提交轮次后同步失败，等待自动同步兜底", it) }
                    }
                    refresh()
                }

                is ApiResult.Failure -> {
                    val message = recurrenceErrorFor(result.failure.code, result.failure.message).message
                    _state.value = _state.value.copy(toast = message ?: "操作失败")
                }
            }
        }
    }

    private suspend fun findPlan(): RecurrencePlan? =
        when (val result = manager.loadPlans(workspaceId)) {
            is ApiResult.Success -> result.value.firstOrNull { it.planId == planId }
            is ApiResult.Failure -> null
        }

    private fun applyLocalRoles() {
        val projection = projectionHolder.projection.value
        val role = projection.members.firstOrNull { it.userId == projection.currentUserId }?.role.orEmpty()
        _state.value = _state.value.copy(
            isOwner = role == ROLE_OWNER,
            canEdit = role == ROLE_OWNER || role == ROLE_EDITOR,
        )
    }

    private fun detectCapability() {
        viewModelScope.launch {
            val probe = withContext(Dispatchers.Default) { signer.ensureKey() }
            val capability = DeviceExecution.evaluate(Build.VERSION.SDK_INT, probe)
            this@RecurrenceDetailViewModel.capability = capability
            _state.value = _state.value.copy(capability = capability)
        }
    }

    /**
     * 取本机设备标识：复用 dsh 的 App 设备登记，避免另造一台「幽灵设备」。
     * 未登录或登记失败时保持为空，设备相关操作会被判定为不可用。
     */
    private fun loadDeviceId() {
        viewModelScope.launch {
            val id = withContext(Dispatchers.IO) {
                runCatching { dsh.ensureRegisteredDeviceId() }
                    .onFailure { Log.w(TAG, "登记本机设备失败，设备操作将保持不可用", it) }
                    .getOrNull()
            }.orEmpty()
            this@RecurrenceDetailViewModel.thisDeviceId = id
            _state.value = _state.value.copy(thisDeviceId = id)
        }
    }

    private companion object {
        const val TAG = "RecurrenceDetail"
        const val ROLE_OWNER = "owner"
        const val ROLE_EDITOR = "editor"
        const val PLAN_MISSING_MESSAGE = "计划不存在或已被删除"
    }
}
