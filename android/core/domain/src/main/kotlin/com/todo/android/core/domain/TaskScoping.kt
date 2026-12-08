package com.todo.android.core.domain

import java.util.TimeZone

/**
 * 视图范围与分组（与 `docs/task-time-and-scope-model.md` 对齐）：
 * - 今天 = 已开始任务（`startAtMs` 为空或 <= now）；全部 = 不按开始时间过滤；
 * - 分组只看开始时间：已开始→今天，未开始→即将到来，另加已完成；
 * - 已完成按范围保留最近若干自然日：今天=3 天、清单/标签=7 天、全部=全部历史；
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

/**
 * 跨页共享的「按分类或标签筛选」描述：清单页设置它，日历与统计页跟随。
 * 只承载一条筛选（分类与标签互斥），与清单页单值 `scope` 模型一致。
 */
data class ScopeFilter(
    val workspaceId: String,
    val kind: TaskScopeType,
    val id: String,
) {
    init {
        require(kind == TaskScopeType.LIST || kind == TaskScopeType.TAG) {
            "ScopeFilter 只支持 LIST 或 TAG"
        }
    }
}

/** 把跨页筛选描述翻译成范围；`null` 表示未筛选，由调用方决定回落「今天」还是「全部」。 */
fun ScopeFilter?.toTaskScope(): TaskScope? = when (this?.kind) {
    TaskScopeType.LIST -> TaskScope(TaskScopeType.LIST, listId = id)
    TaskScopeType.TAG -> TaskScope(TaskScopeType.TAG, tagId = id)
    else -> null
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

    /**
     * 本地时区在 `nowMs` 时刻的 UTC 偏移（毫秒），只读取时区设置、不读取时钟。
     *
     * **这是领域层唯一允许接触环境的出口，且只能由调用方显式调用。**
     * 早先它被写成下面几个函数的默认参数，调用方不传就隐式读设备时区，
     * 使这些纯函数产生环境依赖 —— 同一份数据在不同时区的设备上会算出不同的「今天」。
     */
    fun localOffsetMs(nowMs: Long): Long = TimeZone.getDefault().getOffset(nowMs).toLong()

    /** 时间戳是否落在 `nowMs` 所在的本地日期；null 视为不在今天。 */
    fun isSameLocalDay(
        ms: Long?,
        nowMs: Long,
        offsetMs: Long,
    ): Boolean {
        if (ms == null) return false
        val day = (ms + offsetMs) / MILLIS_PER_DAY
        val today = (nowMs + offsetMs) / MILLIS_PER_DAY
        return day == today
    }

    /**
     * 时间戳是否落在本地时区的最近 `days` 个自然日内（今天、昨天……）。
     * 例如 days=3 收录今天、昨天、前天的完成记录；null 或未来时间返回 false。
     */
    fun isWithinLocalDays(
        ms: Long?,
        nowMs: Long,
        days: Int,
        offsetMs: Long,
    ): Boolean {
        if (ms == null) return false
        val day = (ms + offsetMs) / MILLIS_PER_DAY
        val today = (nowMs + offsetMs) / MILLIS_PER_DAY
        val diff = day - today
        return diff <= 0 && diff > -days
    }

    /** 已完成分组的时间窗口：今天=3 天、清单/标签=7 天、全部与搜索=不限（null）。 */
    fun completedWindowDays(type: TaskScopeType): Int? = when (type) {
        TaskScopeType.TODAY -> 3
        TaskScopeType.LIST, TaskScopeType.TAG -> 7
        TaskScopeType.ALL, TaskScopeType.SEARCH -> null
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
            TaskScopeType.TAG -> task.tagIds.contains(scope.tagId)
            TaskScopeType.SEARCH -> {
                val query = scope.query.trim()
                query.isEmpty() || task.title.contains(query, ignoreCase = true) ||
                    task.notes.contains(query, ignoreCase = true)
            }
        }
    }

    /**
     * 分组。`offsetMs` 必须由调用方传入（通常是 `localOffsetMs(nowMs)`），
     * 不设默认值是为了让环境依赖在调用点可见。
     */
    fun group(
        tasks: List<TaskItem>,
        nowMs: Long,
        scopeType: TaskScopeType = TaskScopeType.TODAY,
        offsetMs: Long,
    ): TaskGroups {
        val active = tasks.filterNot { it.done }
        val windowDays = completedWindowDays(scopeType)
        return TaskGroups(
            today = active.filter { hasStarted(it.startAtMs, nowMs) },
            upcoming = active.filterNot { hasStarted(it.startAtMs, nowMs) },
            // 已完成按窗口收敛（今天 3 天 / 清单、标签 7 天 / 全部不限），
            // 组内按完成时间倒序，最新完成的排最前。
            completed = tasks
                .filter {
                    it.done &&
                        (windowDays == null || isWithinLocalDays(it.completedAtMs, nowMs, windowDays, offsetMs))
                }
                .sortedByDescending { it.completedAtMs ?: Long.MIN_VALUE },
        )
    }

    /** 今日进度：今天未完成 / （今天未完成 + 今天完成）；昨天的完成不进今日进度。 */
    fun todayProgress(tasks: List<TaskItem>, nowMs: Long, offsetMs: Long): Pair<Int, Int> {
        val todayActive = tasks.filterNot { it.done }.count { hasStarted(it.startAtMs, nowMs) }
        val todayDone = tasks.count { it.done && isSameLocalDay(it.completedAtMs, nowMs, offsetMs) }
        return todayDone to (todayActive + todayDone)
    }

    fun calendarTasks(tasks: List<TaskItem>, scope: TaskScope, nowMs: Long): List<TaskItem> =
        viewTasks(tasks, scope, nowMs).filter { it.dueAtMs != null }
}
