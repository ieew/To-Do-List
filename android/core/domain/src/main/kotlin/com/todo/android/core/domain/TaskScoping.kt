package com.todo.android.core.domain

import java.util.TimeZone

/**
 * 视图范围与分组（与 `docs/task-time-and-scope-model.md` 对齐）：
 * - 今天 = 已开始任务（`startAtMs` 为空或 <= now）；全部 = 不按开始时间过滤；
 * - 分组只看开始时间：已开始→今天，未开始→即将到来，另加已完成（只收今天完成的）；
 * - 截止时间不参与分组，只用于行内文案、逾期高亮与日历排布。
 */
enum class TaskScopeType {
    TODAY,
    ALL,
    LIST,
    TAG,
    SEARCH,
}

data class TaskScope(
    val type: TaskScopeType = TaskScopeType.TODAY,
    val listId: String? = null,
    val tagId: String? = null,
    val query: String = "",
) {
    companion object {
        val Today = TaskScope(TaskScopeType.TODAY)
        val All = TaskScope(TaskScopeType.ALL)
    }
}

data class TaskGroups(
    val today: List<TaskItem>,
    val upcoming: List<TaskItem>,
    val completed: List<TaskItem>,
) {
    val todayCount: Int get() = today.size
    val upcomingCount: Int get() = upcoming.size
    val allCount: Int get() = today.size + upcoming.size
}

object TaskScoping {
    private const val MILLIS_PER_DAY = 86_400_000L

    fun hasStarted(startAtMs: Long?, nowMs: Long): Boolean = startAtMs == null || startAtMs <= nowMs

    /** 本地时区在 `nowMs` 时刻的 UTC 偏移（毫秒），只读取时区设置、不读取时钟。 */
    fun localOffsetMs(nowMs: Long): Long = TimeZone.getDefault().getOffset(nowMs).toLong()

    /** 时间戳是否落在 `nowMs` 所在的本地日期；null 视为不在今天。 */
    fun isSameLocalDay(
        ms: Long?,
        nowMs: Long,
        offsetMs: Long = localOffsetMs(nowMs),
    ): Boolean {
        if (ms == null) return false
        val day = (ms + offsetMs) / MILLIS_PER_DAY
        val today = (nowMs + offsetMs) / MILLIS_PER_DAY
        return day == today
    }

    fun viewTasks(
        tasks: List<TaskItem>,
        scope: TaskScope,
        nowMs: Long,
    ): List<TaskItem> = tasks.filter { task ->
        when (scope.type) {
            TaskScopeType.TODAY -> hasStarted(task.startAtMs, nowMs)
            TaskScopeType.ALL -> true
            TaskScopeType.LIST -> task.listId == scope.listId || task.categoryIds.contains(scope.listId)
            TaskScopeType.TAG -> task.tagIds.contains(scope.tagId) || task.categoryIds.contains(scope.tagId)
            TaskScopeType.SEARCH -> {
                val query = scope.query.trim()
                query.isEmpty() || task.title.contains(query, ignoreCase = true) ||
                    task.notes.contains(query, ignoreCase = true)
            }
        }
    }

    fun group(tasks: List<TaskItem>, nowMs: Long): TaskGroups {
        val active = tasks.filterNot { it.done }
        return TaskGroups(
            today = active.filter { hasStarted(it.startAtMs, nowMs) },
            upcoming = active.filterNot { hasStarted(it.startAtMs, nowMs) },
            // 已完成只属于「今天」：昨天及更早完成的任务不再出现在今天的清单里。
            completed = tasks.filter { it.done && isSameLocalDay(it.completedAtMs, nowMs) },
        )
    }

    /** 今日进度：今天未完成 / （今天未完成 + 今天完成）。 */
    fun todayProgress(tasks: List<TaskItem>, nowMs: Long): Pair<Int, Int> {
        val group = group(tasks, nowMs)
        val total = group.today.size + group.completed.size
        return group.completed.size to total
    }

    fun calendarTasks(tasks: List<TaskItem>, scope: TaskScope, nowMs: Long): List<TaskItem> =
        viewTasks(tasks, scope, nowMs).filter { it.dueAtMs != null }
}
