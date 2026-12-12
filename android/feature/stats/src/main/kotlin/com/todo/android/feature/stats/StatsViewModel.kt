package com.todo.android.feature.stats

import androidx.lifecycle.ViewModel
import com.todo.android.core.data.ProjectionHolder
import com.todo.android.core.designsystem.TimeText
import com.todo.android.core.domain.ClosedBranchVisibility
import com.todo.android.core.domain.OpSource
import com.todo.android.core.domain.ScopeFilter
import com.todo.android.core.domain.TaskItem
import com.todo.android.core.domain.TaskScope
import com.todo.android.core.domain.TaskScopeType
import com.todo.android.core.domain.TaskScoping
import com.todo.android.core.domain.WorkspaceProjection
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine

/**
 * 统计时间范围：按 `due_at` 归属，与 Windows 端 `statsRange` 一致。
 * 没有截止时间的任务只在「全部」范围里出现。
 */
enum class StatsRange(val label: String) {
    TODAY("今天"),
    WEEK("本周"),
    MONTH("本月"),
    LAST30("近 30 天"),
    ALL("全部"),
}

data class ListDistribution(
    val name: String,
    val count: Int,
    val color: String,
)

data class StatsUiState(
    val range: StatsRange = StatsRange.WEEK,
    val scopeLabel: String? = null,
    val scopedTotal: Int = 0,
    val completed: Int = 0,
    val active: Int = 0,
    val overdue: Int = 0,
    val aiCreated: Int = 0,
    val percent: Int = 0,
    val high: Int = 0,
    val mid: Int = 0,
    val low: Int = 0,
    val listDistribution: List<ListDistribution> = emptyList(),
    val lastSevenDays: List<Float> = List(7) { 0f },
    val todayIndex: Int = 6,
    val averagePerDay: String = "0",
    /** 是否把已关闭分支的任务计入统计（默认不计入）。 */
    val showClosed: Boolean = false,
    /** 本范围内被开关挡住的已关闭分支任务数（界面的提示文案用）。 */
    val closedTasks: Int = 0,
)

@HiltViewModel
class StatsViewModel @Inject constructor(
    private val projectionHolder: ProjectionHolder,
) : ViewModel() {
    private val zone: ZoneId get() = ZoneId.systemDefault()
    private val range = MutableStateFlow(StatsRange.WEEK)

    /** 「显示已关闭分支」开关：默认关闭，关闭的分支不进统计口径。 */
    private val showClosedBranches = MutableStateFlow(false)

    val initialState: StatsUiState get() = StatsUiState(range = range.value)

    /** 切换「显示已关闭分支」：只影响统计口径，不改任何数据。 */
    fun toggleShowClosed() {
        showClosedBranches.value = !showClosedBranches.value
    }

    /** [scopeFilter] 与清单页共享；按当前投影重新查找，避免沿用旧工作区或已删除/隐藏的筛选。 */
    fun observeState(scopeFilter: Flow<ScopeFilter?>): Flow<StatsUiState> = combine(
        projectionHolder.projection,
        range,
        scopeFilter,
        showClosedBranches,
    ) { projection, selectedRange, filter, showClosed ->
        StatsSnapshot.build(projection, selectedRange, filter, TimeText.now(), zone, showClosed)
    }

    fun selectRange(value: StatsRange) {
        range.value = value
    }
}

internal object StatsSnapshot {
    fun build(
        projection: WorkspaceProjection,
        selectedRange: StatsRange,
        filter: ScopeFilter?,
        now: Long,
        zone: ZoneId,
        showClosed: Boolean = false,
    ): StatsUiState {
        // 分类与标签共用同一套作用域；筛选失效时回落「全部」，统计页本来就是全量口径。
        val valid: ScopeFilter? = filter?.takeIf { it.workspaceId == projection.activeWorkspaceId }
        val item = valid?.let { projection.tagById(it.id) }
        val isCategory = item?.kind == "category" && valid.kind == TaskScopeType.LIST
        val isTag = item?.kind == "tag" && item.showInSidebar == true && valid.kind == TaskScopeType.TAG
        val scope = when {
            isCategory -> TaskScope(TaskScopeType.LIST, listId = item.id)
            isTag -> TaskScope(TaskScopeType.TAG, tagId = item.id)
            else -> TaskScope.All
        }
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val scopedAll = TaskScoping.viewTasks(projection.tasks, scope, now)
        // 已关闭分支默认不计入：它们不该拉低完成率，也不该出现在分类分布里。
        val tasks = tasksInRange(
            ClosedBranchVisibility.visible(scopedAll, showClosed),
            selectedRange,
            today,
            zone,
        )
        // 本范围内已关闭分支的任务数：它不随开关变化，否则打开后开关会因为「计数为 0」消失，
        // 用户就再也关不回去了。口径与统计范围一致（同样按 `due_at` 裁剪）。
        val closedTasks = ClosedBranchVisibility.closedCount(
            tasksInRange(scopedAll, selectedRange, today, zone),
        )
        val completed = tasks.count { it.done }
        val active = tasks.count { !it.done }
        val overdue = tasks.count { task ->
            val due = task.dueAtMs
            !task.done && due != null && due < now
        }
        val aiCreated = tasks.count { it.source == OpSource.AI }
        val total = tasks.size
        val percent = if (total == 0) 0 else completed * 100 / total

        // 分类是多选关联：按 categoryIds 统计，否则多分类任务会被少算。
        val lists = projection.lists.filterNot { it.smart || it.fallback }.map { list ->
            ListDistribution(
                name = list.name,
                count = tasks.count { it.categoryIds.contains(list.id) },
                color = list.color,
            )
        }.filter { it.count > 0 }

        val trend = lastSevenDays(tasks, today, zone)

        return StatsUiState(
            range = selectedRange,
            scopeLabel = when {
                isCategory -> "分类：${item.name}"
                isTag -> "标签：${item.name}"
                else -> null
            },
            scopedTotal = total,
            completed = completed,
            active = active,
            overdue = overdue,
            aiCreated = aiCreated,
            percent = percent,
            high = tasks.count { it.priority == "high" },
            mid = tasks.count { it.priority == "mid" },
            low = tasks.count { it.priority == "low" },
            listDistribution = lists,
            lastSevenDays = trend,
            todayIndex = 6,
            averagePerDay = String.format("%.1f", trend.sum() / 7f),
            showClosed = showClosed,
            closedTasks = closedTasks,
        )
    }

    /** 按当前范围裁剪任务集合：`ALL` 不过滤，其余按 `due_at` 落在区间内。 */
    private fun tasksInRange(tasks: List<TaskItem>, range: StatsRange, today: LocalDate, zone: ZoneId): List<TaskItem> {
        if (range == StatsRange.ALL) return tasks
        val start = when (range) {
            StatsRange.TODAY -> today
            // 周一为一周起点（中文习惯）
            StatsRange.WEEK -> today.minusDays((today.dayOfWeek.value - 1).toLong())
            StatsRange.MONTH -> today.withDayOfMonth(1)
            StatsRange.LAST30 -> today.minusDays(29)
            StatsRange.ALL -> return tasks
        }
        val end = when (range) {
            StatsRange.TODAY -> today
            StatsRange.WEEK -> start.plusDays(6)
            StatsRange.MONTH -> today.withDayOfMonth(today.lengthOfMonth())
            StatsRange.LAST30 -> today
            StatsRange.ALL -> today
        }
        return tasks.filter { task ->
            val due = task.dueAtMs ?: return@filter false
            val date = Instant.ofEpochMilli(due).atZone(zone).toLocalDate()
            !date.isBefore(start) && !date.isAfter(end)
        }
    }

    private fun lastSevenDays(tasks: List<TaskItem>, today: LocalDate, zone: ZoneId): List<Float> =
        (6 downTo 0).map { offset ->
            val date = today.minusDays(offset.toLong())
            tasks.count { task -> task.done && completedDate(task, zone) == date }.toFloat()
        }

    private fun completedDate(task: TaskItem, zone: ZoneId): LocalDate? =
        task.completedAtMs?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
}
