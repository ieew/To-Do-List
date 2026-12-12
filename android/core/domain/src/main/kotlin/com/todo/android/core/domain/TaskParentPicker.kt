package com.todo.android.core.domain

/**
 * 新建任务时的「所属任务」候选（纯函数，便于单测）。
 *
 * 投影里只有「活」实体：已删除、已移出工作区的任务根本不会出现在
 * [WorkspaceProjection.tasks] 中，所以这里只需要再排除「不可见」的节点 ——
 * 即自身或某个祖先分支被关闭（`effectiveEnabled == false`）的任务：
 * 挂到一个关闭的分支下，新任务也不会进入活动列表与提醒，用户会以为没建成。
 *
 * 排序固定为「标题，然后 ID」：标题相同的任务保持稳定顺序，候选列表不会在
 * 两次刷新之间跳动。
 */
object TaskParentPicker {
    /**
     * @param tasks 当前工作区的全部任务（投影输出）
     * @param excludeTaskId 需要连同其整棵子树一起排除的任务；新建流程里为 null
     */
    fun candidates(tasks: List<TaskItem>, excludeTaskId: String? = null): List<TaskItem> {
        val excluded = excludeTaskId?.let { subtreeIds(it, tasks) + it }.orEmpty()
        return tasks
            .asSequence()
            .filter { it.effectiveEnabled }
            .filter { it.id !in excluded }
            .sortedWith(compareBy({ it.title }, { it.id }))
            .toList()
    }

    /** 某个任务自己加全部后代的 ID 集合（父引用成环时按已访问集合截断）。 */
    fun subtreeIds(taskId: String, tasks: List<TaskItem>): List<String> {
        val children = tasks.filter { it.parentId != null }.groupBy { it.parentId }
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        val queue = ArrayDeque<String>()
        queue.addLast(taskId)
        seen.add(taskId)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            children[current].orEmpty().forEach { child ->
                if (seen.add(child.id)) {
                    out.add(child.id)
                    queue.addLast(child.id)
                }
            }
        }
        return out
    }

    /**
     * 选中父任务时新任务要落到哪个清单：与父任务同清单。
     *
     * 跨清单的父子归属虽然服务端允许，但列表页按清单分页展示，子任务会出现在
     * 「看不见父任务」的另一页，容易被误认为丢了。这里跟随父任务，界面另有说明。
     */
    fun listIdFor(parent: TaskItem?): String? = parent?.listId

    /** 新任务在父任务直接子项中的位置：排到末尾。 */
    fun branchOrderFor(parent: TaskItem, tasks: List<TaskItem>): Double =
        (tasks.filter { it.parentId == parent.id }.maxOfOrNull { it.branchOrder } ?: 0.0) + 1.0
}
