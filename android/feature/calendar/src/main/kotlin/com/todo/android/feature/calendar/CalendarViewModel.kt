package com.todo.android.feature.calendar

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.todo.android.core.data.ProjectionHolder
import com.todo.android.core.data.repository.TaskCommands
import com.todo.android.core.designsystem.TimeText
import com.todo.android.core.domain.TaskItem
import com.todo.android.core.domain.TaskScope
import com.todo.android.core.domain.TaskScopeType
import com.todo.android.core.domain.TaskScoping
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import javax.inject.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive

data class CalendarUiState(
    val weekStart: LocalDate = LocalDate.now(),
    val selectedDate: LocalDate = LocalDate.now(),
    val days: List<CalendarDay> = emptyList(),
    val tasks: List<TaskItem> = emptyList(),
    val overdueCount: Int = 0,
    val allSelected: Boolean = false,
    val tagName: String? = null,
    /** 月度视图是否展开（下拉手势或点月份标题切换）。 */
    val expanded: Boolean = false,
    val monthLabel: String = "",
    val monthWeeks: List<List<MonthCell>> = emptyList(),
)

data class CalendarDay(
    val date: LocalDate,
    val count: Int,
    val hasOverdue: Boolean,
    val isToday: Boolean,
)

@HiltViewModel
class CalendarViewModel @Inject constructor(
    private val projectionHolder: ProjectionHolder,
    private val commands: TaskCommands,
) : ViewModel() {
    private val zone: ZoneId get() = ZoneId.systemDefault()
    private val today: LocalDate = Instant.ofEpochMilli(TimeText.now()).atZone(zone).toLocalDate()
    private val selected = MutableStateFlow(today)
    private val all = MutableStateFlow(false)
    private val expanded = MutableStateFlow(false)

    val initialState: CalendarUiState
        get() = CalendarUiState(
            selectedDate = selected.value,
            days = emptyWeek(),
            allSelected = all.value,
            expanded = expanded.value,
        )

    /** [selectedTag] 携带工作区和标签 ID；按当前投影重新查找，避免沿用旧工作区或已隐藏的标签。 */
    fun observeState(selectedTag: Flow<Pair<String, String>?>): Flow<CalendarUiState> = combine(
        projectionHolder.projection,
        selected,
        all,
        expanded,
        selectedTag,
    ) { projection, selectedDate, allSelected, isExpanded, tagSelection ->
        val tag = tagSelection?.let { (workspaceId, tagId) ->
            if (workspaceId != projection.activeWorkspaceId) null
            else projection.tagById(tagId)?.takeIf { it.kind == "tag" && it.showInSidebar == true }
        }
        val now = TimeText.now()
        val scope = when {
            tag != null -> TaskScope(TaskScopeType.TAG, tagId = tag.id)
            allSelected -> TaskScope.All
            else -> TaskScope.Today
        }
        val scoped = TaskScoping.viewTasks(projection.tasks, scope, now)
        val weekStart = selectedDate.with(TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY))
        val days = (0..6).map { offset ->
            val date = weekStart.plusDays(offset.toLong())
            val dayTasks = scoped.filter { taskDueDate(it) == date }
            CalendarDay(
                date = date,
                count = dayTasks.count { !it.done },
                hasOverdue = dayTasks.any { task ->
                    val due = taskDueTime(task)
                    !task.done && due < now
                },
                isToday = date == today,
            )
        }
        val dayTasks = scoped
            .filter { taskDueDate(it) == selectedDate }
            .sortedBy { taskDueTime(it) }
        val overdue = scoped.count { task ->
            val due = task.dueAtMs
            !task.done && due != null && due < now
        }
        val month = YearMonth.from(selectedDate)
        CalendarUiState(
            weekStart = weekStart,
            selectedDate = selectedDate,
            days = days,
            tasks = dayTasks,
            overdueCount = overdue,
            allSelected = allSelected,
            tagName = tag?.name,
            expanded = isExpanded,
            monthLabel = "${month.year} 年 ${month.monthValue} 月",
            monthWeeks = MonthGrid.build(
                month = month,
                tasks = scoped,
                nowMs = now,
                today = today,
                zone = zone,
            ),
        )
    }

    fun select(date: LocalDate) {
        selected.value = date
    }

    fun shiftWeek(days: Long) {
        selected.value = selected.value.plusDays(days)
    }

    /** 展开时箭头按月移动，收起时按周移动。 */
    fun shiftMonth(months: Long) {
        selected.value = selected.value.plusMonths(months)
    }

    fun selectScope(allSelected: Boolean) {
        all.value = allSelected
    }

    /**
     * 改期：只写 `due_at`，保留原 HH:mm（无截止时间时落 09:00），与 Windows 端一致。
     */
    fun reschedule(taskId: String, date: LocalDate) {
        val projection = projectionHolder.projection.value
        val task = projection.tasks.firstOrNull { it.id == taskId } ?: return
        val oldDue = task.dueAtMs
        val time = oldDue?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalTime() }
            ?: LocalTime.of(9, 0)
        val iso = date.atTime(time.hour, time.minute)
            .atZone(zone)
            .toOffsetDateTime()
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        viewModelScope.launch {
            runCatching {
                commands.updateField(taskId, projection.activeWorkspaceId, "due_at", JsonPrimitive(iso))
            }
        }
    }

    fun toggleExpanded() {
        expanded.value = !expanded.value
    }

    fun collapse() {
        expanded.value = false
    }

    /** 月视图里点某天：选中并收回周视图。 */
    fun selectFromMonth(date: LocalDate) {
        selected.value = date
        expanded.value = false
    }

    private fun taskDueDate(task: TaskItem): LocalDate? =
        task.dueAtMs?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }

    private fun taskDueTime(task: TaskItem): Long = task.dueAtMs ?: Long.MAX_VALUE

    private fun emptyWeek(): List<CalendarDay> {
        val start = today.with(TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY))
        return (0..6).map { offset ->
            val date = start.plusDays(offset.toLong())
            CalendarDay(date = date, count = 0, hasOverdue = false, isToday = date == today)
        }
    }
}
