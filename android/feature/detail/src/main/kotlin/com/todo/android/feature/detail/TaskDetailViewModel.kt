package com.todo.android.feature.detail

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.todo.android.core.data.ProjectionHolder
import com.todo.android.core.data.repository.OpRepository
import com.todo.android.core.data.repository.TaskCommands
import com.todo.android.core.designsystem.TimeText
import com.todo.android.core.domain.SubtaskItem
import com.todo.android.core.domain.TagItem
import com.todo.android.core.domain.TaskItem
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
) {
    val listName: String? get() = lists.firstOrNull { it.id == listId }?.name
    val categories: List<TagItem> get() = tags.filter { it.kind == "category" }
    val userTags: List<TagItem> get() = tags.filter { it.kind != "category" }
    val selectedCategories: List<TagItem> get() = categories.filter { categoryIds.contains(it.id) }
    val selectedTags: List<TagItem> get() = userTags.filter { tagIds.contains(it.id) }
    val subtaskDone: Int get() = subtasks.count { it.done }
}

@HiltViewModel
class TaskDetailViewModel @Inject constructor(
    private val projectionHolder: ProjectionHolder,
    private val repository: OpRepository,
    private val commands: TaskCommands,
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

    fun deleteSubtask(subtask: SubtaskItem) {
        val state = local.value
        val taskId = state.taskId ?: return
        viewModelScope.launch {
            commands.deleteSubtask(taskId, projectionHolder.projection.value.activeWorkspaceId, subtask.id)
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
                val listId = projection.taskListId(state.listId)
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
                        categoryIds = state.categoryIds.filter { id -> projection.taskLists.any { it.id == id } }
                            .ifEmpty { listOf(listId) },
                        tagIds = state.tagIds.filter { projection.tagById(it)?.kind == "tag" },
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

    fun delete() {
        val state = local.value
        val taskId = state.taskId ?: return
        viewModelScope.launch {
            commands.updateField(taskId, projectionHolder.projection.value.activeWorkspaceId, "__deleted", JsonPrimitive(true))
            close()
        }
    }

    fun cancel() {
        close()
    }

    fun showToast(message: String?) {
        local.value = local.value.copy(toast = message)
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
