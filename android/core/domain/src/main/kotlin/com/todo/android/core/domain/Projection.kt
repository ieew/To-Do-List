package com.todo.android.core.domain

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * 投影 DTO。字段与服务端 `/v1/history/snapshot` 的 `projection` 对齐，
 * 时间以毫秒时间戳暴露（领域层不读时钟、不做时区格式化，格式化交给 feature 层）。
 */
data class SubtaskItem(
    val id: String,
    val text: String,
    val done: Boolean,
    val order: Double,
)

data class TaskItem(
    val id: String,
    val title: String,
    val notes: String,
    val startAt: String?,
    val dueAt: String?,
    val remindAt: String?,
    val startAtMs: Long? = null,
    val dueAtMs: Long? = null,
    val remindAtMs: Long? = null,
    val priority: String,
    val status: String,
    val listId: String,
    val categoryIds: List<String> = emptyList(),
    val tagIds: List<String>,
    val subtasks: List<SubtaskItem>,
    val source: OpSource,
    val createdAt: String?,
    val createdAtMs: Long,
    val completedAtMs: Long?,
    val order: Double,
    val model: String?,
    /** 原始父引用（`parent_task_id` 的 LWW 胜出值）；投影从不改写它。 */
    val parentTaskId: String? = null,
    /** 树投影后的有效父任务 ID；父边无效或成环被丢边时为 null。 */
    val parentId: String? = null,
    /** 父边派生状态；null 表示没有父引用，其余取值见 [ParentStatus]。 */
    val parentStatus: String? = null,
    /** 节点自身启停开关，缺省为启用。 */
    val branchEnabled: Boolean = true,
    /** 自身开关与全部祖先开关的合成结果；根节点只看自身。 */
    val effectiveEnabled: Boolean = true,
    /** 分支排序键，缺省回退到任务的 `order`。 */
    val branchOrder: Double = 0.0,
    /** 分支默认查看方式；null 表示未设置。 */
    val branchViewDefault: String? = null,
    /** 负责人用户 ID；null 表示未指派。 */
    val assigneeId: String? = null,
    /** 重演轮次 ID；null 表示非重演产物。 */
    val recurrenceRunId: String? = null,
    /** 直接子项进度：完成数（只统计启用的直接子项）。 */
    val progressDone: Int = 0,
    /** 直接子项进度：总数（关闭的完整子任务不进分母）。 */
    val progressTotal: Int = 0,
) {
    val done: Boolean get() = status == "done"
}

/**
 * 单个任务在树投影中的派生信息。
 *
 * 与 `server/app/core_domain/tree.py::TreeInfo` 逐字段对应；`parentStatus` 为 null
 * 表示没有父引用，其余取值见 [ParentStatus]。
 */
data class TreeInfo(
    val parentId: String?,
    val parentStatus: String?,
    val branchEnabled: Boolean,
    val effectiveEnabled: Boolean,
    val branchOrder: Double,
    val progressDone: Int,
    val progressTotal: Int,
)

/** 父边派生状态：投影期判定并记录，绝不回写解绑 op。 */
object ParentStatus {
    /** 父边有效。 */
    const val OK = "ok"

    /** 父引用指向自身。 */
    const val SELF = "self"

    /** 父任务不在存活集合中，且归属同一工作区。 */
    const val MISSING = "missing"

    /** 父任务实体已 `__deleted`。 */
    const val TOMBSTONED = "tombstoned"

    /** 父任务属于其他工作区。 */
    const val CROSS_WORKSPACE = "cross_workspace"

    /** 组合成环时按父字段写入键最小者丢弃的边。 */
    const val CYCLE = "cycle"
}

data class TodoList(
    val id: String,
    val name: String,
    val color: String,
    val order: Double,
    val smart: Boolean,
    /** 兜底容器：只承接「失去全部分类」的任务，不是可分配的业务分类。 */
    val fallback: Boolean = false,
)

data class TagItem(
    val id: String,
    val name: String,
    val bg: String,
    val fg: String,
    val showInSidebar: Boolean?,
    /** category = 系统级分类（由清单派生）；tag = 附加分类标记。 */
    val kind: String = "tag",
    val color: String? = null,
    val order: Double = 0.0,
)

data class WorkspaceItem(
    val id: String,
    val name: String,
)

data class MemberItem(
    val userId: String,
    val name: String,
    val initial: String,
    val color: String,
    val role: String,
    val email: String,
)

data class WorkspaceProjection(
    /**
     * 参与本次投影的 op 的最大 row_id。
     *
     * 用途只有一个：让「UI 渲染的是哪一版数据」可比较、可计量。
     * row_id 由 SQLite 自增，本地写入与服务端 pull 都会推进它，取一次是 O(1)。
     * 清理旧 op 也不影响它单调。
     */
    val revision: Long = 0,
    val activeWorkspaceId: String,
    val currentUserId: String,
    val workspaces: List<WorkspaceItem>,
    val members: List<MemberItem>,
    val lists: List<TodoList>,
    val tags: List<TagItem>,
    val tasks: List<TaskItem>,
) {
    val activeWorkspace: WorkspaceItem? get() = workspaces.firstOrNull { it.id == activeWorkspaceId }

    val activeList: TodoList? get() = lists.firstOrNull { it.id == todayListId }

    /** 默认「今天」清单 id：注册种子为 `today`，新建工作区为 `<workspaceId>-today`。 */
    val todayListId: String get() = TodoListIds.today(activeWorkspaceId)

    /** 兜底清单 id：承接「失去全部分类」的任务，按需创建，不预置。 */
    val allListId: String get() = TodoListIds.all(activeWorkspaceId)

    /** 任务实际归属只能选择普通清单；智能清单（今天）与兜底清单仅用于浏览筛选。 */
    val taskLists: List<TodoList> get() = lists.filterNot { it.smart || it.fallback }

    /** 可分配的业务分类：排除智能清单与兜底容器。 */
    val categories: List<TagItem> get() = tags.filter { it.kind == "category" }

    fun taskListId(preferredId: String? = null): String? =
        taskLists.firstOrNull { it.id == preferredId }?.id ?: taskLists.firstOrNull()?.id

    fun listById(id: String?): TodoList? = lists.firstOrNull { it.id == id }

    fun tagById(id: String): TagItem? = tags.firstOrNull { it.id == id }

    /** 是否为兜底清单 id（本工作区或历史全局写法 `all`）。 */
    fun isFallbackListId(listId: String?): Boolean =
        listId != null && (listId == allListId || listId == TodoListIds.LEGACY_ALL)

    companion object {
        val EMPTY = WorkspaceProjection(
            activeWorkspaceId = "",
            currentUserId = "",
            workspaces = emptyList(),
            members = emptyList(),
            lists = emptyList(),
            tags = emptyList(),
            tasks = emptyList(),
        )
    }
}

object TodoListIds {
    /** 历史 Windows 前端用过的全局写法；读侧识别为兜底，新数据不再写入。 */
    const val LEGACY_ALL = "all"

    /** 兜底清单的 id 后缀：`<workspaceId>-all`。 */
    const val ALL_SUFFIX = "-all"

    /** 兜底清单的展示名与颜色：客户端统一显示为「全部」分类。 */
    const val FALLBACK_NAME = "全部"
    const val FALLBACK_COLOR = "#64748B"

    fun today(workspaceId: String): String = "$workspaceId-today"

    /** 每个工作区一个兜底清单，避免多工作区间互相干扰。 */
    fun all(workspaceId: String): String = workspaceId + ALL_SUFFIX

    fun isFallback(listId: String?, workspaceId: String): Boolean =
        listId != null && (listId == all(workspaceId) || listId == LEGACY_ALL)

    fun isSmart(listId: String): Boolean = listId == "today" || listId.endsWith("-today")
}

/** 纯函数投影：任意 op 顺序得到相同结果。 */
object Projection {
    fun build(
        ops: List<Op>,
        requestedWorkspaceId: String?,
        currentUserId: String,
    ): WorkspaceProjection {
        val state = MergeState.applyAll(ops)
        return build(state, requestedWorkspaceId, currentUserId)
    }

    fun build(
        state: MergeState,
        requestedWorkspaceId: String?,
        currentUserId: String,
    ): WorkspaceProjection {
        val workspaces = buildWorkspaces(state, currentUserId)
        val activeWorkspaceId = requestedWorkspaceId
            ?.takeIf { id -> workspaces.any { it.id == id } }
            ?: workspaces.firstOrNull()?.id
            ?: ""

        val lists = buildLists(state, activeWorkspaceId)
        val listWorkspace = buildListWorkspaceIndex(state)
        val tags = buildTags(state, activeWorkspaceId, lists)
        val members = buildMembers(state, activeWorkspaceId, currentUserId)
        val tasks = buildTasks(state, activeWorkspaceId, listWorkspace)

        return WorkspaceProjection(
            activeWorkspaceId = activeWorkspaceId,
            currentUserId = currentUserId,
            workspaces = workspaces,
            members = members,
            lists = lists,
            tags = tags,
            tasks = tasks,
        )
    }

    private fun buildWorkspaces(state: MergeState, currentUserId: String): List<WorkspaceItem> =
        state.entitiesOf(EntityType.WORKSPACE)
            .filterNot { state.deleted(EntityType.WORKSPACE, it) }
            .filter { id ->
                val membershipId = "$id:$currentUserId"
                !state.bool(EntityType.MEMBERSHIP, membershipId, Fields.REMOVED) &&
                    state.text(EntityType.MEMBERSHIP, membershipId, Fields.ROLE) != null
            }
            .map { id ->
                WorkspaceItem(
                    id = id,
                    name = state.text(EntityType.WORKSPACE, id, Fields.NAME) ?: "未命名空间",
                )
            }
            .sortedWith(compareBy({ it.name }, { it.id }))

    private fun buildListWorkspaceIndex(state: MergeState): Map<String, String> {
        val index = HashMap<String, String>()
        state.entitiesOf(EntityType.LIST).forEach { id ->
            if (state.deleted(EntityType.LIST, id)) return@forEach
            val workspaceId = state.text(EntityType.LIST, id, Fields.WORKSPACE_ID) ?: return@forEach
            index[id] = workspaceId
        }
        return index
    }

    private fun buildLists(state: MergeState, activeWorkspaceId: String): List<TodoList> =
        state.entitiesOf(EntityType.LIST)
            .filterNot { state.deleted(EntityType.LIST, it) }
            .filter { state.text(EntityType.LIST, it, Fields.WORKSPACE_ID).orEmpty() == activeWorkspaceId }
            .map { id ->
                TodoList(
                    id = id,
                    name = state.text(EntityType.LIST, id, Fields.NAME) ?: "未命名清单",
                    color = state.text(EntityType.LIST, id, Fields.COLOR) ?: "#3B82F6",
                    order = state.number(EntityType.LIST, id, Fields.ORDER, 0.0),
                    smart = TodoListIds.isSmart(id),
                    fallback = TodoListIds.isFallback(id, activeWorkspaceId),
                )
            }
            .sortedWith(compareBy({ it.order }, { it.id }))

    private fun buildTags(
        state: MergeState,
        activeWorkspaceId: String,
        lists: List<TodoList>,
    ): List<TagItem> {
        // 分类只由业务清单派生：智能清单「今天」只是视图，兜底清单不参与分类体系。
        val categories = lists.filterNot { it.smart || it.fallback }.map { list ->
            TagItem(
                id = list.id,
                name = list.name,
                bg = "#EFF6FF",
                fg = list.color,
                showInSidebar = null,
                kind = "category",
                color = list.color,
                order = list.order,
            )
        }
        val categoryIds = categories.mapTo(HashSet()) { it.id }
        val tags = state.entitiesOf(EntityType.TAG)
            .filterNot { state.deleted(EntityType.TAG, it) }
            .filter { state.text(EntityType.TAG, it, Fields.WORKSPACE_ID).orEmpty() == activeWorkspaceId }
            .filterNot { it in categoryIds }
            .map { id ->
                TagItem(
                    id = id,
                    name = state.text(EntityType.TAG, id, Fields.NAME) ?: "标签",
                    bg = state.text(EntityType.TAG, id, Fields.BG) ?: "#EFF6FF",
                    fg = state.text(EntityType.TAG, id, Fields.FG) ?: "#2563EB",
                    showInSidebar = state.raw(EntityType.TAG, id, Fields.SHOW_IN_SIDEBAR)
                        ?.let(OpValues::boolOrNull),
                    kind = "tag",
                    color = state.text(EntityType.TAG, id, Fields.FG),
                    order = 1000.0,
                )
            }
        return (categories + tags).sortedWith(
            compareBy({ if (it.kind == "category") 0 else 1 }, { it.order }, { it.name }, { it.id }),
        )
    }

    private fun buildMembers(
        state: MergeState,
        activeWorkspaceId: String,
        currentUserId: String,
    ): List<MemberItem> {
        val roleRank = mapOf("owner" to 0, "editor" to 1, "viewer" to 2)
        return state.entitiesOf(EntityType.MEMBERSHIP)
            .filter { it.startsWith("$activeWorkspaceId:") }
            .filterNot { state.bool(EntityType.MEMBERSHIP, it, Fields.REMOVED) }
            .mapNotNull { membershipId ->
                val userId = membershipId.substringAfter(':')
                val role = state.text(EntityType.MEMBERSHIP, membershipId, Fields.ROLE)
                    ?: return@mapNotNull null
                MemberItem(
                    userId = userId,
                    name = state.text(EntityType.USER, userId, Fields.NAME) ?: userId,
                    initial = state.text(EntityType.USER, userId, Fields.INITIAL) ?: "用",
                    color = state.text(EntityType.USER, userId, Fields.COLOR) ?: "#3B82F6",
                    role = role,
                    email = state.text(EntityType.USER, userId, Fields.EMAIL)
                        ?: "$userId@todo.local",
                )
            }
            .sortedWith(
                compareBy(
                    { if (it.userId == currentUserId) 0 else 1 },
                    { roleRank[it.role] ?: 3 },
                    { it.name },
                ),
            )
    }

    private fun buildTasks(
        state: MergeState,
        activeWorkspaceId: String,
        listWorkspace: Map<String, String>,
    ): List<TaskItem> {
        // 树投影必须先于任何日期过滤、完成态截断与分页，并覆盖全部存活任务：
        // 父引用可能指向其他工作区或墓碑任务，判定需要完整集合。
        val aliveIds = state.entitiesOf(EntityType.TASK)
            .filterNot { state.deleted(EntityType.TASK, it) }
        val taskWorkspace = aliveIds.associateWith { id ->
            taskWorkspaceOf(state, id, listWorkspace, activeWorkspaceId)
        }
        val tree = buildTaskTree(state, aliveIds, taskWorkspace, activeWorkspaceId)

        return aliveIds
            .mapNotNull { id ->
                val listId = state.text(EntityType.TASK, id, Fields.LIST_ID).orEmpty()
                val linkIds = state.elements(EntityType.TASK, id, Fields.TAG)
                val categoryIds = linkIds.filter { listWorkspace[it] == activeWorkspaceId }
                // 兜底清单只承接「失去全部分类」的任务：category_ids 允许为空，任务必须保留。
                val onFallback = TodoListIds.isFallback(listId, activeWorkspaceId)
                val effectiveCategories = categoryIds.ifEmpty {
                    listOfNotNull(listId.takeIf { it.isNotEmpty() && !onFallback && listWorkspace[it] == activeWorkspaceId })
                }
                if (effectiveCategories.isEmpty() && !onFallback) return@mapNotNull null
                val tagIds = linkIds.filter { it !in listWorkspace }

                val meta = state.metaOf(EntityType.TASK, id)
                val info = tree.getValue(id)
                val status = state.text(EntityType.TASK, id, Fields.STATUS) ?: "todo"
                val statusMs = state.fieldHlc(EntityType.TASK, id, Fields.STATUS)?.physicalMs

                val subtasks = state.elements(EntityType.TASK, id, Fields.SUBTASK)
                    .map { subtaskId ->
                        SubtaskItem(
                            id = subtaskId,
                            text = state.text(EntityType.TASK, id, Fields.subtaskText(subtaskId))
                                ?: "子任务",
                            done = state.bool(EntityType.TASK, id, Fields.subtaskDone(subtaskId)),
                            order = state.number(EntityType.TASK, id, Fields.subtaskOrder(subtaskId), 0.0),
                        )
                    }
                    .sortedWith(compareBy({ it.order }, { it.id }))

                TaskItem(
                    id = id,
                    title = state.text(EntityType.TASK, id, Fields.TITLE) ?: "未命名任务",
                    notes = state.text(EntityType.TASK, id, Fields.NOTES).orEmpty(),
                    startAt = state.text(EntityType.TASK, id, Fields.START_AT),
                    dueAt = state.text(EntityType.TASK, id, Fields.DUE_AT),
                    remindAt = state.text(EntityType.TASK, id, Fields.REMIND_AT),
                    priority = state.text(EntityType.TASK, id, Fields.PRIORITY) ?: "mid",
                    status = status,
                    listId = listId.ifEmpty { effectiveCategories.firstOrNull() ?: TodoListIds.all(activeWorkspaceId) },
                    categoryIds = effectiveCategories,
                    tagIds = tagIds,
                    subtasks = subtasks,
                    source = meta?.source ?: OpSource.HUMAN,
                    createdAt = state.text(EntityType.TASK, id, Fields.CREATED),
                    createdAtMs = meta?.firstMs ?: 0L,
                    completedAtMs = if (status == "done") statusMs else null,
                    order = state.number(EntityType.TASK, id, Fields.ORDER, 0.0),
                    model = meta?.model,
                    parentTaskId = state.text(EntityType.TASK, id, Fields.PARENT_TASK_ID),
                    parentId = info.parentId,
                    parentStatus = info.parentStatus,
                    branchEnabled = info.branchEnabled,
                    effectiveEnabled = info.effectiveEnabled,
                    branchOrder = info.branchOrder,
                    branchViewDefault = state.text(EntityType.TASK, id, Fields.BRANCH_VIEW_DEFAULT),
                    assigneeId = state.text(EntityType.TASK, id, Fields.ASSIGNEE_ID),
                    recurrenceRunId = state.text(EntityType.TASK, id, Fields.RECURRENCE_RUN_ID),
                    progressDone = info.progressDone,
                    progressTotal = info.progressTotal,
                )
            }
            .sortedWith(
                compareBy(
                    { if (it.done) 1 else 0 },
                    { it.order },
                    { it.id },
                ),
            )
    }

    /**
     * 确定性任务树投影：父边过滤、查环裁决、有效启用与直接子项进度。
     *
     * 与 `server/app/core_domain/tree.py::build_task_tree` 逐条对齐，纯函数、不读时钟。
     * 父边来自任务自己的 `parent_task_id` 字段（字段级 LWW 胜出值）；无效边只在投影期
     * 记录派生原因，不回头追加解绑 op。
     *
     * @param taskIds 全部存活任务 ID；必须覆盖日期、完成态与分页过滤之前的完整集合。
     * @param taskWorkspace 任务归属工作区，null 表示归属未知（兼容旧数据）。
     * @param workspaceId 当前工作区 ID，用于跨工作区判定。
     */
    fun buildTaskTree(
        state: MergeState,
        taskIds: List<String>,
        taskWorkspace: Map<String, String?>,
        workspaceId: String,
    ): Map<String, TreeInfo> {
        val alive = taskIds.distinct().sorted()
        val (edges, rejected) = resolveParentEdges(state, alive, taskWorkspace, workspaceId)

        // 组合后查环：每个环丢一条边，反复直到无环；结果与 op 到达顺序无关。
        while (true) {
            val cycle = findCycle(edges) ?: break
            val victim = cycle.minWithOrNull { left, right ->
                val byKey = parentOrderKey(state, left).compareTo(parentOrderKey(state, right))
                if (byKey != 0) byKey else left.compareTo(right)
            }!!
            rejected[victim] = ParentStatus.CYCLE
            edges.remove(victim)
        }

        val children = HashMap<String, MutableList<String>>()
        val roots = ArrayList<String>()
        alive.forEach { children[it] = ArrayList() }
        alive.forEach { taskId ->
            val parent = edges[taskId]
            if (parent == null) roots.add(taskId) else children.getValue(parent).add(taskId)
        }
        children.values.forEach { it.sort() }

        // 迭代遍历（显式栈）避免深树递归溢出：effective = 自身开关 && 父级有效状态。
        val effective = HashMap<String, Boolean>()
        val stack = ArrayList(roots)
        while (stack.isNotEmpty()) {
            val taskId = stack.removeAt(stack.lastIndex)
            val parent = edges[taskId]
            val parentEffective = if (parent == null) true else effective[parent] ?: true
            effective[taskId] = branchEnabledOf(state, taskId) && parentEffective
            children.getValue(taskId).forEach { stack.add(it) }
        }

        val infos = HashMap<String, TreeInfo>()
        alive.forEach { taskId ->
            val parentStatus = when {
                rejected.containsKey(taskId) -> rejected[taskId]
                edges.containsKey(taskId) -> ParentStatus.OK
                else -> null
            }
            var done = 0
            var total = 0
            // 进度只汇总启用的直接子项：关闭的完整子任务不进分母。
            for (child in children.getValue(taskId)) {
                if (effective[child] != true) continue
                total += 1
                if (state.text(EntityType.TASK, child, Fields.STATUS) == "done") done += 1
            }
            // 清单步骤各计一项，按 `__subtask:<id>:done` 计完成。
            for (stepId in state.elements(EntityType.TASK, taskId, Fields.SUBTASK)) {
                total += 1
                if (state.bool(EntityType.TASK, taskId, Fields.subtaskDone(stepId))) done += 1
            }
            val order = state.number(EntityType.TASK, taskId, Fields.ORDER, 0.0)
            infos[taskId] = TreeInfo(
                parentId = edges[taskId],
                parentStatus = parentStatus,
                branchEnabled = branchEnabledOf(state, taskId),
                effectiveEnabled = effective[taskId] ?: true,
                branchOrder = state.number(EntityType.TASK, taskId, Fields.BRANCH_ORDER, order),
                progressDone = done,
                progressTotal = total,
            )
        }
        return infos
    }

    /** 返回有效父边与无效原因；无效原因键为子任务 ID。 */
    private fun resolveParentEdges(
        state: MergeState,
        alive: List<String>,
        taskWorkspace: Map<String, String?>,
        workspaceId: String,
    ): Pair<MutableMap<String, String>, MutableMap<String, String>> {
        val aliveSet = alive.toHashSet()
        val edges = HashMap<String, String>()
        val rejected = HashMap<String, String>()
        for (taskId in alive) {
            val parent = parentRefOf(state, taskId) ?: continue
            if (parent == taskId) {
                rejected[taskId] = ParentStatus.SELF
                continue
            }
            if (parent !in aliveSet) {
                rejected[taskId] = when {
                    state.deleted(EntityType.TASK, parent) -> ParentStatus.TOMBSTONED
                    isForeignWorkspace(taskWorkspace[parent], workspaceId) ->
                        ParentStatus.CROSS_WORKSPACE
                    else -> ParentStatus.MISSING
                }
                continue
            }
            if (isForeignWorkspace(taskWorkspace[parent], workspaceId)) {
                rejected[taskId] = ParentStatus.CROSS_WORKSPACE
                continue
            }
            edges[taskId] = parent
        }
        return edges to rejected
    }

    /** 归属未知（null）按旧数据放行，不算跨工作区。 */
    private fun isForeignWorkspace(owner: String?, workspaceId: String): Boolean =
        owner != null && owner != workspaceId

    /** 原始父引用：只接受非空字符串，与 Python `_parent_ref` 的类型收敛对齐。 */
    private fun parentRefOf(state: MergeState, taskId: String): String? {
        val value = state.raw(EntityType.TASK, taskId, Fields.PARENT_TASK_ID) as? JsonPrimitive
            ?: return null
        if (!value.isString) return null
        return value.content.takeIf { it.isNotEmpty() }
    }

    /** 父字段写入键；缺失单元格时排最前（防御用，正常不可达）。 */
    private fun parentOrderKey(state: MergeState, taskId: String): FieldWriteKey =
        state.fieldWriteKey(EntityType.TASK, taskId, Fields.PARENT_TASK_ID)
            ?: FieldWriteKey(0L, 0L, "", "")

    /** 按子任务 ID 升序确定性地找出一个环；返回环上的子任务 ID。 */
    private fun findCycle(edges: Map<String, String>): List<String>? {
        val finished = HashSet<String>()
        for (start in edges.keys.sorted()) {
            if (start in finished) continue
            val path = ArrayList<String>()
            val position = HashMap<String, Int>()
            var node: String? = start
            while (node != null && edges.containsKey(node) && node !in finished) {
                val seen = position[node]
                if (seen != null) return path.subList(seen, path.size).toList()
                position[node] = path.size
                path.add(node)
                node = edges[node]
            }
            finished.addAll(path)
        }
        return null
    }

    /** 节点自身开关，缺省视为启用（旧数据无需补写 op）。 */
    private fun branchEnabledOf(state: MergeState, taskId: String): Boolean {
        // 显式写 null 与字段缺失同义：旧数据按启用处理，不补写 op。
        val raw = state.raw(EntityType.TASK, taskId, Fields.BRANCH_ENABLED)
        if (raw == null || raw is JsonNull) return true
        return state.bool(EntityType.TASK, taskId, Fields.BRANCH_ENABLED)
    }

    /** 任务归属工作区：先看分类标签，再看清单，最后兼容兜底清单。 */
    private fun taskWorkspaceOf(
        state: MergeState,
        taskId: String,
        listWorkspace: Map<String, String>,
        workspaceId: String,
    ): String? {
        for (tagId in state.elements(EntityType.TASK, taskId, Fields.TAG)) {
            listWorkspace[tagId]?.let { return it }
        }
        val listId = state.text(EntityType.TASK, taskId, Fields.LIST_ID).orEmpty()
        listWorkspace[listId]?.let { return it }
        if (TodoListIds.isFallback(listId, workspaceId)) return workspaceId
        if (listId.endsWith(TodoListIds.ALL_SUFFIX)) {
            return listId.dropLast(TodoListIds.ALL_SUFFIX.length)
        }
        return null
    }
}
