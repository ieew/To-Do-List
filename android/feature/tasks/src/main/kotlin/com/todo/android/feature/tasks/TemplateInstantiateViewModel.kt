package com.todo.android.feature.tasks

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.todo.android.core.data.ProjectionHolder
import com.todo.android.core.domain.TemplateDefinitionParser
import com.todo.android.core.domain.TemplateInstantiatePolicy
import com.todo.android.core.domain.TemplateNode
import com.todo.android.core.domain.TemplateOverrides
import com.todo.android.core.domain.templateErrorFor
import com.todo.android.core.network.ApiResult
import com.todo.android.core.sync.SyncEngine
import com.todo.android.core.sync.TemplateManager
import com.todo.android.core.sync.TemplateSummary
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 「从模板新建」的界面状态（协议 19.4）。
 *
 * 模板列表来自服务端；选择模板后在本地解析出节点供「跳过」勾选，实例化命令
 * 交给服务端在单个事务里写出整棵树，随后触发一次同步把新任务拉进投影。
 */
data class TemplateEditorSession(
    val source: TemplateSummary?,
    val copy: Boolean,
    val workspaceId: String,
)

@HiltViewModel
class TemplateInstantiateViewModel @Inject constructor(
    private val templates: TemplateManager,
    private val projectionHolder: ProjectionHolder,
    private val syncEngine: SyncEngine,
) : ViewModel() {
    data class UiState(
        val loading: Boolean = false,
        val templates: List<TemplateSummary> = emptyList(),
        val selected: TemplateSummary? = null,
        val title: String = "",
        val priority: String? = null,
        val listId: String? = null,
        /** 本次勾选跳过的节点（已连同子树展开）。 */
        val skipped: Set<String> = emptySet(),
        val changedActivation: Set<String> = emptySet(),
        val busy: Boolean = false,
        val editor: TemplateEditorSession? = null,
        val error: String? = null,
        val toast: String? = null,
        /** 实例化成功的提示；界面看到后关闭弹层。 */
        val completed: String? = null,
    ) {
        val nodes: List<TemplateNode> get() = selected?.nodes.orEmpty()
        val rootTitle: String
            get() = nodes.firstOrNull { it.isRoot }?.let(TemplateDefinitionParser::labelOf).orEmpty()

        /** 展开后的跳过集合（服务端语义：连同子树）。 */
        val expandedSkip: Set<String>
            get() = if (skipped.isEmpty()) {
                emptySet()
            } else {
                TemplateInstantiatePolicy.expandSkip(nodes, skipped).toSet()
            }

        /** 实例化后会生成的任务/步骤数：模板节点数减去被跳过的。 */
        val remainingCount: Int get() = (nodes.size - expandedSkip.size).coerceAtLeast(0)
    }

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var loadedWorkspace: String? = null

    /** 打开弹层时调用：取当前工作区与清单，并按需拉模板列表。 */
    fun open() {
        val projection = projectionHolder.projection.value
        val workspaceId = projection.activeWorkspaceId
        val listId = projection.taskListId(_state.value.listId)
        _state.value = _state.value.copy(listId = listId, error = null, completed = null)
        if (workspaceId.isBlank()) {
            _state.value = _state.value.copy(error = "请先登录并创建或加入工作区")
            return
        }
        if (loadedWorkspace == workspaceId && _state.value.templates.isNotEmpty()) return
        loadedWorkspace = workspaceId
        loadTemplates(workspaceId)
    }

    fun reload() {
        loadedWorkspace = null
        open()
    }

    private fun loadTemplates(workspaceId: String, selectedId: String? = null) {
        viewModelScope.launch {
            _state.value = _state.value.copy(loading = true, error = null)
            when (val result = templates.loadTemplates(workspaceId)) {
                is ApiResult.Success -> {
                    _state.value = _state.value.copy(
                        loading = false,
                        templates = result.value,
                        selected = selectedId?.let { id -> result.value.firstOrNull { it.templateId == id } },
                        error = if (result.value.isEmpty()) "这个工作区还没有模板" else null,
                    )
                }

                is ApiResult.Failure -> {
                    val message = templateErrorFor(result.failure.code, result.failure.message).message
                    _state.value = _state.value.copy(loading = false, error = message ?: "加载模板失败")
                }
            }
        }
    }

    fun openEditor(source: TemplateSummary? = null, copy: Boolean = false) {
        val workspace = projectionHolder.projection.value
        val role = workspace.members.firstOrNull { it.userId == workspace.currentUserId }?.role
        if (_state.value.busy || role !in setOf("owner", "editor")) return
        _state.value = _state.value.copy(editor = TemplateEditorSession(source, copy, workspace.activeWorkspaceId), error = null)
    }

    fun closeEditor() {
        if (_state.value.busy) return
        _state.value = _state.value.copy(editor = null, error = null)
        reload()
    }

    fun saveEditor(name: String, definition: JsonObject, commandId: String) {
        val state = _state.value
        val session = state.editor ?: return
        if (state.busy) return
        if (projectionHolder.projection.value.activeWorkspaceId != session.workspaceId) {
            _state.value = state.copy(error = "工作区已切换，请重新打开编辑器")
            return
        }
        val source = session.source.takeUnless { session.copy }
        _state.value = state.copy(busy = true, error = null)
        viewModelScope.launch {
            when (val result = templates.save(
                session.workspaceId, name.trim(), definition, commandId, source?.templateId, source?.revision,
            )) {
                is ApiResult.Success -> {
                    val id = (result.value["template_id"] as? JsonPrimitive)?.content
                    _state.value = _state.value.copy(
                        editor = null, busy = false, title = "", priority = null,
                        skipped = emptySet(), changedActivation = emptySet(), toast = "已保存模板",
                    )
                    loadTemplates(session.workspaceId, id)
                }
                is ApiResult.Failure -> {
                    val message = templateErrorFor(result.failure.code, result.failure.message).message
                    _state.value = _state.value.copy(error = message ?: result.failure.message, busy = false)
                }
            }
        }
    }

    /**
     * 复制当前选中的模板（服务端 copy 端点，协议 19.4）。
     *
     * 只复制模板本身：定义留在服务端，副本创建后刷新列表并**选中新副本**，
     * 引用模板的重演计划仍指向原模板，不会因为一次复制多出定时任务。
     * `command_id` 由仓库生成，网络失败后用同一个 ID 重试不会产生两份副本。
     */
    fun copyTemplate() {
        val state = _state.value
        val template = state.selected ?: return
        if (state.busy) return
        val workspace = projectionHolder.projection.value
        val role = workspace.members.firstOrNull { it.userId == workspace.currentUserId }?.role
        if (role !in setOf("owner", "editor")) {
            _state.value = state.copy(error = "没有权限复制模板")
            return
        }
        val target = workspace.activeWorkspaceId
        _state.value = state.copy(busy = true, error = null)
        viewModelScope.launch {
            when (val result = templates.copyTemplate(target, template.templateId)) {
                is ApiResult.Success -> {
                    _state.value = _state.value.copy(
                        busy = false,
                        toast = if (result.value.created) "已复制模板" else "副本已存在",
                    )
                    // 刷新列表并选中新副本：用户接着就能在副本上实例化。
                    loadTemplates(target, result.value.templateId)
                }

                is ApiResult.Failure -> {
                    val message = templateErrorFor(result.failure.code, result.failure.message).message
                    _state.value = _state.value.copy(busy = false, error = message ?: "复制模板失败")
                }
            }
        }
    }

    /** 换模板时清除本次覆盖项，留空沿用模板。 */
    fun select(template: TemplateSummary?) {
        _state.value = _state.value.copy(
            selected = template,
            title = "",
            priority = null,
            changedActivation = emptySet(),
            skipped = emptySet(),
            error = null,
        )
    }

    fun setTitle(value: String) {
        _state.value = _state.value.copy(title = value)
    }

    fun setPriority(priority: String?) {
        _state.value = _state.value.copy(priority = priority)
    }

    fun setList(listId: String) {
        _state.value = _state.value.copy(listId = listId)
    }

    /**
     * 勾选/取消一个要跳过的节点。
     *
     * 勾父节点时子节点一起进入跳过集合（界面据此显示为禁用态），与
     * 服务端 `apply_overrides` 的「连同子树」语义保持一致。
     */
    fun toggleSkip(nodeId: String) {
        val state = _state.value
        val expanded = state.expandedSkip
        _state.value = state.copy(
            skipped = if (nodeId in expanded) {
                state.skipped - nodeId
            } else {
                state.skipped + nodeId
            },
        )
    }

    fun toggleActivation(nodeId: String) {
        val state = _state.value
        if (state.busy || nodeId in state.expandedSkip) return
        _state.value = state.copy(
            changedActivation = if (nodeId in state.changedActivation) {
                state.changedActivation - nodeId
            } else {
                state.changedActivation + nodeId
            },
        )
    }

    /** 实例化：本地先拦下必被拒的输入，再由服务端完整校验。 */
    fun submit() {
        val state = _state.value
        if (state.busy) return
        val template = state.selected
        if (template == null) {
            _state.value = state.copy(toast = "请先选择模板")
            return
        }
        val projection = projectionHolder.projection.value
        val workspaceId = projection.activeWorkspaceId
        if (workspaceId.isBlank()) {
            _state.value = state.copy(toast = "请先登录并创建或加入工作区")
            return
        }
        val title = state.title.trim()
        val problem = TemplateInstantiatePolicy.validate(
            title = title,
            priority = state.priority,
            skipNodeIds = state.expandedSkip,
            nodes = state.nodes,
            listId = state.listId,
        )
        if (problem != null) {
            _state.value = state.copy(toast = problem)
            return
        }
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = true)
            val overrides = TemplateOverrides(
                title = title.takeIf { it.isNotEmpty() },
                priority = state.priority,
                skipNodeIds = state.skipped.toList(),
                deactivateNodeIds = state.nodes.filter {
                    it.branchEnabled && it.nodeId in state.changedActivation && it.nodeId !in state.expandedSkip
                }.map { it.nodeId },
                activateNodeIds = state.nodes.filter {
                    !it.branchEnabled && it.nodeId in state.changedActivation && it.nodeId !in state.expandedSkip
                }.map { it.nodeId },
            )
            val result = templates.instantiate(
                workspaceId = workspaceId,
                templateId = template.templateId,
                listId = state.listId.orEmpty(),
                overrides = overrides,
            )
            when (result) {
                is ApiResult.Success -> {
                    // 服务端写的是标准 op，必须 pull 一次才会出现在本地投影里。
                    runCatching { syncEngine.runOnce() }
                    val count = result.value.taskCount
                    val message = if (result.value.created) {
                        "已从模板「${template.name}」创建 ${count} 个任务"
                    } else {
                        "本次任务已创建"
                    }
                    _state.value = _state.value.copy(completed = message, toast = message, busy = false)
                }

                is ApiResult.Failure -> {
                    val message = templateErrorFor(result.failure.code, result.failure.message).message
                    _state.value = _state.value.copy(toast = message ?: "实例化失败", busy = false)
                }
            }
        }
    }

    fun showToast(message: String?) {
        _state.value = _state.value.copy(toast = message)
    }

    /** 关闭后清理一次性状态，下次打开是干净的表单。 */
    fun dismiss() {
        _state.value = _state.value.copy(selected = null, editor = null, completed = null, error = null, toast = null)
    }
}
