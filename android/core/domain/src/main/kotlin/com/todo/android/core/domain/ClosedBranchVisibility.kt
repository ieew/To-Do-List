package com.todo.android.core.domain

/**
 * 「显示已关闭分支」的可见性判据与文案（列表、日历、统计共用一份）。
 *
 * 分支被关闭后数据与历史都还在，只是默认不进常规视图：它们不计今日进度、
 * 不出现在日历格子里、也不进统计口径。用户显式打开开关后才显示，并用半透明
 * 表示「这条在已关闭的分支里」。判据与文案集中在这里，三处界面读同一份，
 * 不会出现「一处说隐藏、一处说显示」的分歧。
 *
 * 判据只看 [TaskItem.effectiveEnabled]：它是自身开关与全部祖先开关的合成结果，
 * 所以关闭一个父分支时，整条子树自动算作已关闭，不需要各自判断。
 */
object ClosedBranchVisibility {
    /** 显示已关闭分支时，关闭分支任务的透明度；其它任务始终满不透明。 */
    const val CLOSED_ALPHA = 0.5f

    /**
     * 按开关取舍任务。
     *
     * 开关关闭（默认）时只留下 [TaskItem.effectiveEnabled] 为真的任务；
     * 打开时原样返回，顺序与调用方给的一致（排序由调用方负责）。
     */
    fun visible(tasks: List<TaskItem>, showClosed: Boolean): List<TaskItem> =
        if (showClosed) tasks else tasks.filter { it.effectiveEnabled }

    /** 已关闭分支的任务数（开关文案里的计数）。 */
    fun closedCount(tasks: List<TaskItem>): Int = tasks.count { !it.effectiveEnabled }

    /**
     * 开关文案。没有已关闭分支时明说「没有」，避免用户到处点找不到开关的效果。
     */
    fun toggleLabel(showClosed: Boolean, closedCount: Int): String = when {
        closedCount == 0 -> "没有已关闭分支"
        showClosed -> "隐藏已关闭分支"
        else -> "显示已关闭分支（$closedCount）"
    }

    /** 开关右侧的状态字。 */
    fun stateLabel(showClosed: Boolean): String = if (showClosed) "已显示" else "已隐藏"

    /**
     * 一行的透明度：只在「显示已关闭」模式下把关闭分支的任务调淡。
     *
     * 统计页没有逐行任务，这里只服务于日历与列表等行式视图。
     */
    fun contentAlpha(task: TaskItem, showClosed: Boolean): Float =
        if (showClosed && !task.effectiveEnabled) CLOSED_ALPHA else 1f

    /** 行内是否要挂「已关闭」徽标；与透明度同一判据，避免只有淡色没有说明。 */
    fun showBadge(task: TaskItem, showClosed: Boolean): Boolean =
        showClosed && !task.effectiveEnabled
}
