package com.todo.android.feature.calendar

import com.todo.android.core.designsystem.TimeText
import com.todo.android.core.domain.ClosedBranchVisibility
import com.todo.android.core.domain.ScopeFilter
import com.todo.android.core.domain.TaskItem
import com.todo.android.core.domain.TaskScope
import com.todo.android.core.domain.TaskScopeType
import com.todo.android.core.domain.TaskScoping
import com.todo.android.core.domain.WorkspaceProjection
import com.todo.android.core.domain.toTaskScope
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/**
 * 日历页状态计算。
 *
 * 纯函数（时间与时区由调用方注入，不读时钟），便于单测；放在 UI 层是因为用到 java.time。
 *
 * 列表内容按范围区分：
 * - 「今天」与分类/标签筛选：只展示选中那一天的任务（日历是「按天看」的视图）；
 * - 「全部」：展示范围内的全部任务，按截止时间升序，没有截止时间的排在最后。
 *   此时点日期只切换高亮与月份，不再影响列表内容。
 */
object CalendarSnapshot {
    fun build(
        projection: WorkspaceProjection,
        selectedDate: LocalDate,
        today: LocalDate,
        allSelected: Boolean,
        filter: ScopeFilter?,
        nowMs: Long,
        zone: ZoneId,
        showClosed: Boolean = false,
    ): CalendarUiState {
        // 只有在筛选确实生效时才回传它的名字：失效的筛选不能继续显示在标题栏上。
        val applied = appliedFilter(projection, filter)
        val scope = resolveScope(projection, filter, allSelected)
        val scopedAll = TaskScoping.viewTasks(projection.tasks, scope, nowMs)
        // 已关闭分支默认不进日历：周条计数、逾期提示与月网格都读这份过滤结果。
        val scoped = ClosedBranchVisibility.visible(scopedAll, showClosed)
        val weekStart = selectedDate.with(TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY))

        val days = (0..6).map { offset ->
            val date = weekStart.plusDays(offset.toLong())
            val dayTasks = scoped.filter { occupies(it, date, zone) }
            CalendarDay(
                date = date,
                count = dayTasks.count { !it.done },
                hasOverdue = dayTasks.any { task ->
                    !task.done && (task.dueAtMs ?: Long.MAX_VALUE) < nowMs
                },
                isToday = date == today,
            )
        }

        val showAll = scope.type == TaskScopeType.ALL
        val listed = tasksOn(
            projection = projection,
            date = selectedDate,
            allSelected = allSelected,
            filter = filter,
            nowMs = nowMs,
            zone = zone,
            showClosed = showClosed,
        )

        val overdue = scoped.count { task ->
            val due = task.dueAtMs
            !task.done && due != null && due < nowMs
        }

        val month = YearMonth.from(selectedDate)
        return CalendarUiState(
            weekStart = weekStart,
            selectedDate = selectedDate,
            days = days,
            tasks = listed,
            overdueCount = overdue,
            allSelected = allSelected && applied == null,
            tagName = applied?.takeIf { it.kind == TaskScopeType.TAG }
                ?.let { projection.tagById(it.id)?.name },
            categoryName = applied?.takeIf { it.kind == TaskScopeType.LIST }
                ?.let { projection.tagById(it.id)?.name },
            listTitle = if (showAll) "全部任务" else TimeText.dayTitle(selectedDate),
            expanded = false,
            monthLabel = "${month.year} 年 ${month.monthValue} 月",
            monthWeeks = MonthGrid.build(
                month = month,
                tasks = scoped,
                nowMs = nowMs,
                today = today,
                zone = zone,
            ),
            showClosed = showClosed,
            closedCount = ClosedBranchVisibility.closedCount(scopedAll),
        )
    }

    /**
     * 某一天要展示的任务列表。
     *
     * 抽成独立函数是给横向翻页用的：pager 每页只关心自己那天，
     * 不必为了拿到列表而重建整份快照（周条、月网格都不需要）。
     */
    fun tasksOn(
        projection: WorkspaceProjection,
        date: LocalDate,
        allSelected: Boolean,
        filter: ScopeFilter?,
        nowMs: Long,
        zone: ZoneId,
        showClosed: Boolean = false,
    ): List<TaskItem> {
        val scope = resolveScope(projection, filter, allSelected)
        val scoped = ClosedBranchVisibility.visible(
            TaskScoping.viewTasks(projection.tasks, scope, nowMs),
            showClosed,
        )
        return if (scope.type == TaskScopeType.ALL) {
            // 全部范围：不按选中日裁剪，否则「全部」与「今天」看起来完全一样。
            scoped.sortedWith(
                compareBy<TaskItem> { it.dueAtMs ?: Long.MAX_VALUE }.thenBy { it.order }.thenBy { it.id },
            )
        } else {
            scoped.filter { occupies(it, date, zone) }
                .sortedBy { it.dueAtMs ?: Long.MAX_VALUE }
        }
    }

    /**
     * 筛选是否真的生效：工作区要匹配，分类要是业务分类，标签要是可见标签。
     * 任一条件不满足就当没筛选——否则切走工作区后界面还挂着旧分类名。
     */
    private fun appliedFilter(projection: WorkspaceProjection, filter: ScopeFilter?): ScopeFilter? {
        val candidate = filter?.takeIf { it.workspaceId == projection.activeWorkspaceId } ?: return null
        val item = projection.tagById(candidate.id) ?: return null
        val ok = when (candidate.kind) {
            TaskScopeType.LIST -> item.kind == "category"
            TaskScopeType.TAG -> item.kind == "tag" && item.showInSidebar == true
            else -> false
        }
        return if (ok) candidate else null
    }

    /** 范围解析：分类/标签筛选优先于「今天/全部」开关；失效时回落「今天」。 */
    private fun resolveScope(
        projection: WorkspaceProjection,
        filter: ScopeFilter?,
        allSelected: Boolean,
    ): TaskScope =
        appliedFilter(projection, filter)?.toTaskScope()
            ?: if (allSelected) TaskScope.All else TaskScope.Today

    fun dueDate(task: TaskItem, zone: ZoneId): LocalDate? =
        task.dueAtMs?.let { toDate(it, zone) }

    /**
     * 任务的起始日。
     *
     * 优先用 `startAt`；老数据没有开始时间时回落到创建时间（新建任务本来就把两者
     * 写成同一时刻）。两者都缺失（创建时间也是 0）时返回 null，交给 [spanOf] 退化处理。
     */
    fun startDate(task: TaskItem, zone: ZoneId): LocalDate? =
        (task.startAtMs ?: task.createdAtMs.takeIf { it > 0L })?.let { toDate(it, zone) }

    /**
     * 任务在日历上占据的日期区间（闭区间）。
     *
     * 一个任务从开始日到截止日之间的每一天都算它「在办」，不是只在截止日出现。
     * 没有截止时间时区间收缩成开始那一天 —— 否则它会无限延伸、把整个日历占满。
     * 只有截止时间的历史数据保持原行为，落在截止日。
     */
    fun spanOf(task: TaskItem, zone: ZoneId): ClosedRange<LocalDate>? {
        val start = startDate(task, zone)
        val due = dueDate(task, zone)
        return when {
            start != null && due != null -> minOf(start, due)..maxOf(start, due)
            due != null -> due..due
            start != null -> start..start
            else -> null
        }
    }

    /** 任务是否归属于 [date]；没有时间的任务无法归日，返回 false。 */
    fun occupies(task: TaskItem, date: LocalDate, zone: ZoneId): Boolean =
        spanOf(task, zone)?.let { date in it } ?: false

    private fun toDate(ms: Long, zone: ZoneId): LocalDate =
        Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()

    /**
     * 改期只写 `due_at`，保留原 HH:mm；没有截止时间时落 09:00（与 Windows 端一致）。
     */
    fun rescheduleIso(task: TaskItem, date: LocalDate, zone: ZoneId): String {
        val time = task.dueAtMs
            ?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalTime() }
            ?: LocalTime.of(9, 0)
        return date.atTime(time.hour, time.minute)
            .atZone(zone)
            .toOffsetDateTime()
            .format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME)
    }
}
