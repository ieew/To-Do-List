package com.todo.android.feature.detail

import com.todo.android.core.domain.BranchChild
import com.todo.android.core.domain.BranchOrdering
import com.todo.android.core.domain.SubtaskItem
import com.todo.android.core.domain.TaskItem

/**
 * 子任务树的一行：可能是清单步骤，也可能是完整子任务。
 *
 * 两者在父详情里混排，排序键是 `(position, kind, id)`——位置相同的时候
 * 清单步骤排在完整子任务之前（`kind` 固定顺序），再以 ID 打破平局，
 * 保证两端和多次重组得到同一个顺序。
 */
sealed interface TaskChildEntry {
    val key: String
    val position: Double
    val kindRank: Int

    data class Step(val ownerTaskId: String, val subtask: SubtaskItem) : TaskChildEntry {
        override val key: String get() = "step:$ownerTaskId:${subtask.id}"
        override val position: Double get() = subtask.order
        override val kindRank: Int get() = KIND_STEP
    }

    data class Branch(val task: TaskItem) : TaskChildEntry {
        override val key: String get() = "task:${task.id}"
        override val position: Double get() = task.branchOrder
        override val kindRank: Int get() = KIND_TASK
    }

    companion object {
        /** 清单步骤在前。 */
        const val KIND_STEP = 0

        /** 完整子任务在后。 */
        const val KIND_TASK = 1
    }
}

/** 树中带缩进层级的一行；[depth] 从 1 开始（1 = 直接子项）。 */
data class TaskTreeRow(
    val depth: Int,
    val entry: TaskChildEntry,
    val hasChildren: Boolean,
    val collapsed: Boolean,
    /** 节点自身或任一祖先被关闭：绘制成禁用态。 */
    val closed: Boolean,
)

object TaskTreeLayout {
    /**
     * 直接子项的合并顺序：清单步骤与完整子任务按 `(position, kind, id)` 全序排列。
     *
     * [tasks] 必须是当前工作区的全部存活任务（投影给的已经是工作区范围）。
     */
    fun directEntries(parent: TaskItem, tasks: List<TaskItem>): List<TaskChildEntry> {
        // 排序键只定义在 core-domain（命令与界面共用同一份规则），这里只做类型映射。
        return BranchOrdering.directChildren(parent, tasks).map { child ->
            when (child) {
                is BranchChild.Step -> TaskChildEntry.Step(child.ownerTaskId, child.subtask)
                is BranchChild.Branch -> TaskChildEntry.Branch(child.task)
            }
        }
    }

    /** 某个任务是否还有下级（完整子任务或清单步骤）。 */
    fun hasChildren(task: TaskItem, tasks: List<TaskItem>): Boolean =
        task.subtasks.isNotEmpty() || tasks.any { it.parentId == task.id }

    /**
     * 展开成可绘制的行序列（深度优先）。
     *
     * 关闭的分支自身仍然显示（设计文档：关闭后分支仍可查看），只是标成禁用态；
     * 折叠只影响下级是否展开。用显式栈迭代，避免深树递归。
     */
    fun rows(root: TaskItem, tasks: List<TaskItem>, collapsed: Set<String>): List<TaskTreeRow> {
        val out = ArrayList<TaskTreeRow>()
        val visited = HashSet<String>()
        // 显式栈代替递归：深树不会爆栈。压入时反转，弹出顺序即 `(position, kind, id)`。
        val stack = ArrayDeque<TaskTreeRow>()
        fun pushChildren(parent: TaskItem, depth: Int, ancestorClosed: Boolean) {
            directEntries(parent, tasks).asReversed().forEach { entry ->
                stack.addLast(
                    when (entry) {
                        is TaskChildEntry.Step -> TaskTreeRow(
                            depth = depth,
                            entry = entry,
                            hasChildren = false,
                            collapsed = false,
                            // 步骤自己不带启停，跟随祖先的有效状态。
                            closed = ancestorClosed,
                        )

                        is TaskChildEntry.Branch -> {
                            if (!visited.add(entry.task.id)) return@forEach
                            TaskTreeRow(
                                depth = depth,
                                entry = entry,
                                hasChildren = hasChildren(entry.task, tasks),
                                collapsed = entry.task.id in collapsed,
                                closed = ancestorClosed || !entry.task.effectiveEnabled,
                            )
                        }
                    },
                )
            }
        }
        pushChildren(root, depth = 1, ancestorClosed = !root.effectiveEnabled)
        while (stack.isNotEmpty()) {
            val row = stack.removeAt(stack.lastIndex)
            out.add(row)
            val entry = row.entry
            if (entry is TaskChildEntry.Branch && !row.collapsed) {
                pushChildren(entry.task, row.depth + 1, row.closed)
            }
        }
        return out
    }

    /** 从根到该任务的父任务路径（不含自身）；父链无效时只返回能走通的部分。 */
    fun ancestorPath(task: TaskItem, tasks: List<TaskItem>): List<TaskItem> {
        val byId = tasks.associateBy { it.id }
        val path = ArrayList<TaskItem>()
        val seen = HashSet<String>()
        var current = task.parentId?.let(byId::get)
        while (current != null && seen.add(current.id)) {
            path.add(0, current)
            current = current.parentId?.let(byId::get)
        }
        return path
    }

    /** 该任务的整棵子树 ID（不含自身），用于「不能挂到后代下面」的候选过滤。 */
    fun subtreeIds(taskId: String, tasks: List<TaskItem>): Set<String> {
        val byParent = tasks.filter { it.parentId != null }.groupBy { it.parentId }
        val result = LinkedHashSet<String>()
        val stack = ArrayDeque(byParent[taskId].orEmpty())
        while (stack.isNotEmpty()) {
            val id = stack.removeLast().id
            if (result.add(id)) stack.addAll(byParent[id].orEmpty())
        }
        return result
    }

    /** 可作为父任务的任务：同工作区、排除自己与自己的后代。 */
    fun parentCandidates(tasks: List<TaskItem>, taskId: String?): List<TaskItem> {
        val excluded = taskId?.let { subtreeIds(it, tasks) + it }.orEmpty()
        return tasks.filter { it.id !in excluded }.sortedWith(compareBy({ it.title }, { it.id }))
    }

    /** 新子项排到父任务子项末尾：取直接子项位置最大值 + 1。 */
    fun nextPosition(parent: TaskItem, tasks: List<TaskItem>): Double =
        (directEntries(parent, tasks).maxOfOrNull { it.position } ?: 0.0) + 1.0
}
