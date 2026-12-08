package com.todo.android.core.data.repository

import com.todo.android.core.data.time.IsoTime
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
    ): Pair<String, List<String>> {
        val tags = tagIds.distinct()
        if (tags.isNotEmpty()) {
            val projection = requireTagWorkspace(workspaceId, allowEditor = true)
            tags.forEach { requireOrdinaryTag(projection, it) }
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
