package com.todo.android.feature.stats

import androidx.lifecycle.ViewModel
import com.todo.android.core.data.ProjectionHolder
import com.todo.android.core.designsystem.TimeText
import com.todo.android.core.domain.OpSource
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
    val tagName: String? = null,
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
)

@HiltViewModel
class StatsViewModel @Inject constructor(
    private val projectionHolder: ProjectionHolder,
) : ViewModel() {
    private val zone: ZoneId get() = ZoneId.systemDefault()
    private val range = MutableStateFlow(StatsRange.WEEK)

    val initialState: StatsUiState get() = StatsUiState(range = range.value)

    /** [selectedTag] 携带工作区和标签 ID；按当前投影重新查找，避免沿用旧工作区或已隐藏的标签。 */
    fun observeState(selectedTag: Flow<Pair<String, String>?>): Flow<StatsUiState> = combine(
        projectionHolder.projection,
        range,
        selectedTag,
    ) { projection, selectedRange, tagSelection ->
        StatsSnapshot.build(projection, selectedRange, tagSelection, TimeText.now(), zone)
    }

    fun selectRange(value: StatsRange) {
        range.value = value
    }
}

internal object StatsSnapshot {
    fun build(
        projection: WorkspaceProjection,
        selectedRange: StatsRange,
        tagSelection: Pair<String, String>?,
        now: Long,
        zone: ZoneId,
    ): StatsUiState {
        val tag = tagSelection?.let { (workspaceId, tagId) ->
            if (workspaceId != projection.activeWorkspaceId) null
            else projection.tagById(tagId)?.takeIf { it.kind == "tag" && it.showInSidebar == true }
        }
        val scope = tag?.let { TaskScope(TaskScopeType.TAG, tagId = it.id) } ?: TaskScope.All
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val tasks = tasksInRange(TaskScoping.viewTasks(projection.tasks, scope, now), selectedRange, today, zone)
        val completed = tasks.count { it.done }
        val active = tasks.count { !it.done }
        val overdue = tasks.count { task ->
            val due = task.dueAtMs
            !task.done && due != null && due < now
        }
        val aiCreated = tasks.count { it.source == OpSource.AI }
        val total = tasks.size
        val percent = if (total == 0) 0 else completed * 100 / total

        val lists = projection.lists.map { list ->
            ListDistribution(
                name = list.name,
                count = tasks.count { it.listId == list.id },
                color = list.color,
            )
        }.filter { it.count > 0 }

        val trend = lastSevenDays(tasks, today, zone)

        return StatsUiState(
            range = selectedRange,
            tagName = tag?.name,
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
