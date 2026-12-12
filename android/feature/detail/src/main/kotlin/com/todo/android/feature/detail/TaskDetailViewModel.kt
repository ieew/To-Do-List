package com.todo.android.feature.detail

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.todo.android.core.data.ProjectionHolder
import com.todo.android.core.data.repository.OpRepository
import com.todo.android.core.data.repository.TaskCommands
import com.todo.android.core.data.settings.TaskViewModes
import com.todo.android.core.data.settings.TaskViewPreferences
import com.todo.android.core.designsystem.TimeText
import com.todo.android.core.domain.BranchMove
import com.todo.android.core.domain.BranchOrdering
import com.todo.android.core.domain.DomainError
import com.todo.android.core.domain.SubtaskItem
import com.todo.android.core.domain.TagItem
import com.todo.android.core.domain.TaskItem
import com.todo.android.core.domain.TaskParentPicker
import com.todo.android.core.domain.TodoList
import com.todo.android.core.domain.WorkspaceProjection
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

data class TaskDetailUiState(
    val isNew: Boolean = true,
    val taskId: String? = null,
    val title: String = "",
    val notes: String = "",
    val priority: String = "mid",
    val startAt: String? = null,
    val dueAt: String? = null,
    val remindAt: String? = null,
    val listId: String? = null,
    val categoryIds: List<String> = emptyList(),
    val tagIds: List<String> = emptyList(),
    val subtasks: List<SubtaskItem> = emptyList(),
    val lists: List<TodoList> = emptyList(),
    val tags: List<TagItem> = emptyList(),
    val projection: WorkspaceProjection = WorkspaceProjection.EMPTY,
    val toast: String? = null,
    /** 父任务（直属上级）；null 表示顶层任务。 */
    val parentTaskId: String? = null,
    val parentTitle: String? = null,
    /** 从根到父任务的祖先路径，用来显示「设备维护 → 准备工作」。 */
    val parentPath: List<TaskItem> = emptyList(),
    /** 节点自身的启停开关。 */
    val branchEnabled: Boolean = true,
    /** 自身与祖先合成后的有效启用状态。 */
    val effectiveEnabled: Boolean = true,
    /** 任务级默认视图（共享字段，可能为 null）。 */
    val branchViewDefault: String? = null,
    /** 本次实际使用的视图：上次使用 > 任务默认 > 全局默认。 */
    val viewMode: String = TaskViewModes.LIST,
    /** 直接子项进度（只统计启用的直接子项）。 */
    val progressDone: Int = 0,
    val progressTotal: Int = 0,
    /** 子任务树的可绘制行（含清单步骤与完整子任务）。 */
    val childRows: List<TaskTreeRow> = emptyList(),
    /** 可作为父任务的任务：同工作区，排除自己与后代。 */
    val parentCandidates: List<TaskItem> = emptyList(),
    /** 新建模式下已选择的「所属任务」；null 表示创建顶层任务。 */
    val newParentTaskId: String? = null,
    val newParentTitle: String? = null,
    /** 新建模式可选的父任务：排除关闭分支与已删除，按标题排序。 */
    val newParentCandidates: List<TaskItem> = emptyList(),
) {
    val listName: String? get() = lists.firstOrNull { it.id == listId }?.name
    val categories: List<TagItem> get() = tags.filter { it.kind == "category" }
    val userTags: List<TagItem> get() = tags.filter { it.kind != "category" }
    val selectedCategories: List<TagItem> get() = categories.filter { categoryIds.contains(it.id) }
    val selectedTags: List<TagItem> get() = userTags.filter { tagIds.contains(it.id) }
    val subtaskDone: Int get() = subtasks.count { it.done }

    /** 是否还有任何下级（完整子任务或清单步骤）。 */
    val hasChildren: Boolean get() = childRows.isNotEmpty()

    /** 无启用子项时的空态：分母为 0 说明没有可统计的直接子项。 */
    val hasEnabledChildren: Boolean get() = progressTotal > 0
}

@HiltViewModel
class TaskDetailViewModel @Inject constructor(
    private val projectionHolder: ProjectionHolder,
    private val repository: OpRepository,
    private val commands: TaskCommands,
    private val viewPreferences: TaskViewPreferences,
) : ViewModel() {
    private data class Local(
        val isNew: Boolean = true,
        val taskId: String? = null,
        val title: String = "",
        val notes: String = "",
        val priority: String = "mid",
        val startAt: String? = null,
        val dueAt: String? = null,
        val remindAt: String? = null,
        val listId: String? = null,
        val categoryIds: List<String> = emptyList(),
        val tagIds: List<String> = emptyList(),
        val toast: String? = null,
        val closed: Boolean = false,
        val bound: Boolean = false,
        /** 本机读到的「上次在这个任务用过的视图」。 */
        val lastUsedView: String? = null,
        /** 个人全局默认视图。 */
        val globalDefaultView: String? = null,
        /** 本次会话内的临时切换（还没写进偏好前先让界面立刻跟手）。 */
        val viewOverride: String? = null,
        /** 已折叠的分支 ID；折叠只影响显示，不改任何数据。 */
        val collapsed: Set<String> = emptySet(),
        /** 新建模式：选中后新任务会挂到这个父任务下面。 */
        val newParentTaskId: String? = null,
    )

    private val local = MutableStateFlow(Local())
    private var original: TaskItem? = null
    private var requestedTaskId: String? = null
    private var waitingForProjection = false

    /**
     * 关闭请求是一次性事件，不能放在 UiState 里：
     * 这个 ViewModel 的作用域是 Activity，一但 `closed=true` 残留下来，
     * 下次进详情页会在首帧就把页面弹回列表（表现为「点进来立刻闪回」）。
     * SharedFlow(replay=0) 在没有订阅者时丢弃事件，天然不会残留。
     */
    private val _closeRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val closeRequests: SharedFlow<Unit> = _closeRequests.asSharedFlow()

    init {
        // 投影是异步算出来的：冷启动直接点任务时它可能还是空快照，
        // 这里等它到位后补一次绑定，避免误判「任务不存在」。
        viewModelScope.launch {
            projectionHolder.projection.collect { projection ->
                if (waitingForProjection && projection.tasks.isNotEmpty()) applyBind(requestedTaskId)
            }
        }
    }

    val state: StateFlow<TaskDetailUiState> = combine(
        projectionHolder.projection,
        local,
    ) { projection, localState ->
        val task = localState.taskId?.let { id -> projection.tasks.firstOrNull { it.id == id } }
        TaskDetailUiState(
            isNew = localState.isNew,
            taskId = localState.taskId,
            title = localState.title,
            notes = localState.notes,
            priority = localState.priority,
            startAt = localState.startAt,
            dueAt = localState.dueAt,
            remindAt = localState.remindAt,
            listId = localState.listId,
            categoryIds = localState.categoryIds,
            tagIds = localState.tagIds,
            subtasks = task?.subtasks.orEmpty(),
            lists = projection.taskLists,
            tags = projection.tags,
            projection = projection,
            toast = localState.toast,
            parentTaskId = task?.parentId,
            parentTitle = task?.parentId?.let { id -> projection.tasks.firstOrNull { it.id == id }?.title },
            parentPath = task?.let { TaskTreeLayout.ancestorPath(it, projection.tasks) }.orEmpty(),
            branchEnabled = task?.branchEnabled ?: true,
            effectiveEnabled = task?.effectiveEnabled ?: true,
            branchViewDefault = task?.branchViewDefault,
            viewMode = TaskViewModes.normalize(localState.viewOverride)
                ?: TaskViewModes.normalize(localState.lastUsedView)
                ?: TaskViewModes.normalize(task?.branchViewDefault)
                ?: TaskViewModes.normalize(localState.globalDefaultView)
                ?: TaskViewModes.LIST,
            progressDone = task?.progressDone ?: 0,
            progressTotal = task?.progressTotal ?: 0,
            childRows = task?.let { TaskTreeLayout.rows(it, projection.tasks, localState.collapsed) }.orEmpty(),
            parentCandidates = TaskTreeLayout.parentCandidates(projection.tasks, task?.id),
            newParentTaskId = localState.newParentTaskId,
            newParentTitle = localState.newParentTaskId
                ?.let { id -> projection.tasks.firstOrNull { it.id == id }?.title },
            // 新建流程才需要候选；编辑已有任务用的是 parentCandidates（排除自己与后代）。
            newParentCandidates = if (localState.isNew) {
                TaskParentPicker.candidates(projection.tasks)
            } else {
                emptyList()
            },
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TaskDetailUiState())

    /** 进入页面时绑定：taskId 为 null 表示新建模式。 */
    fun bind(taskId: String?, initialTagId: String? = null) {
        val current = local.value
        // 同一个任务重复 bind（重组/配置变更）时保留用户正在编辑的内容；
        // 但上一轮已经 close()（保存/删除后返回）时必须重新绑定并把 closed 清掉，
        // 否则这个 Activity 作用域的 ViewModel 会带着 closed=true 再次进入页面，
        // 表现为「点进详情立刻闪回列表」。
        if (current.bound && current.taskId == taskId && !current.closed) return
        requestedTaskId = taskId
        applyBind(taskId, initialTagId)
    }

    private fun applyBind(taskId: String?, initialTagId: String? = null) {
        val projection = projectionHolder.projection.value
        val now = TimeText.now()
        if (taskId == null) {
            waitingForProjection = false
            val listId = projection.taskListId()
            local.value = Local(
                isNew = true,
                taskId = null,
                title = "",
                notes = "",
                priority = "mid",
                startAt = TimeText.isoNow(now),
                dueAt = TimeText.isoAfterDays(7, now),
                remindAt = null,
                listId = listId,
                categoryIds = listOfNotNull(listId),
                tagIds = listOfNotNull(initialTagId?.takeIf { projection.tagById(it)?.kind == "tag" }),
                bound = true,
            )
            return
        }
        val task = projection.tasks.firstOrNull { it.id == taskId }
        if (task == null) {
            if (projection.tasks.isEmpty()) {
                // 冷启动时投影可能还没算完，先不判定「任务不存在」，
                // 等 projection 到位后由 init 里的订阅重试。
                waitingForProjection = true
                local.value = local.value.copy(
                    isNew = false,
                    taskId = taskId,
                    bound = false,
                    closed = false,
                )
                return
            }
            waitingForProjection = false
            local.value = local.value.copy(bound = true, toast = "任务不存在", closed = true)
            return
        }
        waitingForProjection = false
        original = task
        local.value = Local(
            isNew = false,
            taskId = task.id,
            title = task.title,
            notes = task.notes,
            priority = task.priority,
            // 开始时间是必填：老数据没有就直接用创建时间，
            // 否则这个任务在日历上无处安放（区间起点算不出来）。
            startAt = task.startAt ?: task.createdAt,
            dueAt = task.dueAt,
            remindAt = task.remindAt,
            listId = task.listId,
            categoryIds = task.categoryIds.ifEmpty { listOf(task.listId) },
            tagIds = task.tagIds,
            bound = true,
        )
        // 视图偏好只存本机：异步读，读完再让界面从默认视图切到「上次使用的那一种」。
        viewModelScope.launch {
            val accountKey = projection.currentUserId
            val workspaceId = projection.activeWorkspaceId
            val lastUsed = viewPreferences.lastUsed(accountKey, workspaceId, task.id)
            val globalDefault = viewPreferences.globalDefault(accountKey)
            local.value = local.value.copy(lastUsedView = lastUsed, globalDefaultView = globalDefault)
        }
    }

    fun onTitleChange(value: String) {
        local.value = local.value.copy(title = value)
    }

    fun onNotesChange(value: String) {
        local.value = local.value.copy(notes = value)
    }

    fun setPriority(priority: String) {
        local.value = local.value.copy(priority = priority)
    }

    fun setStart(iso: String?) {
        val current = local.value
        // 提醒仍等于旧开始时间，说明用户没单独改过提醒：跟着平移，保持「提醒默认 = 开始时间」。
        val followRemind = current.remindAt != null && current.remindAt == current.startAt
        local.value = current.copy(
            startAt = iso,
            remindAt = if (followRemind) iso else current.remindAt,
        )
    }

    fun setDue(iso: String?) {
        local.value = local.value.copy(dueAt = iso)
    }

    fun setRemind(iso: String?) {
        local.value = local.value.copy(remindAt = iso)
    }

    /**
     * 提醒是可选字段：勾选后默认取开始时间（没有开始时间取当前时刻），取消勾选清空。
     * 未勾选时任务不写 remind_at，也就不会触发提醒。
     */
    fun toggleRemind(enabled: Boolean) {
        val state = local.value
        local.value = state.copy(
            remindAt = if (enabled) state.remindAt ?: state.startAt ?: TimeText.isoNow() else null,
        )
    }

    fun setList(listId: String) {
        local.value = local.value.copy(listId = listId)
    }

    fun toggleTag(tagId: String) {
        val tags = local.value.tagIds.toMutableList()
        if (!tags.remove(tagId)) tags.add(tagId)
        local.value = local.value.copy(tagIds = tags)
    }

    fun toggleCategory(categoryId: String) {
        val current = local.value.categoryIds.toMutableList()
        if (!current.remove(categoryId)) {
            current.add(categoryId)
        } else if (current.isEmpty()) {
            showToast("任务至少需要一个分类")
            return
        }
        // 主分类（list_id）跟随第一个分类，保证旧客户端与服务端归属判断可用。
        local.value = local.value.copy(categoryIds = current, listId = current.first())
    }

    fun addSubtask(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val state = local.value
        val workspaceId = projectionHolder.projection.value.activeWorkspaceId
        if (state.isNew || state.taskId == null) {
            showToast("请先创建任务再添加子任务")
            return
        }
        viewModelScope.launch {
            commands.addSubtask(state.taskId, workspaceId, trimmed, state.subtasksOrder())
        }
    }

    fun toggleSubtask(subtask: SubtaskItem, done: Boolean) {
        val state = local.value
        val taskId = state.taskId ?: return
        viewModelScope.launch {
            commands.setSubtaskDone(taskId, projectionHolder.projection.value.activeWorkspaceId, subtask.id, done)
        }
    }

    /** 子任务树里的步骤勾选：步骤挂在 [ownerTaskId] 上（可能是更深的子任务）。 */
    fun toggleTreeStep(ownerTaskId: String, subtask: SubtaskItem, done: Boolean) {
        viewModelScope.launch {
            commands.setSubtaskDone(ownerTaskId, projectionHolder.projection.value.activeWorkspaceId, subtask.id, done)
        }
    }

    /** 子任务树里的完整子任务勾选：与列表页右滑完成走同一条 op。 */
    fun toggleTreeTask(taskId: String, done: Boolean) {
        viewModelScope.launch {
            commands.setDone(taskId, projectionHolder.projection.value.activeWorkspaceId, done)
        }
    }

    fun deleteSubtask(subtask: SubtaskItem) {
        val state = local.value
        val taskId = state.taskId ?: return
        viewModelScope.launch {
            commands.deleteSubtask(taskId, projectionHolder.projection.value.activeWorkspaceId, subtask.id)
        }
    }

    // -----------------------------------------------------------------
    // 子任务树：视图切换、启停、归属、提升步骤、删除分支
    // -----------------------------------------------------------------

    /**
     * 临时切换视图：只更新个人偏好（上次使用），不改任务默认视图。
     */
    fun setViewMode(mode: String) {
        val clean = TaskViewModes.normalize(mode) ?: return
        local.value = local.value.copy(viewOverride = clean)
        val state = local.value
        val taskId = state.taskId ?: return
        val projection = projectionHolder.projection.value
        viewModelScope.launch {
            viewPreferences.recordLastUsed(projection.currentUserId, projection.activeWorkspaceId, taskId, clean)
            local.value = local.value.copy(lastUsedView = clean)
        }
    }

    /** 设置/清除任务级默认视图（写共享字段 `branch_view_default`）。 */
    fun setTaskDefaultView(view: String?) {
        val state = local.value
        val taskId = state.taskId ?: return
        launchTreeCommand(
            block = {
                commands.setBranchViewDefault(taskId, projectionHolder.projection.value.activeWorkspaceId, view)
            },
            successMessage = if (view == null) "已清除默认视图" else "已保存为任务默认视图",
        )
    }

    fun toggleCollapsed(taskId: String) {
        val collapsed = local.value.collapsed.toMutableSet()
        if (!collapsed.remove(taskId)) collapsed.add(taskId)
        local.value = local.value.copy(collapsed = collapsed)
    }

    /** 关闭/恢复分支：只改节点自身开关，有效状态与进度由投影重算。 */
    fun setBranchEnabled(enabled: Boolean) {
        val state = local.value
        val taskId = state.taskId ?: return
        launchTreeCommand(
            block = { commands.setBranchEnabled(taskId, projectionHolder.projection.value.activeWorkspaceId, enabled) },
            successMessage = if (enabled) "已恢复该分支" else "已关闭该分支，子树退出活动列表与提醒",
        )
    }

    /** 解除归属：只清父引用，任务 ID、清单、日期与历史都保留。 */
    fun detachFromParent() {
        val state = local.value
        val taskId = state.taskId ?: return
        launchTreeCommand(
            block = { commands.setParent(taskId, projectionHolder.projection.value.activeWorkspaceId, null) },
            successMessage = "已解除归属",
        )
    }

    /** 绑定到另一个任务（只能同工作区，且不能是自己或后代）。 */
    fun attachToParent(parentTaskId: String) {
        val state = local.value
        val taskId = state.taskId ?: return
        launchTreeCommand(
            block = { commands.setParent(taskId, projectionHolder.projection.value.activeWorkspaceId, parentTaskId) },
            successMessage = "已设置所属任务",
        )
    }

    /** 把清单步骤提升为完整子任务（单事务：建任务 + 移除步骤）。 */
    fun promoteSubtask(subtask: SubtaskItem) {
        val state = local.value
        val taskId = state.taskId ?: return
        launchTreeCommand(
            block = { commands.promoteSubtask(taskId, projectionHolder.projection.value.activeWorkspaceId, subtask.id) },
            successMessage = "已提升为完整子任务",
        )
    }

    /** 新建完整子任务：创建即挂载，与父任务同清单、排在直接子项末尾。 */
    fun addChildTask(title: String) {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) return
        val state = local.value
        val taskId = state.taskId
        val projection = projectionHolder.projection.value
        val workspaceId = projection.activeWorkspaceId
        if (state.isNew || taskId == null) {
            showToast("请先保存任务再添加子任务")
            return
        }
        val parent = projection.tasks.firstOrNull { it.id == taskId } ?: return
        val position = TaskTreeLayout.nextPosition(parent, projection.tasks)
        launchTreeCommand(
            block = {
                commands.createTask(
                    workspaceId = workspaceId,
                    listId = parent.listId,
                    title = trimmed,
                    startAtIso = parent.startAt ?: TimeText.isoNow(),
                    dueAtIso = parent.dueAt ?: TimeText.isoAfterDays(7),
                    priority = parent.priority,
                    categoryIds = parent.categoryIds,
                    parentTaskId = taskId,
                    branchOrder = position,
                )
            },
            successMessage = "已添加完整子任务",
        )
    }

    /**
     * 调整同一父任务下的子项顺序（置顶 / 上移 / 下移 / 置底）。
     *
     * 只写顺序字段；[expectedSiblings] 用提交时的投影算出来，另一端改动了结构时
     * 命令会报结构冲突，而不是按过期顺序移动。
     */
    fun moveChild(parentTaskId: String, childKey: String, move: BranchMove) {
        val projection = projectionHolder.projection.value
        val parent = projection.tasks.firstOrNull { it.id == parentTaskId } ?: return
        val expected = BranchOrdering.directChildren(parent, projection.tasks).map { it.key }
        if (expected.size < 2) return
        launchTreeCommand(
            block = {
                commands.moveBranchChild(
                    parentTaskId = parentTaskId,
                    workspaceId = projection.activeWorkspaceId,
                    childKey = childKey,
                    move = move,
                    expectedSiblings = expected,
                )
            },
        )
    }

    /**
     * 拖拽排序：把子项直接放到同一父任务下的全序第 [targetIndex] 位。
     *
     * 与菜单里的「置顶 / 上移 / 下移 / 置底」走同一条命令（`moveBranchChild` 的下标重载）：
     * 一次拖拽只写一批 op；`expectedSiblings` 取松手瞬间的投影，另一端改过结构时
     * 命令报结构冲突，而不是按过期顺序移动。
     */
    fun moveChildTo(parentTaskId: String, childKey: String, targetIndex: Int) {
        val projection = projectionHolder.projection.value
        val parent = projection.tasks.firstOrNull { it.id == parentTaskId } ?: return
        val children = BranchOrdering.directChildren(parent, projection.tasks)
        val current = children.indexOfFirst { it.key == childKey }
        if (current < 0) return
        if (targetIndex.coerceIn(0, children.lastIndex) == current) return
        val expected = children.map { it.key }
        launchTreeCommand(
            block = {
                commands.moveBranchChild(
                    parentTaskId = parentTaskId,
                    workspaceId = projection.activeWorkspaceId,
                    childKey = childKey,
                    targetIndex = targetIndex,
                    expectedSiblings = expected,
                )
            },
        )
    }

    /** 删除分支：两种模式都必须由界面显式确认（见详情页的删除弹窗）。 */
    fun deleteBranch(mode: TaskCommands.BranchDeleteMode) {
        val state = local.value
        val taskId = state.taskId ?: return
        val projection = projectionHolder.projection.value
        // 提交时的直属子任务集合：与投影不一致时命令会报结构冲突，而不是删错子树。
        val expectedChildren = projection.tasks.filter { it.parentId == taskId }.map { it.id }.toSet()
        launchTreeCommand(
            block = {
                commands.deleteBranch(
                    taskId,
                    projection.activeWorkspaceId,
                    mode,
                    expectedChildren,
                )
            },
            onSuccess = { close() },
        )
    }

    /**
     * 树命令的统一出口：领域错误与参数错误都转成可读提示，不吞异常也不崩页面。
     */
    private fun launchTreeCommand(
        block: suspend () -> Unit,
        successMessage: String? = null,
        onSuccess: () -> Unit = {},
    ) {
        viewModelScope.launch {
            try {
                block()
                successMessage?.let { showToast(it) }
                onSuccess()
            } catch (error: DomainError) {
                showToast(error.message ?: "操作失败")
            } catch (error: IllegalArgumentException) {
                showToast(error.message ?: "操作失败")
            }
        }
    }

    /**
     * 详情页完成勾选：与列表页右滑完成是同一条 op 管道，
     * 立即写 `status`，投影刷新后复选框自然跟着变。
     */
    fun toggleDone(done: Boolean) {
        val state = local.value
        val taskId = state.taskId ?: return
        if (state.isNew) return
        viewModelScope.launch {
            commands.setDone(taskId, projectionHolder.projection.value.activeWorkspaceId, done)
        }
    }

    fun save() {
        val state = local.value
        val title = state.title.trim()
        if (title.isEmpty()) {
            showToast("请输入任务标题")
            return
        }
        val projection = projectionHolder.projection.value
        val workspaceId = projection.activeWorkspaceId
        if (workspaceId.isEmpty()) {
            showToast("请先创建工作区")
            return
        }
        viewModelScope.launch {
            if (state.isNew) {
                // 选了「所属任务」时：跟随父任务的清单（列表页按清单分页，
                // 跨清单会让子任务出现在看不见父任务的那一页），并排到子项末尾。
                val parent = state.newParentTaskId?.let { id ->
                    projection.tasks.firstOrNull { it.id == id }
                }
                if (state.newParentTaskId != null && parent == null) {
                    // 候选列表可能已经过期（另一台设备删了父任务）。
                    showToast("所属任务已不存在，请重新选择")
                    return@launch
                }
                val listId = parent?.listId ?: projection.taskListId(state.listId)
                if (listId == null) {
                    showToast("请先创建清单")
                    return@launch
                }
                try {
                    commands.createTask(
                        workspaceId = workspaceId,
                        listId = listId,
                        title = title,
                        startAtIso = state.startAt ?: TimeText.isoNow(),
                        dueAtIso = state.dueAt ?: TimeText.isoAfterDays(7),
                        priority = state.priority,
                        remindAtIso = state.remindAt,
                        categoryIds = if (parent != null) {
                            listOf(parent.listId)
                        } else {
                            state.categoryIds.filter { id -> projection.taskLists.any { it.id == id } }
                                .ifEmpty { listOf(listId) }
                        },
                        tagIds = state.tagIds.filter { projection.tagById(it)?.kind == "tag" },
                        parentTaskId = parent?.id,
                        branchOrder = parent?.let { TaskParentPicker.branchOrderFor(it, projection.tasks) },
                    )
                } catch (e: IllegalArgumentException) {
                    showToast(e.message ?: "任务创建失败")
                    return@launch
                }
                close()
            } else {
                val taskId = state.taskId ?: return@launch
                val before = original
                if (before == null || before.title != title) {
                    commands.updateField(taskId, workspaceId, "title", JsonPrimitive(title))
                }
                if (before == null || before.notes != state.notes) {
                    commands.updateField(taskId, workspaceId, "notes", JsonPrimitive(state.notes))
                }
                if (before == null || before.priority != state.priority) {
                    commands.updateField(taskId, workspaceId, "priority", JsonPrimitive(state.priority))
                }
                // 开始时间不允许被清空：用户清掉就回落原值，再没有就用当前时刻。
                // 写 JsonNull 会让任务失去区间起点，日历里再也看不到它。
                val startValue = state.startAt ?: before?.startAt ?: TimeText.isoNow()
                if (before?.startAt != startValue) {
                    commands.updateField(taskId, workspaceId, "start_at", JsonPrimitive(startValue))
                }
                if (before?.dueAt != state.dueAt) {
                    commands.updateField(taskId, workspaceId, "due_at", state.dueAt?.let(::JsonPrimitive) ?: JsonNull)
                }
                if (before?.remindAt != state.remindAt) {
                    commands.updateField(taskId, workspaceId, "remind_at", state.remindAt?.let(::JsonPrimitive) ?: JsonNull)
                }
                if (before?.listId != state.listId && state.listId != null) {
                    commands.updateField(taskId, workspaceId, "list_id", JsonPrimitive(state.listId))
                }
                val beforeCategories = before?.categoryIds.orEmpty().toSet()
                (state.categoryIds.toSet() - beforeCategories).forEach { commands.addTag(taskId, workspaceId, it) }
                (beforeCategories - state.categoryIds.toSet()).forEach { commands.removeTag(taskId, workspaceId, it) }
                val beforeTags = before?.tagIds.orEmpty().toSet()
                (state.tagIds.toSet() - beforeTags).filter { projection.tagById(it)?.kind == "tag" }
                    .forEach { commands.addTag(taskId, workspaceId, it) }
                (beforeTags - state.tagIds.toSet()).forEach { commands.removeTag(taskId, workspaceId, it) }
                close()
            }
        }
    }

    fun cancel() {
        close()
    }

    fun showToast(message: String?) {
        local.value = local.value.copy(toast = message)
    }

    /**
     * 新建模式下选择「所属任务」；传 null 表示恢复为顶层任务。
     *
     * 只改本地草稿，保存时才写 op：创建即挂载（`parent_task_id` 与第一个
     * `branch_order` 在同一次提交里写出），不会出现「先建成孤儿再挂载」的中间态。
     */
    fun pickNewParentTask(parentTaskId: String?) {
        val current = local.value
        if (!current.isNew) return
        local.value = current.copy(
            newParentTaskId = parentTaskId?.takeIf { it.isNotBlank() },
        )
    }

    private fun close() {
        local.value = local.value.copy(closed = true)
        _closeRequests.tryEmit(Unit)
    }

    private fun Local.subtasksOrder(): Double {
        val task = projectionHolder.projection.value.tasks.firstOrNull { it.id == taskId }
        return (task?.subtasks?.maxOfOrNull { it.order } ?: 0.0) + 1.0
    }
}
