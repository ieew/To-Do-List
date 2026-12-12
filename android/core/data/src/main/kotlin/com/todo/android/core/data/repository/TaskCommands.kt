package com.todo.android.core.data.repository

import com.todo.android.core.data.time.IsoTime
import com.todo.android.core.data.settings.TaskViewModes
import com.todo.android.core.domain.BranchChild
import com.todo.android.core.domain.BranchMove
import com.todo.android.core.domain.BranchOrderPlan
import com.todo.android.core.domain.BranchOrdering
import com.todo.android.core.domain.DomainError
import com.todo.android.core.domain.EntityType
import com.todo.android.core.domain.Fields
import com.todo.android.core.domain.HlcClock
import com.todo.android.core.domain.Op
import com.todo.android.core.domain.OpOperation
import com.todo.android.core.domain.OpSource
import com.todo.android.core.domain.TodoListIds
import com.todo.android.core.domain.WorkspaceProjection
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * 业务写操作的唯一装配点：所有 op 都经 [OpRepository.appendOps] 写入同一事务。
 * feature 层不自己生成 op_id，也不在 UI 里推进 HLC。
 */
@Singleton
class TaskCommands @Inject constructor(
    private val repository: OpRepository,
    private val wallClock: WallClock,
) {
    suspend fun createTask(
        workspaceId: String,
        listId: String,
        title: String,
        startAtIso: String,
        dueAtIso: String,
        priority: String = "mid",
        source: OpSource = OpSource.HUMAN,
        model: String? = null,
        remindAtIso: String? = null,
        categoryIds: List<String> = emptyList(),
        tagIds: List<String> = emptyList(),
        /** 直接在某个复杂任务下创建完整子任务；null 表示顶层任务。 */
        parentTaskId: String? = null,
        /** 在父任务详情中的位置；null 表示回退到任务自己的 order。 */
        branchOrder: Double? = null,
    ): String = createTaskWithOps(
        workspaceId = workspaceId,
        listId = listId,
        title = title,
        startAtIso = startAtIso,
        dueAtIso = dueAtIso,
        priority = priority,
        source = source,
        model = model,
        remindAtIso = remindAtIso,
        categoryIds = categoryIds,
        tagIds = tagIds,
        parentTaskId = parentTaskId,
        branchOrder = branchOrder,
    ).first

    /**
     * 同 [createTask]，额外返回本次写入的 opId：
     * AI 批量写入后需要能一次性定位/撤销这批 op。
     */
    suspend fun createTaskWithOps(
        workspaceId: String,
        listId: String,
        title: String,
        startAtIso: String,
        dueAtIso: String,
        priority: String = "mid",
        source: OpSource = OpSource.HUMAN,
        model: String? = null,
        remindAtIso: String? = null,
        categoryIds: List<String> = emptyList(),
        tagIds: List<String> = emptyList(),
        /** 直接在某个复杂任务下创建完整子任务；null 表示顶层任务。 */
        parentTaskId: String? = null,
        /** 在父任务详情中的位置；null 表示回退到任务自己的 order。 */
        branchOrder: Double? = null,
    ): Pair<String, List<String>> {
        val tags = tagIds.distinct()
        if (tags.isNotEmpty()) {
            val projection = requireTagWorkspace(workspaceId, allowEditor = true)
            tags.forEach { requireOrdinaryTag(projection, it) }
        }
        // 创建即挂载：父任务必须已经存在且与当前工作区一致，否则新任务会立刻成为孤儿。
        if (parentTaskId != null) {
            requireTaskParent(requireTaskProjection(workspaceId), parentTaskId)
        }
        val taskId = newId("task")
        val now = wallClock.nowMs()
        // 与服务端约束（|order| <= 1e9）和 Windows 端 next_task_order 保持一致：
        // 用「当前最大 order + 1」，不能拿 epoch 毫秒当 order。
        val order = nextTaskOrder(workspaceId)
        val categories = categoryIds.filter { it.isNotBlank() }.ifEmpty { listOf(listId) }
        val ops = append(workspaceId, source, model) { context ->
            listOfNotNull(
                context.op(taskId, EntityType.TASK, OpOperation.SET, Fields.CREATED, JsonPrimitive(IsoTime.nowIso(now))),
                context.op(taskId, EntityType.TASK, OpOperation.SET, Fields.TITLE, JsonPrimitive(title.trim())),
                context.op(taskId, EntityType.TASK, OpOperation.SET, Fields.LIST_ID, JsonPrimitive(listId)),
                context.op(taskId, EntityType.TASK, OpOperation.SET, Fields.START_AT, JsonPrimitive(startAtIso)),
                context.op(taskId, EntityType.TASK, OpOperation.SET, Fields.DUE_AT, JsonPrimitive(dueAtIso)),
                context.op(taskId, EntityType.TASK, OpOperation.SET, Fields.PRIORITY, JsonPrimitive(priority)),
                context.op(taskId, EntityType.TASK, OpOperation.SET, Fields.ORDER, JsonPrimitive(order)),
                // 父子归属与分支排序是任务属性：与创建同事务写入，避免出现「先有任务、后挂载」的中间态。
                parentTaskId?.let { parent ->
                    context.op(taskId, EntityType.TASK, OpOperation.SET, Fields.PARENT_TASK_ID, JsonPrimitive(parent))
                },
                branchOrder?.let { position ->
                    context.op(taskId, EntityType.TASK, OpOperation.SET, Fields.BRANCH_ORDER, JsonPrimitive(position))
                },
                // 提醒是可选字段：只有用户勾选提醒时才写入 remind_at，未勾选保持 null。
                remindAtIso?.let {
                    context.op(taskId, EntityType.TASK, OpOperation.SET, Fields.REMIND_AT, JsonPrimitive(it))
                },
            ) + (categories + tags).distinct().map { labelId ->
                // 分类与附加标签共用 __tag OR-Set：分类 id 即清单 id。
                context.op(taskId, EntityType.TASK, OpOperation.ADD, Fields.TAG, JsonPrimitive(labelId))
            }
        }
        return taskId to ops.map { it.opId }
    }

    /**
     * 新任务排在末尾：取同工作区已写入 task order 的最大值 + 1。
     * 直接扫 op 而不是读投影，避免投影尚未发出首帧（或清单缺失）时全部回落到 0。
     * 并发创建可能拿到相同值，由 id 作为次级排序键。
     */
    private suspend fun nextTaskOrder(workspaceId: String): Double {
        val max = repository.loadAllOps()
            .asSequence()
            .filter { it.workspaceId == workspaceId && it.entityType == EntityType.TASK && it.field == Fields.ORDER }
            .mapNotNull { (it.value as? JsonPrimitive)?.content?.toDoubleOrNull() }
            // 历史脏数据（早期版本把 epoch 毫秒 ≈1.7e12 当 order）超出服务端上限，
            // 不能作为基准，否则新任务的 order 会继续在超限区间递增。
            .filter { it in -ORDER_LIMIT..ORDER_LIMIT }
            .maxOrNull()
            ?: -1.0
        return max + 1.0
    }

    private companion object {
        /** 与服务端 `|order| <= 1e9` 一致。 */
        const val ORDER_LIMIT = 1_000_000_000.0
        val HEX_COLOR = Regex("#[0-9A-Fa-f]{6}")
    }

    suspend fun updateField(
        taskId: String,
        workspaceId: String,
        field: String,
        value: JsonElement,
        source: OpSource = OpSource.HUMAN,
        model: String? = null,
    ): List<String> =
        write(taskId, workspaceId, EntityType.TASK, OpOperation.SET, field, value, source, model)

    suspend fun setDone(taskId: String, workspaceId: String, done: Boolean): List<String> =
        updateField(taskId, workspaceId, Fields.STATUS, JsonPrimitive(if (done) "done" else "todo"))

    suspend fun setNotes(
        taskId: String,
        workspaceId: String,
        notes: String,
        source: OpSource = OpSource.HUMAN,
        model: String? = null,
    ): List<String> =
        updateField(taskId, workspaceId, Fields.NOTES, JsonPrimitive(notes), source, model)

    suspend fun addTag(
        taskId: String,
        workspaceId: String,
        tagId: String,
        source: OpSource = OpSource.HUMAN,
        model: String? = null,
    ): List<String> =
        write(taskId, workspaceId, EntityType.TASK, OpOperation.ADD, Fields.TAG, JsonPrimitive(tagId), source, model)

    suspend fun removeTag(taskId: String, workspaceId: String, tagId: String): List<String> =
        write(taskId, workspaceId, EntityType.TASK, OpOperation.REMOVE, Fields.TAG, JsonPrimitive(tagId))

    suspend fun addSubtask(
        taskId: String,
        workspaceId: String,
        text: String,
        order: Double,
        source: OpSource = OpSource.HUMAN,
        model: String? = null,
    ): List<String> {
        val subtaskId = newId("sub")
        val ops = append(workspaceId, source, model) { context ->
            listOf(
                context.op(taskId, EntityType.TASK, OpOperation.ADD, Fields.SUBTASK, JsonPrimitive(subtaskId)),
                context.op(taskId, EntityType.TASK, OpOperation.SET, Fields.subtaskText(subtaskId), JsonPrimitive(text.trim())),
                context.op(taskId, EntityType.TASK, OpOperation.SET, Fields.subtaskDone(subtaskId), JsonPrimitive(false)),
                context.op(taskId, EntityType.TASK, OpOperation.SET, Fields.subtaskOrder(subtaskId), JsonPrimitive(order)),
            )
        }
        return ops.map { it.opId }
    }

    suspend fun setSubtaskDone(taskId: String, workspaceId: String, subtaskId: String, done: Boolean): List<String> =
        updateField(taskId, workspaceId, Fields.subtaskDone(subtaskId), JsonPrimitive(done))

    suspend fun deleteSubtask(taskId: String, workspaceId: String, subtaskId: String): List<String> =
        write(taskId, workspaceId, EntityType.TASK, OpOperation.REMOVE, Fields.SUBTASK, JsonPrimitive(subtaskId))

    // ---------------------------------------------------------------------
    // 复杂任务树：归属、启停、提升步骤、删除分支、默认视图
    //
    // 全部沿用「一个本地 op_log 事务 → 投影刷新 → 触发同步」的原路径：
    // 命令本身只负责校验与拼 op，不做网络调用，也不在事务外补写。
    // `recurrence_run_id` 是执行侧保留字段，这里任何命令都不写它。
    // ---------------------------------------------------------------------

    /**
     * 设置或解除父归属。
     *
     * [parentTaskId] 为 null 时写 `parent_task_id = null`——**只**改这一个字段，
     * 任务 ID、原清单、日期、状态、提醒与历史全部保留；已有子树跟随此任务移动。
     */
    suspend fun setParent(taskId: String, workspaceId: String, parentTaskId: String?): List<String> {
        val projection = requireTaskProjection(workspaceId)
        requireTaskInProjection(projection, taskId)
        if (parentTaskId != null) {
            requireTaskParent(projection, parentTaskId)
            // 父子归属必须是无环树：不能挂到自己，也不能挂到自己的后代下面。
            if (parentTaskId == taskId || parentTaskId in descendantIds(projection, taskId)) {
                throw DomainError.Terminal.TaskTreeConflict.parentCycle()
            }
        }
        return write(
            taskId,
            workspaceId,
            EntityType.TASK,
            OpOperation.SET,
            Fields.PARENT_TASK_ID,
            parentTaskId?.let(::JsonPrimitive) ?: JsonNull,
        )
    }

    /**
     * 切换分支开关。
     *
     * 只改节点自己的开关，有效启用状态由投影按祖先链合成；关闭后子树退出活动视图、
     * 进度分母与提醒，但状态和历史保留。
     */
    suspend fun setBranchEnabled(taskId: String, workspaceId: String, enabled: Boolean): List<String> {
        requireTaskInProjection(requireTaskProjection(workspaceId), taskId)
        return write(taskId, workspaceId, EntityType.TASK, OpOperation.SET, Fields.BRANCH_ENABLED, JsonPrimitive(enabled))
    }

    /**
     * 设置任务默认视图（`branch_view_default`）。
     *
     * [view] 只接受 [TaskViewModes.LIST] / [TaskViewModes.GRAPH]；null 表示清除该任务的默认值，
     * 展示时回落到个人全局默认。每用户「上次使用的视图」是个人偏好，不能写进这个共享字段。
     */
    suspend fun setBranchViewDefault(taskId: String, workspaceId: String, view: String?): List<String> {
        if (view != null && view !in TaskViewModes.all) {
            throw DomainError.Terminal.InvalidValue("未知的视图类型：$view")
        }
        requireTaskInProjection(requireTaskProjection(workspaceId), taskId)
        return write(
            taskId,
            workspaceId,
            EntityType.TASK,
            OpOperation.SET,
            Fields.BRANCH_VIEW_DEFAULT,
            view?.let(::JsonPrimitive) ?: JsonNull,
        )
    }

    /**
     * 把清单步骤提升为完整子任务（单事务）。
     *
     * 同一个事务里写入新任务（继承文字、完成状态、位置与父任务的清单/分类）并移除父任务的
     * `__subtask` 元素，中间态不会可见。新任务 ID 由 (父任务, 步骤) 确定性派生，
     * 同一提升命令重试返回原任务 ID。
     */
    suspend fun promoteSubtask(taskId: String, workspaceId: String, subtaskId: String): String {
        val projection = requireTaskProjection(workspaceId)
        val parent = projection.tasks.firstOrNull { it.id == taskId }
            ?: throw DomainError.Terminal.TaskTreeConflict.taskMissing()
        val promotedId = promotedTaskIdOf(taskId, subtaskId)
        // 幂等：上一次提交已经成功（步骤被移除、新任务已存在）时直接返回原任务 ID。
        if (projection.tasks.any { it.id == promotedId }) return promotedId
        // 步骤已经不在父任务的 checklist 里：内容在提交前被改动，交给用户刷新后重试。
        val step = parent.subtasks.firstOrNull { it.id == subtaskId }
            ?: throw DomainError.Terminal.TaskTreeConflict.subtaskChanged()

        val now = wallClock.nowMs()
        val createdIso = IsoTime.nowIso(now)
        val order = nextTaskOrder(workspaceId)
        val categories = parent.categoryIds
        append(workspaceId) { context ->
            buildList {
                add(context.op(promotedId, EntityType.TASK, OpOperation.SET, Fields.CREATED, JsonPrimitive(createdIso)))
                add(
                    context.op(
                        promotedId,
                        EntityType.TASK,
                        OpOperation.SET,
                        Fields.TITLE,
                        JsonPrimitive(step.text.ifBlank { "清单步骤" }),
                    ),
                )
                add(context.op(promotedId, EntityType.TASK, OpOperation.SET, Fields.LIST_ID, JsonPrimitive(parent.listId)))
                // 开始时间必填（日历与「今天」视图都需要区间起点）：沿用父任务，缺失则用创建时刻。
                add(
                    context.op(
                        promotedId,
                        EntityType.TASK,
                        OpOperation.SET,
                        Fields.START_AT,
                        JsonPrimitive(parent.startAt ?: createdIso),
                    ),
                )
                parent.dueAt?.let {
                    add(context.op(promotedId, EntityType.TASK, OpOperation.SET, Fields.DUE_AT, JsonPrimitive(it)))
                }
                add(context.op(promotedId, EntityType.TASK, OpOperation.SET, Fields.PRIORITY, JsonPrimitive(parent.priority)))
                add(context.op(promotedId, EntityType.TASK, OpOperation.SET, Fields.ORDER, JsonPrimitive(order)))
                // 原位置：步骤的 order 成为新任务在父详情中的 branch_order。
                add(context.op(promotedId, EntityType.TASK, OpOperation.SET, Fields.BRANCH_ORDER, JsonPrimitive(step.order)))
                add(
                    context.op(
                        promotedId,
                        EntityType.TASK,
                        OpOperation.SET,
                        Fields.PARENT_TASK_ID,
                        JsonPrimitive(taskId),
                    ),
                )
                add(
                    context.op(
                        promotedId,
                        EntityType.TASK,
                        OpOperation.SET,
                        Fields.STATUS,
                        JsonPrimitive(if (step.done) "done" else "todo"),
                    ),
                )
                // 与父任务同分类，否则升格后的任务会掉到「全部」里、在原清单中消失。
                categories.distinct().forEach { categoryId ->
                    add(context.op(promotedId, EntityType.TASK, OpOperation.ADD, Fields.TAG, JsonPrimitive(categoryId)))
                }
                add(context.op(taskId, EntityType.TASK, OpOperation.REMOVE, Fields.SUBTASK, JsonPrimitive(subtaskId)))
            }
        }
        return promotedId
    }

    /**
     * 删除分支。
     *
     * [expectedChildTaskIds] 是提交时看到的直属完整子任务集合：与当前投影不一致说明
     * 另一端已经改动了结构，抛出 [DomainError.Terminal.TaskTreeConflict] 让用户重试，
     * 避免按过期界面删掉意外的子树。
     */
    suspend fun deleteBranch(
        taskId: String,
        workspaceId: String,
        mode: BranchDeleteMode,
        expectedChildTaskIds: Set<String>,
    ): List<String> {
        val projection = requireTaskProjection(workspaceId)
        val task = projection.tasks.firstOrNull { it.id == taskId }
            ?: throw DomainError.Terminal.TaskTreeConflict.taskMissing()
        val children = projection.tasks.filter { it.parentId == taskId }.map { it.id }.toSet()
        if (children != expectedChildTaskIds) {
            throw DomainError.Terminal.TaskTreeConflict.childrenChanged()
        }
        val ops = append(workspaceId) { context ->
            buildList {
                when (mode) {
                    // 只删当前任务：直属完整子任务提升一级，恢复到「当前任务的父任务」下面。
                    // 用有效父 ID 而不是原始引用：原始引用可能已经失效（父任务被删或成环），
                    // 按失效引用重挂会让子任务再次落进一条无效边里。
                    BranchDeleteMode.PromoteChildren -> {
                        children.sorted().forEach { childId ->
                            add(
                                context.op(
                                    childId,
                                    EntityType.TASK,
                                    OpOperation.SET,
                                    Fields.PARENT_TASK_ID,
                                    task.parentId?.let(::JsonPrimitive) ?: JsonNull,
                                ),
                            )
                        }
                        add(context.op(taskId, EntityType.TASK, OpOperation.SET, Fields.DELETED, JsonPrimitive(true)))
                    }

                    // 删整棵分支：当前任务与全部下级任务一起墓碑。
                    BranchDeleteMode.Cascade -> {
                        // 自身也在墓碑集合里：整棵分支一次提交，不留下只有父任务消失的中间态。
                        (descendantIds(projection, taskId) + taskId).sorted().forEach { id ->
                            add(context.op(id, EntityType.TASK, OpOperation.SET, Fields.DELETED, JsonPrimitive(true)))
                        }
                    }
                }
            }
        }
        return ops.map { it.opId }
    }

    /**
     * 父详情里的子项排序（置顶 / 上移 / 下移 / 置底）。
     *
     * 清单步骤写 `__subtask:<id>:order`，完整子任务写 `branch_order`：两者在父详情里
     * 混排，但与各自清单里的 `order` 保持分离。位置取相邻两个兄弟的中间值；
     * 相邻差值不足 [BranchOrdering.MIN_GAP]、落点越界或精度不足时，对**该父节点的
     * 全部直接子项**按 0,1,2… 等距重排（同一事务，见 [append]）。
     *
     * [expectedSiblings] 是提交时界面看到的直接子项顺序（[BranchChild.key] 列表）：
     * 与当前投影不一致说明另一端已经改动了结构，抛出
     * [DomainError.Terminal.TaskTreeConflict.childrenChanged]，让用户刷新后重试，
     * 而不是按过期顺序移动。
     */
    suspend fun moveBranchChild(
        parentTaskId: String,
        workspaceId: String,
        childKey: String,
        move: BranchMove,
        expectedSiblings: List<String>,
    ): List<String> = applyBranchMove(
        parentTaskId = parentTaskId,
        workspaceId = workspaceId,
        childKey = childKey,
        expectedSiblings = expectedSiblings,
        planOf = { children -> BranchOrdering.plan(children, childKey, move) },
    )

    /**
     * 拖拽排序：把 [childKey] 直接放到同一父任务下的全序下标 [targetIndex]。
     *
     * 与按方向移动共用 [applyBranchMove]：同样的结构校验、同样的取中点/整层重排，
     * 因此一次拖拽只提交一批 op、只触发一次同步，不需要连续调用 UP / DOWN。
     * [targetIndex] 是 [BranchOrdering.directChildren] 全序里的下标。
     */
    suspend fun moveBranchChild(
        parentTaskId: String,
        workspaceId: String,
        childKey: String,
        targetIndex: Int,
        expectedSiblings: List<String>,
    ): List<String> = applyBranchMove(
        parentTaskId = parentTaskId,
        workspaceId = workspaceId,
        childKey = childKey,
        expectedSiblings = expectedSiblings,
        planOf = { children -> BranchOrdering.planTo(children, childKey, targetIndex) },
    )

    /**
     * 两个移动入口的共用实现：[planOf] 由调用方给出（按方向或按目标下标），
     * 其余校验与写入完全一致。
     */
    private suspend fun applyBranchMove(
        parentTaskId: String,
        workspaceId: String,
        childKey: String,
        expectedSiblings: List<String>,
        planOf: (List<BranchChild>) -> BranchOrderPlan,
    ): List<String> {
        val projection = requireTaskProjection(workspaceId)
        val parent = projection.tasks.firstOrNull { it.id == parentTaskId }
            ?: throw DomainError.Terminal.TaskTreeConflict.taskMissing()
        val children = BranchOrdering.directChildren(parent, projection.tasks)
        if (children.map { it.key } != expectedSiblings) {
            throw DomainError.Terminal.TaskTreeConflict.childrenChanged()
        }
        if (children.none { it.key == childKey }) {
            throw DomainError.Terminal.TaskTreeConflict.childrenChanged()
        }
        // 已经在边界上（或唯一子项）：不写无意义的 op，也不触发同步。
        val plan = planOf(children)
        if (plan.isEmpty) return emptyList()
        val ops = append(workspaceId) { context ->
            children.mapNotNull { child ->
                val position = plan.orders[child.key] ?: return@mapNotNull null
                when (child) {
                    is BranchChild.Step -> context.op(
                        parentTaskId,
                        EntityType.TASK,
                        OpOperation.SET,
                        Fields.subtaskOrder(child.subtask.id),
                        JsonPrimitive(position),
                    )

                    is BranchChild.Branch -> context.op(
                        child.task.id,
                        EntityType.TASK,
                        OpOperation.SET,
                        Fields.BRANCH_ORDER,
                        JsonPrimitive(position),
                    )
                }
            }
        }
        return ops.map { it.opId }
    }

    /** 删除分支的两种模式，对应设计文档 §1 的两个入口。 */
    sealed class BranchDeleteMode {
        /** 只删当前任务，直属完整子任务提升一级（顶层任务的子任务恢复为独立待办）。 */
        data object PromoteChildren : BranchDeleteMode()

        /** 删除整个分支：当前任务与其全部下级任务一起墓碑。 */
        data object Cascade : BranchDeleteMode()
    }

    /** 读任务所在工作区的投影；工作区不可访问时直接拒绝，不猜。 */
    private suspend fun requireTaskProjection(workspaceId: String): WorkspaceProjection {
        require(workspaceId.isNotBlank()) { "工作区不可访问" }
        return repository.loadWorkspaceProjection(workspaceId)
    }

    private fun requireTaskInProjection(projection: WorkspaceProjection, taskId: String) {
        if (projection.tasks.none { it.id == taskId }) {
            throw DomainError.Terminal.TaskTreeConflict.taskMissing()
        }
    }

    /** 父任务必须存在且与当前工作区一致；跨工作区挂载由投影判定，这里提前拒绝。 */
    private fun requireTaskParent(projection: WorkspaceProjection, parentTaskId: String) {
        requireTaskInProjection(projection, parentTaskId)
    }

    /** 按住有效父边收集全部后代（含间接后代），迭代遍历避免深树递归溢出。 */
    private fun descendantIds(projection: WorkspaceProjection, rootId: String): Set<String> {
        val children = HashMap<String, MutableList<String>>()
        projection.tasks.forEach { task ->
            val parent = task.parentId ?: return@forEach
            children.getOrPut(parent) { ArrayList() }.add(task.id)
        }
        val result = LinkedHashSet<String>()
        val stack = ArrayList(children[rootId].orEmpty())
        while (stack.isNotEmpty()) {
            val id = stack.removeAt(stack.lastIndex)
            if (!result.add(id)) continue
            stack.addAll(children[id].orEmpty())
        }
        return result
    }

    private fun promotedTaskIdOf(parentTaskId: String, subtaskId: String): String =
        "task-" + UUID.nameUUIDFromBytes("$parentTaskId/$subtaskId".toByteArray())
            .toString()
            .replace("-", "")
            .take(12)

    suspend fun renameList(listId: String, workspaceId: String, name: String) {
        val cleanName = cleanListName(name)
        requireCategory(requireListWorkspace(workspaceId, allowEditor = true), listId)
        write(listId, workspaceId, EntityType.LIST, OpOperation.SET, Fields.NAME, JsonPrimitive(cleanName))
    }

    /**
     * 删除分类：被删分类的任务转入兜底清单「全部」，再写墓碑。
     *
     * **有且只有**「失去全部分类」的任务会进入兜底；多分类任务移除被删分类后
     * 若仍有其他分类，`list_id` 跟随首个剩余分类，任务不进入兜底。
     * 返回转入兜底的任务数，供 UI 提示。
     */
    suspend fun deleteList(listId: String, workspaceId: String): Int {
        val projection = requireListWorkspace(workspaceId, allowEditor = false)
        val list = projection.listById(listId)
        require(list != null) { "清单不存在" }
        require(!list.smart) { "智能清单不能删除" }
        require(!list.fallback && !projection.isFallbackListId(listId)) { "兜底清单「全部」不能删除" }
        val affected = projection.tasks.filter { task ->
            task.listId == listId || task.categoryIds.contains(listId)
        }
        val fallbackId = projection.allListId
        val hasFallback = projection.lists.any { it.id == fallbackId }
        var moved = 0
        append(workspaceId) { context ->
            buildList {
                // 兜底清单按需创建：种子不预置，避免三端 DEFAULT_LISTS 不一致。
                if (affected.isNotEmpty() && !hasFallback) {
                    addAll(context.createFallbackListOps(fallbackId, projection.lists.size.toDouble()))
                }
                affected.forEach { task ->
                    if (task.categoryIds.contains(listId)) {
                        add(context.op(task.id, EntityType.TASK, OpOperation.REMOVE, Fields.TAG, JsonPrimitive(listId)))
                    }
                    val remaining = task.categoryIds.filter { it != listId }
                    val target = remaining.firstOrNull() ?: run {
                        moved += 1
                        fallbackId
                    }
                    if (task.listId != target) {
                        add(context.op(task.id, EntityType.TASK, OpOperation.SET, Fields.LIST_ID, JsonPrimitive(target)))
                    }
                }
                add(context.op(listId, EntityType.LIST, OpOperation.SET, Fields.DELETED, JsonPrimitive(true)))
            }
        }
        return moved
    }

    /** 新建分类；角色与 Windows `create_list` 一致，仅 owner 可建。 */
    suspend fun createList(workspaceId: String, name: String, color: String = "#3B82F6"): String {
        val cleanName = cleanListName(name)
        val cleanColor = cleanListColor(color)
        val projection = requireListWorkspace(workspaceId, allowEditor = false)
        val listId = newId("list")
        val order = projection.lists.count { !it.smart }.toDouble()
        val createdIso = IsoTime.nowIso(wallClock.nowMs())
        append(workspaceId) { context ->
            listOf(
                context.op(listId, EntityType.LIST, OpOperation.SET, Fields.CREATED, JsonPrimitive(createdIso)),
                context.op(listId, EntityType.LIST, OpOperation.SET, Fields.WORKSPACE_ID, JsonPrimitive(workspaceId)),
                context.op(listId, EntityType.LIST, OpOperation.SET, Fields.NAME, JsonPrimitive(cleanName)),
                context.op(listId, EntityType.LIST, OpOperation.SET, Fields.COLOR, JsonPrimitive(cleanColor)),
                context.op(listId, EntityType.LIST, OpOperation.SET, Fields.ORDER, JsonPrimitive(order)),
            )
        }
        return listId
    }

    /** 分类配色：与标签一样写 `color` 单字段（分类没有 bg/fg 之分）。 */
    suspend fun setListColor(listId: String, workspaceId: String, color: String) {
        val cleanColor = cleanListColor(color)
        requireCategory(requireListWorkspace(workspaceId, allowEditor = true), listId)
        write(listId, workspaceId, EntityType.LIST, OpOperation.SET, Fields.COLOR, JsonPrimitive(cleanColor))
    }

    private fun cleanListName(name: String): String = name.trim().also {
        require(it.codePointCount(0, it.length) in 1..60) { "分类名称需为 1–60 个字符" }
    }

    private fun cleanListColor(color: String): String = color.trim().also {
        require(it == "transparent" || HEX_COLOR.matches(it)) { "分类颜色须为 #RRGGBB 或 transparent" }
    }

    private suspend fun requireListWorkspace(workspaceId: String, allowEditor: Boolean): WorkspaceProjection {
        val projection = repository.loadWorkspaceProjection(workspaceId)
        require(workspaceId.isNotBlank() && projection.activeWorkspaceId == workspaceId) { "工作区不可访问" }
        val role = projection.members.firstOrNull { it.userId == projection.currentUserId }?.role
        require(role == "owner" || (allowEditor && role == "editor")) { "当前角色没有该操作权限" }
        return projection
    }

    /** 只能操作业务分类：智能清单与兜底清单不参与分类体系。 */
    private fun requireCategory(projection: WorkspaceProjection, listId: String) {
        val list = projection.listById(listId)
        require(list != null && !list.smart && !list.fallback) { "此工作区没有该分类" }
    }

    /** 新建普通标签；同一事务内先写创建记录，再写归属及初始属性。 */
    suspend fun createTag(workspaceId: String, name: String): String {
        val cleanName = cleanTagName(name)
        requireTagWorkspace(workspaceId, allowEditor = false)
        val tagId = newId("tag")
        val createdIso = IsoTime.nowIso(wallClock.nowMs())
        append(workspaceId) { context ->
            context.createTagOps(tagId, createdIso, cleanName, "#EFF6FF", "#2563EB")
        }
        return tagId
    }

    suspend fun renameTag(tagId: String, workspaceId: String, name: String) {
        val cleanName = cleanTagName(name)
        requireOrdinaryTag(requireTagWorkspace(workspaceId, allowEditor = true), tagId)
        write(tagId, workspaceId, EntityType.TAG, OpOperation.SET, Fields.NAME, JsonPrimitive(cleanName))
    }

    suspend fun setTagSidebarVisible(tagId: String, workspaceId: String, visible: Boolean) {
        requireOrdinaryTag(requireTagWorkspace(workspaceId, allowEditor = true), tagId)
        write(tagId, workspaceId, EntityType.TAG, OpOperation.SET, Fields.SHOW_IN_SIDEBAR, JsonPrimitive(visible))
    }

    suspend fun setTagColors(tagId: String, workspaceId: String, bg: String, fg: String) {
        val cleanBg = cleanTagColor(bg)
        val cleanFg = cleanTagColor(fg)
        requireOrdinaryTag(requireTagWorkspace(workspaceId, allowEditor = true), tagId)
        append(workspaceId) { context ->
            listOf(
                context.op(tagId, EntityType.TAG, OpOperation.SET, Fields.BG, JsonPrimitive(cleanBg)),
                context.op(tagId, EntityType.TAG, OpOperation.SET, Fields.FG, JsonPrimitive(cleanFg)),
            )
        }
    }

    /** 只写标签墓碑；保留任务的 OR-Set 关联，标签恢复后可重新显示。 */
    suspend fun deleteTag(tagId: String, workspaceId: String) {
        requireOrdinaryTag(requireTagWorkspace(workspaceId, allowEditor = false), tagId)
        write(tagId, workspaceId, EntityType.TAG, OpOperation.SET, Fields.DELETED, JsonPrimitive(true))
    }

    private fun cleanTagName(name: String): String = name.trim().also {
        require(it.codePointCount(0, it.length) in 1..60) { "标签名称需为 1–60 个字符" }
    }

    private fun cleanTagColor(color: String): String = color.trim().also {
        require(it == "transparent" || HEX_COLOR.matches(it)) { "标签颜色须为 #RRGGBB 或 transparent" }
    }

    private suspend fun requireTagWorkspace(workspaceId: String, allowEditor: Boolean): WorkspaceProjection {
        val projection = repository.loadWorkspaceProjection(workspaceId)
        // 投影找不到请求工作区时会回退。不能拿回退工作区的标签或角色验证本次写入。
        require(workspaceId.isNotBlank() && projection.activeWorkspaceId == workspaceId) { "工作区不可访问" }
        val role = projection.members.firstOrNull { it.userId == projection.currentUserId }?.role
        require(role == "owner" || (allowEditor && role == "editor")) { "当前角色没有该操作权限" }
        return projection
    }

    private fun requireOrdinaryTag(projection: WorkspaceProjection, tagId: String) {
        require(projection.tagById(tagId)?.kind == "tag") { "此工作区没有该普通标签" }
    }

    /** 新建工作区：工作区 + owner membership + 4 清单 + 2 个附加标签。 */
    suspend fun createWorkspace(name: String, userId: String): String {
        val workspaceId = newId("ws")
        val now = wallClock.nowMs()
        val lists = listOf(
            Triple("today", "今天", "#3B82F6"),
            Triple("work", "工作", "#F59E0B"),
            Triple("life", "生活", "#10B981"),
            Triple("study", "学习", "#8B5CF6"),
        )
        // 与 Windows storage::seed_workspace_presets / presetTags() 保持一致。
        val tags = listOf(
            Quad("important", "重要", "#FEF2F2", "#DC2626"),
            Quad("week", "本周", "#FEF3C7", "#B45309"),
        )
        val createdIso = IsoTime.nowIso(now)
        append(workspaceId) { context ->
            buildList {
                add(context.op(workspaceId, EntityType.WORKSPACE, OpOperation.SET, Fields.CREATED, JsonPrimitive(createdIso)))
                add(context.op(workspaceId, EntityType.WORKSPACE, OpOperation.SET, Fields.NAME, JsonPrimitive(name.trim())))
                add(
                    context.op(
                        "$workspaceId:$userId",
                        EntityType.MEMBERSHIP,
                        OpOperation.SET,
                        Fields.ROLE,
                        JsonPrimitive("owner"),
                    ),
                )
                add(context.op(userId, EntityType.USER, OpOperation.SET, Fields.NAME, JsonPrimitive("我")))
                add(context.op(userId, EntityType.USER, OpOperation.SET, Fields.INITIAL, JsonPrimitive("我")))
                add(context.op(userId, EntityType.USER, OpOperation.SET, Fields.COLOR, JsonPrimitive("#3B82F6")))
                lists.forEachIndexed { index, (suffix, listName, color) ->
                    val listId = "$workspaceId-$suffix"
                    add(context.op(listId, EntityType.LIST, OpOperation.SET, Fields.CREATED, JsonPrimitive(createdIso)))
                    add(context.op(listId, EntityType.LIST, OpOperation.SET, Fields.WORKSPACE_ID, JsonPrimitive(workspaceId)))
                    add(context.op(listId, EntityType.LIST, OpOperation.SET, Fields.NAME, JsonPrimitive(listName)))
                    add(context.op(listId, EntityType.LIST, OpOperation.SET, Fields.COLOR, JsonPrimitive(color)))
                    add(context.op(listId, EntityType.LIST, OpOperation.SET, Fields.ORDER, JsonPrimitive(index.toDouble())))
                }
                tags.forEach { tag ->
                    val tagId = "$workspaceId-tag-${tag.suffix}"
                    addAll(context.createTagOps(tagId, createdIso, tag.name, tag.bg, tag.fg))
                }
            }
        }
        repository.setActiveWorkspaceId(workspaceId)
        return workspaceId
    }

    suspend fun renameWorkspace(workspaceId: String, name: String) {
        write(workspaceId, workspaceId, EntityType.WORKSPACE, OpOperation.SET, Fields.NAME, JsonPrimitive(name.trim()))
    }

    suspend fun deleteWorkspace(workspaceId: String) {
        write(workspaceId, workspaceId, EntityType.WORKSPACE, OpOperation.SET, Fields.DELETED, JsonPrimitive(true))
    }

    /** 撤销：追加反向 op，再追加 `__undo_of` 指向被撤销的 op id。 */
    suspend fun undo(
        taskId: String,
        workspaceId: String,
        targetOpId: String,
        field: String,
        operation: OpOperation,
        oldValue: JsonElement?,
        collectionElement: String?,
    ) {
        append(workspaceId) { context ->
            val reverse: Op = when (operation) {
                OpOperation.ADD -> context.op(
                    taskId,
                    EntityType.TASK,
                    OpOperation.REMOVE,
                    field,
                    JsonPrimitive(collectionElement.orEmpty()),
                )

                OpOperation.REMOVE -> context.op(
                    taskId,
                    EntityType.TASK,
                    OpOperation.ADD,
                    field,
                    JsonPrimitive(collectionElement.orEmpty()),
                )

                OpOperation.SET -> context.op(
                    taskId,
                    EntityType.TASK,
                    OpOperation.SET,
                    field,
                    oldValue ?: JsonPrimitive(""),
                )
            }
            listOf(
                reverse,
                context.op(taskId, EntityType.TASK, OpOperation.SET, Fields.UNDO_OF, JsonPrimitive(targetOpId)),
            )
        }
    }

    private suspend fun write(
        entityId: String,
        workspaceId: String,
        entityType: EntityType,
        operation: OpOperation,
        field: String,
        value: JsonElement,
        source: OpSource = OpSource.HUMAN,
        model: String? = null,
    ): List<String> {
        val ops = append(workspaceId, source, model) { context ->
            listOf(context.op(entityId, entityType, operation, field, value))
        }
        return ops.map { it.opId }
    }

    private suspend fun append(
        workspaceId: String,
        source: OpSource = OpSource.HUMAN,
        model: String? = null,
        build: (OpContext) -> List<Op>,
    ): List<Op> {
        val actor = repository.currentUserId()
        val device = repository.deviceId()
        return repository.appendOps(workspaceId) { clock ->
            build(OpContext(actor, device, clock, workspaceId, source, model))
        }
    }

    private class OpContext(
        private val actor: String,
        private val device: String,
        private val clock: HlcClock,
        private val workspaceId: String,
        private val source: OpSource,
        private val model: String?,
    ) {
        fun createTagOps(id: String, createdIso: String, name: String, bg: String, fg: String): List<Op> = listOf(
            op(id, EntityType.TAG, OpOperation.SET, Fields.CREATED, JsonPrimitive(createdIso)),
            op(id, EntityType.TAG, OpOperation.SET, Fields.WORKSPACE_ID, JsonPrimitive(workspaceId)),
            op(id, EntityType.TAG, OpOperation.SET, Fields.NAME, JsonPrimitive(name)),
            op(id, EntityType.TAG, OpOperation.SET, Fields.BG, JsonPrimitive(bg)),
            op(id, EntityType.TAG, OpOperation.SET, Fields.FG, JsonPrimitive(fg)),
            op(id, EntityType.TAG, OpOperation.SET, Fields.SHOW_IN_SIDEBAR, JsonPrimitive(true)),
        )

        /** 兜底清单「全部」的五条创建 op；只在第一次删除分类时写入。 */
        fun createFallbackListOps(id: String, order: Double): List<Op> {
            // 领域层不读物理时钟：复用本事务发号器上的物理时间。
            val createdIso = IsoTime.nowIso(clock.last().physicalMs)
            return listOf(
                op(id, EntityType.LIST, OpOperation.SET, Fields.CREATED, JsonPrimitive(createdIso)),
                op(id, EntityType.LIST, OpOperation.SET, Fields.WORKSPACE_ID, JsonPrimitive(workspaceId)),
                op(id, EntityType.LIST, OpOperation.SET, Fields.NAME, JsonPrimitive(TodoListIds.FALLBACK_NAME)),
                op(id, EntityType.LIST, OpOperation.SET, Fields.COLOR, JsonPrimitive(TodoListIds.FALLBACK_COLOR)),
                op(id, EntityType.LIST, OpOperation.SET, Fields.ORDER, JsonPrimitive(order)),
            )
        }

        fun op(
            entityId: String,
            entityType: EntityType,
            operation: OpOperation,
            field: String,
            value: JsonElement,
        ): Op = Op(
            opId = "op-${UUID.randomUUID().toString().replace("-", "").take(16)}",
            workspaceId = workspaceId,
            entityType = entityType,
            entityId = entityId,
            actorId = actor,
            deviceId = device,
            operation = operation,
            field = field,
            value = value,
            hlc = clock.next(),
            source = source,
            model = model,
        )
    }

    private data class Quad(val suffix: String, val name: String, val bg: String, val fg: String)

    private fun newId(prefix: String): String = "$prefix-${UUID.randomUUID().toString().replace("-", "").take(12)}"
}
