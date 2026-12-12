package com.todo.android.feature.tasks

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.todo.android.core.data.ProjectionHolder
import com.todo.android.core.data.repository.OpRepository
import com.todo.android.core.data.repository.TaskCommands
import com.todo.android.core.data.settings.AppSettings
import com.todo.android.core.data.settings.SettingsStore
import com.todo.android.core.designsystem.TimeText
import com.todo.android.core.designsystem.priorityLabel
import com.todo.android.core.domain.Fields
import com.todo.android.core.domain.TagItem
import com.todo.android.core.domain.TaskGroups
import com.todo.android.core.domain.TaskItem
import com.todo.android.core.domain.TaskScope
import com.todo.android.core.domain.TaskScopeType
import com.todo.android.core.domain.ScopeFilter
import com.todo.android.core.domain.TaskScoping
import com.todo.android.core.domain.WorkspaceProjection
import com.todo.android.core.sync.SyncEngine
import com.todo.android.core.sync.SyncState
import com.todo.android.core.sync.SyncStatus
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive

data class TasksUiState(
    val projection: WorkspaceProjection = WorkspaceProjection.EMPTY,
    val scope: TaskScope = TaskScope.Today,
    val selectedTag: TagItem? = null,
    val selectedCategory: TagItem? = null,
    val groups: TaskGroups = TaskGroups(emptyList(), emptyList(), emptyList()),
    val progressDone: Int = 0,
    val progressTotal: Int = 0,
    val search: String = "",
    val dayStarted: Boolean = true,
    /** 「全部」清单里已完成分组的可见条数：默认 5，点「加载更多」每次 +7。 */
    val doneLimit: Int = 5,
    val settings: AppSettings = AppSettings(),
    val sync: SyncState = SyncState(),
    val toast: String? = null,

    /** 非空时 Toast 显示「撤销」（删除后可恢复）。 */
    val undoTaskId: String? = null,
    val loading: Boolean = true,
    /** 下拉刷新中。 */
    val refreshing: Boolean = false,
    /** 是否在列表里显示被关闭的分支（默认不显示，关闭后它们退出活动视图与进度）。 */
    val showClosedBranches: Boolean = false,
    /** 当前视图里被关闭的任务数量，用于「显示已关闭分支」入口的提示。 */
    val closedCount: Int = 0,
) {
    val tagsById get() = projection.tags.associateBy { it.id }
    val userTags get() = projection.tags.filter { it.kind == "tag" }

    /** 可分配的业务分类（排除智能清单与兜底「全部」）。 */
    val categories get() = projection.categories

    /** 平铺筛选行：今天、全部，然后是全部分类。顺序与左右滑动一致。 */
    val scopeOptions: List<ScopeOption>
        get() = buildList {
            add(ScopeOption(TaskScopeType.TODAY, label = "今天"))
            add(ScopeOption(TaskScopeType.ALL, label = "全部"))
            categories.forEach { add(ScopeOption(TaskScopeType.LIST, listId = it.id, label = it.name)) }
        }
    val tagRole get() = projection.members.firstOrNull { it.userId == projection.currentUserId }?.role

    /** 当前生效的跨页筛选：分类或标签二选一，供日历与统计页跟随。 */
    val activeFilter: ScopeFilter? get() = when (scope.type) {
        TaskScopeType.LIST -> scope.listId?.let {
            ScopeFilter(projection.activeWorkspaceId, TaskScopeType.LIST, it)
        }
        TaskScopeType.TAG -> scope.tagId?.let {
            ScopeFilter(projection.activeWorkspaceId, TaskScopeType.TAG, it)
        }
        else -> null
    }

    val percent: Int
        get() = if (progressTotal == 0) 0 else (progressDone * 100 / progressTotal)
}

@HiltViewModel
class TasksViewModel @Inject constructor(
    private val projectionHolder: ProjectionHolder,
    private val repository: OpRepository,
    private val commands: TaskCommands,
    private val settingsStore: SettingsStore,
    private val syncEngine: SyncEngine,
) : ViewModel() {
    private data class Local(
        val scope: TaskScope = TaskScope.Today,
        /** 选中分类/标签所属工作区；切工作区后旧筛选必须失效。 */
        val filterWorkspaceId: String? = null,
        val search: String = "",
        val doneLimit: Int = 5,
        val toast: String? = null,
        val undoTaskId: String? = null,
        val loading: Boolean = true,
        val refreshing: Boolean = false,
        val showClosedBranches: Boolean = false,
    )

    private val local = MutableStateFlow(Local())
    private val nowMs = MutableStateFlow(TimeText.now())

    /**
     * 「界面需要重读一次」的信号（§4.3/4.5）。
     *
     * 不承载业务数据，只参与 combine：值变一次，state 就重新组合一次。
     * 它存在的原因是 Compose 侧从后台恢复时，若状态值与缓存画面碰巧一致，
     * 就不会重组——而「锁屏一晚上、期间数据全变了」正是这种情形。
     */
    private val uiTick = MutableStateFlow(0L)

    /** 上次由 resume 对账确认过的 revision；与投影对不上就说明收集没跟上。 */
    private var uiRenderedRevision = 0L
    private var uiMismatchCount = 0

    val state: StateFlow<TasksUiState> = combine(
        // 直接订阅仓库投影（Room Flow），不经 ProjectionHolder 的中间 StateFlow，
        // 避免写操作后列表停在旧快照上。
        repository.observeProjection().onEach { projection ->
            // 隐藏/删除时清掉底层选择，重新显示也不会跳回旧筛选。
            local.update { current ->
                if (
                    current.scope.type in setOf(TaskScopeType.TAG, TaskScopeType.LIST) &&
                    activeFilterItem(projection, current) == null
                ) {
                    current.copy(scope = TaskScope.Today, filterWorkspaceId = null, doneLimit = 5)
                } else current
            }
        },
        local,
        settingsStore.observe(),
        syncEngine.state,
        uiTick,
    ) { projection, localState, settings, sync, _ ->
        val now = nowMs.value
        val filterItem = activeFilterItem(projection, localState)
        val selectedTag = filterItem?.takeIf { it.kind == "tag" }
        val selectedCategory = filterItem?.takeIf { it.kind == "category" }
        val scope = if (localState.search.isNotBlank()) {
            TaskScope(TaskScopeType.SEARCH, query = localState.search)
        } else {
            val wanted = localState.scope
            val valid = when (wanted.type) {
                TaskScopeType.TAG, TaskScopeType.LIST -> filterItem != null
                else -> true
            }
            if (valid) wanted else TaskScope.Today
        }
        // 关闭的分支退出活动列表、进度统计与提醒：默认只看有效启用的任务；
        // 「显示已关闭分支」是只读的查看入口，仍可进入详情。
        val allTasks = projection.tasks
        val closedTasks = allTasks.filterNot { it.effectiveEnabled }
        val tasks = if (localState.showClosedBranches) allTasks else allTasks.filter { it.effectiveEnabled }
        val viewTasks = TaskScoping.viewTasks(tasks, scope, now)
        val progressTasks = if (scope.type == TaskScopeType.TAG || scope.type == TaskScopeType.LIST) {
            viewTasks
        } else {
            tasks
        }
        // 时区偏移在调用点显式取一次，避免领域函数隐式读设备环境。
        val offsetMs = TaskScoping.localOffsetMs(now)
        val (progressDone, progressTotal) = TaskScoping.todayProgress(progressTasks, now, offsetMs)
        TasksUiState(
            projection = projection,
            scope = scope,
            selectedTag = selectedTag,
            selectedCategory = selectedCategory,
            groups = TaskScoping.group(viewTasks, now, scope.type, offsetMs),
            progressDone = progressDone,
            progressTotal = progressTotal,
            search = localState.search,
            dayStarted = true,
            doneLimit = localState.doneLimit,
            settings = settings,
            sync = sync,
            toast = localState.toast,
            undoTaskId = localState.undoTaskId,
            // 投影已就绪就不再显示骨架屏；不要再依赖额外订阅去翻转 loading。
            loading = false,
            refreshing = localState.refreshing,
            showClosedBranches = localState.showClosedBranches,
            closedCount = closedTasks.size,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, TasksUiState())

    /**
     * 从后台回到前台时对一次账（§4.3）。
     *
     * 正常情况下 [uiTick] 早就把界面推到了最新，这里什么都不做；
     * 若发现投影 revision 比「上次确认过的」还新，说明信号漏了，记一次计数——
     * 这个数应当恒为 0，非 0 就是需要回头查的线索。
     */

    fun reconcileUi() {
        val current = state.value.projection.revision
        if (current != uiRenderedRevision) {
            if (uiRenderedRevision != 0L) {
                uiMismatchCount += 1
                android.util.Log.w(
                    "ui-consistency",
                    "resume 时发现投影已更新但界面没跟上：rev=$current（累计 $uiMismatchCount 次）",
                )
            }
            uiRenderedRevision = current
        }
        // 无论有没有差异都推进一次：确保恢复时 Compose 一定读到最新状态
        uiTick.value += 1
    }

    /** 诊断用：非 0 说明常驻收集没起效（§4.3 的兜底信号）。 */
    fun uiMismatchCount(): Int = uiMismatchCount

    init {
        // 数据变化信号只负责「快」：收到就重读一次投影。
        // 正确性由常驻收集 + resume 对账保证，这里丢了也不影响最终一致性。
        viewModelScope.launch {
            repository.dataChanges.collect { uiTick.value += 1 }
        }
        // 定时推进当前时间，让「即将到来」的任务到点自动出现在「今天」。
        viewModelScope.launch {
            while (true) {
                delay(30_000)
                nowMs.value = TimeText.now()
            }
        }
    }

    fun refreshClock() {
        nowMs.value = TimeText.now()
    }

    /** 下拉刷新：立刻跑一轮 push + pull，结果用 Toast 反馈。 */
    fun refresh() {
        if (local.value.refreshing) return
        viewModelScope.launch {
            local.value = local.value.copy(refreshing = true)
            val result = syncEngine.runOnce()
            local.value = local.value.copy(
                refreshing = false,
                toast = when (result.status) {
                    SyncStatus.SYNCED -> "已同步"
                    // 文案只在「重新登录后确实会自动推送」成立时才这么写（A19 修好后成立）。
                    SyncStatus.SIGNED_OUT -> "未登录：修改已保存在本地，登录后自动推送"
                    SyncStatus.AUTH_REQUIRED ->
                        "登录已过期：${result.pendingCount} 条修改待推送，重新登录后自动推送"
                    else -> result.lastError ?: "网络不稳定，稍后重试"
                },
            )
            refreshClock()
        }
    }

    fun selectScope(all: Boolean) {
        local.value = local.value.copy(
            scope = if (all) TaskScope.All else TaskScope.Today,
            search = "",
            doneLimit = 5,
        )
    }

    fun selectList(listId: String) {
        local.value = local.value.copy(
            scope = TaskScope(TaskScopeType.LIST, listId = listId),
            filterWorkspaceId = projectionHolder.projection.value.activeWorkspaceId,
            search = "",
            doneLimit = 5,
        )
    }

    /**
     * 当前选中的分类或标签；工作区不匹配、已删除、或标签被隐藏时返回 null。
     * 分类按清单存在性判断，标签还要看 `show_in_sidebar`。
     */
    private fun activeFilterItem(projection: WorkspaceProjection, current: Local): TagItem? =
        when (current.scope.type) {
            TaskScopeType.LIST -> current.scope.listId
                ?.takeIf { current.filterWorkspaceId == projection.activeWorkspaceId }
                ?.let { projection.tagById(it) }
                ?.takeIf { it.kind == "category" }
            TaskScopeType.TAG -> current.scope.tagId
                ?.takeIf { current.filterWorkspaceId == projection.activeWorkspaceId }
                ?.let { projection.tagById(it) }
                ?.takeIf { it.kind == "tag" && it.showInSidebar == true }
            else -> null
        }

    /** 兼容旧调用点：只返回标签筛选。 */
    private fun selectedTag(projection: WorkspaceProjection, current: Local): TagItem? =
        activeFilterItem(projection, current)?.takeIf { it.kind == "tag" }

    fun selectTag(workspaceId: String, tagId: String) {
        local.value = local.value.copy(
            scope = TaskScope(TaskScopeType.TAG, tagId = tagId),
            filterWorkspaceId = workspaceId,
            search = "",
            doneLimit = 5,
        )
    }

    /**
     * 筛选行的可选范围：今天、全部，然后是全部分类。
     * 顺序即左右滑动切换的顺序，保证手势与视觉顺序一致。
     */
    fun scopeOptions(projection: WorkspaceProjection = projectionHolder.projection.value): List<ScopeOption> =
        buildList {
            add(ScopeOption(TaskScopeType.TODAY, label = "今天"))
            add(ScopeOption(TaskScopeType.ALL, label = "全部"))
            projection.categories.forEach { add(ScopeOption(TaskScopeType.LIST, listId = it.id, label = it.name)) }
        }

    /** 点选平铺范围：今天 / 全部 / 某个分类。 */
    fun selectScopeOption(option: ScopeOption) {
        applyScopeOption(option, projectionHolder.projection.value)
    }

    private fun applyScopeOption(option: ScopeOption, projection: WorkspaceProjection) {
        local.value = when (option.scopeType) {
            TaskScopeType.LIST -> local.value.copy(
                scope = TaskScope(TaskScopeType.LIST, listId = option.listId),
                filterWorkspaceId = projection.activeWorkspaceId,
                search = "",
                doneLimit = 5,
            )
            TaskScopeType.ALL -> local.value.copy(scope = TaskScope.All, search = "", doneLimit = 5)
            else -> local.value.copy(scope = TaskScope.Today, search = "", doneLimit = 5)
        }
    }

    // ---------- 分类写操作：直接透传命令层，由弹层 await ----------

    suspend fun createCategory(workspaceId: String, name: String) {
        commands.createList(workspaceId, name)
    }

    suspend fun renameCategory(workspaceId: String, listId: String, name: String) {
        commands.renameList(listId, workspaceId, name)
    }

    suspend fun setCategoryColor(workspaceId: String, listId: String, color: String) {
        commands.setListColor(listId, workspaceId, color)
    }

    /** 删除分类：任务转入兜底「全部」，返回转入的任务数。 */
    suspend fun deleteCategory(workspaceId: String, listId: String): Int =
        commands.deleteList(listId, workspaceId)

    /** 「全部」清单里展开更多已完成任务（每次追加 7 条）。 */
    fun loadMoreDone() {
        local.value = local.value.copy(doneLimit = local.value.doneLimit + 7)
    }

    /**
     * 切换「显示已关闭分支」。
     *
     * 关闭只影响列表可见性，不改任何数据：被关闭的节点仍可通过这个入口进入详情，
     * 恢复开关也走详情里的分支开关。
     */
    fun toggleClosedBranches() {
        local.value = local.value.copy(showClosedBranches = !local.value.showClosedBranches)
    }

    fun onSearchChange(query: String) {
        local.value = local.value.copy(search = query)
    }

    fun clearSearch() {
        local.value = local.value.copy(search = "")
    }

    fun showToast(message: String?) {
        local.value = local.value.copy(toast = message, undoTaskId = null)
    }

    suspend fun createTag(workspaceId: String, name: String) { commands.createTag(workspaceId, name) }

    suspend fun renameTag(workspaceId: String, tagId: String, name: String) =
        commands.renameTag(tagId, workspaceId, name)

    suspend fun setTagSidebarVisible(workspaceId: String, tagId: String, visible: Boolean) =
        commands.setTagSidebarVisible(tagId, workspaceId, visible)

    suspend fun setTagColors(workspaceId: String, tagId: String, bg: String, fg: String) =
        commands.setTagColors(tagId, workspaceId, bg, fg)

    suspend fun deleteTag(workspaceId: String, tagId: String) = commands.deleteTag(tagId, workspaceId)

    fun quickCreate(title: String): Boolean {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) return false
        val projection = projectionHolder.projection.value
        val workspaceId = projection.activeWorkspaceId
        if (workspaceId.isEmpty()) {
            showToast("请先创建或登录工作区")
            return false
        }
        val listId = projection.taskListId() ?: run {
            showToast("请先创建清单")
            return false
        }
        val now = TimeText.now()
        val dueIso = TimeText.isoAfterDays(7, now)
        val tagIds = if (local.value.search.isBlank()) listOfNotNull(selectedTag(projection, local.value)?.id) else emptyList()
        viewModelScope.launch {
            try {
                commands.createTask(
                    workspaceId = workspaceId,
                    listId = listId,
                    title = trimmed,
                    startAtIso = TimeText.isoNow(now),
                    dueAtIso = dueIso,
                    tagIds = tagIds,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showToast(e.message ?: "任务创建失败")
                return@launch
            }
            val dueLabel = TimeText.dueLabel(dueIso, now)
            showToast("已创建「$trimmed」· 截止 $dueLabel（自动 +7 天）")
            refreshClock()
        }
        return true
    }

    fun toggleTask(task: TaskItem, done: Boolean) {
        viewModelScope.launch {
            commands.setDone(task.id, projectionHolder.projection.value.activeWorkspaceId, done)
            refreshClock()
        }
    }

    fun setPriority(task: TaskItem, priority: String) {
        viewModelScope.launch {
            commands.updateField(
                task.id,
                projectionHolder.projection.value.activeWorkspaceId,
                Fields.PRIORITY,
                JsonPrimitive(priority),
            )
            showToast("「${task.title}」优先级改为 ${priorityLabel(priority)}")
        }
    }

    fun toggleTag(taskId: String, tagId: String, assigned: Boolean) {
        val projection = state.value.projection
        val workspaceId = projection.activeWorkspaceId
        if (projection.tagById(tagId)?.kind != "tag" || projection.tasks.none { it.id == taskId }) return
        viewModelScope.launch {
            if (assigned) {
                commands.removeTag(taskId, workspaceId, tagId)
            } else {
                commands.addTag(taskId, workspaceId, tagId)
            }
        }
    }

    /** 删除 = 写 `__deleted` 墓石；3 秒内可撤销。 */
    fun deleteTask(task: TaskItem) {
        viewModelScope.launch {
            commands.updateField(
                task.id,
                projectionHolder.projection.value.activeWorkspaceId,
                Fields.DELETED,
                JsonPrimitive(true),
            )
            local.value = local.value.copy(toast = "已删除「${task.title}」", undoTaskId = task.id)
        }
    }

    fun restoreTask(taskId: String) {
        viewModelScope.launch {
            commands.updateField(
                taskId,
                projectionHolder.projection.value.activeWorkspaceId,
                Fields.DELETED,
                JsonPrimitive(false),
            )
            local.value = local.value.copy(toast = "已恢复该任务", undoTaskId = null)
        }
    }

    fun switchWorkspace(workspaceId: String) {
        viewModelScope.launch {
            repository.setActiveWorkspaceId(workspaceId)
            resetWorkspaceScopedState()
            showToast("已切换到「${projectionHolder.projection.value.workspaces.firstOrNull { it.id == workspaceId }?.name ?: ""}」")
        }
    }

    fun createWorkspace(name: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed.length > 24) return false
        viewModelScope.launch {
            commands.createWorkspace(trimmed, repository.currentUserId())
            resetWorkspaceScopedState()
            showToast("已创建并切换到「$trimmed」（含 4 清单 2 标签）")
        }
        return true
    }

    fun renameWorkspace(workspaceId: String, name: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed.length > 24) return false
        viewModelScope.launch {
            commands.renameWorkspace(workspaceId, trimmed)
            showToast("已重命名工作区")
        }
        return true
    }

    fun deleteWorkspace(workspaceId: String): Boolean {
        val workspaces = projectionHolder.projection.value.workspaces
        if (workspaces.size <= 1) {
            showToast("至少需要保留一个工作区")
            return false
        }
        viewModelScope.launch {
            commands.deleteWorkspace(workspaceId)
            val next = workspaces.firstOrNull { it.id != workspaceId }
            next?.let { repository.setActiveWorkspaceId(it.id) }
            resetWorkspaceScopedState()
            showToast("已删除工作区")
        }
        return true
    }

    /** 切换/删除工作区后必须重置筛选与页面状态。 */
    private fun resetWorkspaceScopedState() {
        local.value = local.value.copy(scope = TaskScope.Today, filterWorkspaceId = null, search = "", doneLimit = 5)
    }
}
