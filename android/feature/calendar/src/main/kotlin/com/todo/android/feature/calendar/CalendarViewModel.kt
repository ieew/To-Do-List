package com.todo.android.feature.calendar

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.todo.android.core.data.ProjectionHolder
import com.todo.android.core.data.repository.TaskCommands
import com.todo.android.core.designsystem.TimeText
import com.todo.android.core.domain.ClosedBranchVisibility
import com.todo.android.core.domain.ScopeFilter
import com.todo.android.core.domain.TaskItem
import com.todo.android.core.domain.WorkspaceProjection
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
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
    val categoryName: String? = null,
    /** 列表区标题：「全部」范围显示「全部任务」，其余显示选中日。 */
    val listTitle: String = "",
    /** 月度视图是否展开（下拉手势或点月份标题切换）。 */
    val expanded: Boolean = false,
    val monthLabel: String = "",
    val monthWeeks: List<List<MonthCell>> = emptyList(),
    /** 是否显示已关闭分支（默认关闭：关闭的分支不进日历）。 */
    val showClosed: Boolean = false,
    /** 被开关挡住的已关闭分支任务数（开关文案的计数）。 */
    val closedCount: Int = 0,
) {
    /** 右上的筛选标记：分类或标签二选一。 */
    val scopeLabel: String? get() = categoryName?.let { "分类：$it" } ?: tagName?.let { "标签：$it" }
}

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

    /** 「显示已关闭分支」开关：默认关闭，关闭的分支不进日历。 */
    private val showClosedBranches = MutableStateFlow(false)

    val initialState: CalendarUiState
        get() = CalendarUiState(
            selectedDate = selected.value,
            days = emptyWeek(),
            allSelected = all.value,
            expanded = expanded.value,
            showClosed = showClosedBranches.value,
        )

    /** 切换「显示已关闭分支」：只影响可见性，不改任何数据。 */
    fun toggleShowClosed() {
        showClosedBranches.value = !showClosedBranches.value
    }

    /**
     * [scopeFilter] 与清单页共享：分类或标签筛选，`null` 表示跟随「今天/全部」开关。
     * 按当前投影重新查找，避免沿用旧工作区或已删除的分类/已隐藏的标签。
     */
    fun observeState(scopeFilter: Flow<ScopeFilter?>): Flow<CalendarUiState> = combine(
        // 五个输入先合成一份「数据来源」，再与「显示已关闭分支」开关组合：
        // combine 的类型化重载最多 5 个 flow，嵌套一层比把开关塞进任何一个既有 flow 更清楚。
        combine(
            projectionHolder.projection,
            selected,
            all,
            expanded,
            scopeFilter,
        ) { projection, selectedDate, allSelected, isExpanded, filter ->
            CalendarViewInput(projection, selectedDate, allSelected, isExpanded, filter)
        },
        showClosedBranches,
    ) { input, showClosed ->
        val now = TimeText.now()
        val snapshot = CalendarSnapshot.build(
            projection = input.projection,
            selectedDate = input.selectedDate,
            today = today,
            allSelected = input.allSelected,
            filter = input.filter,
            nowMs = now,
            zone = zone,
            showClosed = showClosed,
        )
        // 展开态由本 ViewModel 掌握，快照只负责数据部分。
        snapshot.copy(expanded = input.expanded)
    }

    fun select(date: LocalDate) {
        selected.value = date
    }

    /**
     * 翻页用：把选中日直接跳到某天（pager 滑到哪页就是哪天）。
     * 与 [shiftDay] 的区别只是入参从「相对位移」变成「绝对日期」。
     */
    fun selectPageDate(date: LocalDate) {
        if (selected.value != date) selected.value = date
    }

    /** 今日，供 pager 计算「今天」在第几页。 */
    fun todayDate(): LocalDate = today

    /**
     * 某一天的任务列表，供 pager 各页独立取数。
     *
     * 用 Flow 而不是直接读当前值：投影变化（本地写入、拉取到远端 op）
     * 必须让正在显示的页跟着刷新，否则翻页后会看到过期内容。
     * 也不重建整份快照——翻页时只有列表内容变，周条与月网格不参与。
     */
    fun tasksOn(date: LocalDate, scopeFilter: Flow<ScopeFilter?>): Flow<List<TaskItem>> = combine(
        projectionHolder.projection,
        all,
        showClosedBranches,
        scopeFilter,
    ) { projection, allSelected, showClosed, filter ->
        CalendarSnapshot.tasksOn(
            projection = projection,
            date = date,
            allSelected = allSelected,
            filter = filter,
            nowMs = TimeText.now(),
            zone = zone,
            showClosed = showClosed,
        )
    }

    /** [observeState] 的中间聚合：把五个数据来源打包，避免超长参数列表。 */
    private data class CalendarViewInput(
        val projection: WorkspaceProjection,
        val selectedDate: LocalDate,
        val allSelected: Boolean,
        val expanded: Boolean,
        val filter: ScopeFilter?,
    )

    fun shiftWeek(days: Long) {
        selected.value = selected.value.plusDays(days)
    }

    /**
     * 日历页左右滑：翻到前一天 / 后一天。
     *
     * 与顶部箭头刻意用不同粒度：箭头在周视图里是按周跳的（一次 7 天），
     * 滑动是逐天浏览——用户左右划通常只想看隔壁那天，不想一下跳一周。
     */
    fun shiftDay(days: Long) {
        selected.value = selected.value.plusDays(days)
    }

    /** 展开时箭头按月移动，收起时按周移动。 */
    fun shiftMonth(months: Long) {
        selected.value = selected.value.plusMonths(months)
    }

    fun selectScope(allSelected: Boolean) {
        all.value = allSelected
    }

    /** 改期：只写 `due_at`，保留原 HH:mm（无截止时间时落 09:00），与 Windows 端一致。 */
    fun reschedule(taskId: String, date: LocalDate) {
        val projection = projectionHolder.projection.value
        val task = projection.tasks.firstOrNull { it.id == taskId } ?: return
        val iso = CalendarSnapshot.rescheduleIso(task, date, zone)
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

    /** 下拉手势补到底时调用：与 [collapse] 对称，避免用 toggle 造成方向翻转。 */
    fun expand() {
        expanded.value = true
    }

    /**
     * 月视图里点某天：只切换选中日期与高亮。
     *
     * 不自动收起月视图 —— 用户点日期往往是在连续比较几天，
     * 收起应当只由顶部标题切换或上滑手势触发。
     */
    fun selectFromMonth(date: LocalDate) {
        selected.value = date
    }

    private fun emptyWeek(): List<CalendarDay> {
        val start = today.with(TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY))
        return (0..6).map { offset ->
            val date = start.plusDays(offset.toLong())
            CalendarDay(date = date, count = 0, hasOverdue = false, isToday = date == today)
        }
    }
}
