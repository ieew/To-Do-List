package com.todo.android.core.domain

/**
 * 父详情里合并展示的直接子项：清单步骤与完整子任务共用一个排序键。
 *
 * 顺序是全序 `(position, kind, id)`：位置相同时清单步骤排在完整子任务之前，
 * 再以稳定 ID 打破平局。三端（Android / Windows / 服务端）必须得到同一顺序，
 * 所以排序规则只能活在这里，界面与命令都复用它。
 */
sealed interface BranchChild {
    /** 稳定键：命令用它定位子项，界面用它做并发结构校验。 */
    val key: String

    /** 排序位置：步骤用 `__subtask:<id>:order`，任务用 `branch_order`。 */
    val position: Double

    /** 同位置时的类型次序，见 [Companion.KIND_STEP]。 */
    val kindRank: Int

    data class Step(val ownerTaskId: String, val subtask: SubtaskItem) : BranchChild {
        override val key: String get() = "step:$ownerTaskId:${subtask.id}"
        override val position: Double get() = subtask.order
        override val kindRank: Int get() = KIND_STEP
    }

    data class Branch(val task: TaskItem) : BranchChild {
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

/** 父详情里的移动目标。 */
enum class BranchMove {
    TOP,
    UP,
    DOWN,
    BOTTOM,
}

/**
 * 一次移动的写入计划。
 *
 * [orders] 是 `key → 新位置`：通常只含被移动的那一项；精度不足时含该父节点的
 * 全部直接子项（此时 [rescaled] 为 true，按 0,1,2… 等距重排）。
 */
data class BranchOrderPlan(
    val orders: Map<String, Double> = emptyMap(),
    val rescaled: Boolean = false,
) {
    val isEmpty: Boolean get() = orders.isEmpty()
}

/**
 * 子项排序的纯计算：取相邻中间值，精度不足时整层等距重排。
 *
 * 不读物理时钟、不碰存储：命令把投影传进来，界面把同一份投影传进来，
 * 两边算出的顺序因此一致。
 */
object BranchOrdering {
    /** 相邻位置的差小于该值就认为精度不足：继续取中点会不可靠。 */
    const val MIN_GAP = 1e-6

    /** 与服务端 `|order| <= 1e9` 对齐；越界同样触发重排。 */
    const val POSITION_LIMIT = 1_000_000_000.0

    /**
     * 直接子项的合并全序。
     *
     * [tasks] 必须是当前工作区的全部存活任务：只把有效父边指向 [parent] 的任务
     * 当子项，失效边（墓碑 / 跨工作区 / 成环）不参与排序。
     */
    fun directChildren(parent: TaskItem, tasks: List<TaskItem>): List<BranchChild> {
        val steps = parent.subtasks.map { BranchChild.Step(parent.id, it) }
        val branches = tasks.filter { it.parentId == parent.id }.map(BranchChild::Branch)
        return (steps + branches).sortedWith(
            compareBy({ it.position }, { it.kindRank }, { it.key }),
        )
    }

    /**
     * 计算把 [childKey] 按 [move] 移动后的写入计划。
     *
     * [children] 必须是 [directChildren] 的结果（已按全序排好）。子项不存在、
     * 已经在边界上时返回空计划——命令据此不写无意义的 op。
     */
    fun plan(children: List<BranchChild>, childKey: String, move: BranchMove): BranchOrderPlan {
        if (children.isEmpty()) return BranchOrderPlan()
        val index = children.indexOfFirst { it.key == childKey }
        if (index < 0) return BranchOrderPlan()
        val target = when (move) {
            BranchMove.TOP -> 0
            BranchMove.UP -> (index - 1).coerceAtLeast(0)
            BranchMove.DOWN -> (index + 1).coerceAtMost(children.lastIndex)
            BranchMove.BOTTOM -> children.lastIndex
        }
        return planAt(children, index, target)
    }

    /**
     * 计算把 [childKey] 拖到全序下标 [targetIndex] 后的写入计划。
     *
     * 与 [plan] 共用同一套位置规则（取相邻中间值、精度不足整层重排），
     * 所以一次拖拽只写一批 op，不需要连续调用 UP / DOWN。
     * 目标下标越界时收敛到两端。
     */
    fun planTo(children: List<BranchChild>, childKey: String, targetIndex: Int): BranchOrderPlan {
        if (children.isEmpty()) return BranchOrderPlan()
        val index = children.indexOfFirst { it.key == childKey }
        if (index < 0) return BranchOrderPlan()
        return planAt(children, index, targetIndex.coerceIn(0, children.lastIndex))
    }

    /**
     * [plan] 与 [planTo] 的共用实现：把下标 [index] 的子项插到 [target]。
     * 已经在目标位置（例如唯一子项、或在边界继续往边界外走）时返回空计划。
     */
    private fun planAt(children: List<BranchChild>, index: Int, target: Int): BranchOrderPlan {
        // 已经在目标位置（例如唯一子项、或在边界继续往边界外走）：不写 op。
        if (target == index) return BranchOrderPlan()

        val reordered = children.toMutableList().apply { add(target, removeAt(index)) }
        val prev = reordered.getOrNull(target - 1)
        val next = reordered.getOrNull(target + 1)
        val position = when {
            prev == null && next == null -> 0.0
            // 置顶 / 插到最前：比后一个再小 1。
            prev == null -> next!!.position - 1.0
            // 置底 / 插到最后：比前一个再大 1。
            next == null -> prev.position + 1.0
            else -> midpoint(prev.position, next.position)
        }
        if (position == null || !position.isFinite() || kotlin.math.abs(position) > POSITION_LIMIT) {
            return rescale(reordered)
        }
        return BranchOrderPlan(orders = mapOf(children[index].key to position))
    }

    /** 相邻中间值；差值不足 [MIN_GAP] 时返回 null，交给整层重排。 */
    private fun midpoint(a: Double, b: Double): Double? {
        val gap = b - a
        if (!gap.isFinite() || gap < MIN_GAP) return null
        return a + gap / 2.0
    }

    /** 整层等距重排：按当前全序分配 0,1,2…，之后还能继续插入。 */
    private fun rescale(reordered: List<BranchChild>): BranchOrderPlan =
        BranchOrderPlan(
            orders = reordered.mapIndexed { index, child -> child.key to index.toDouble() }.toMap(),
            rescaled = true,
        )
}
