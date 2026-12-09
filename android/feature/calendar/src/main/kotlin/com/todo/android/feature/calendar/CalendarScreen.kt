package com.todo.android.feature.calendar

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.todo.android.core.designsystem.EmptyState
import com.todo.android.core.designsystem.LunarDatePickerDialog
import com.todo.android.core.designsystem.SectionTitle
import com.todo.android.core.designsystem.TaskRow
import com.todo.android.core.designsystem.TimeText
import com.todo.android.core.designsystem.TodoTheme
import com.todo.android.core.designsystem.Tokens
import com.todo.android.core.domain.ScopeFilter
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import java.time.ZoneId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop

/** 左右滑的范围：今天前后各 180 天，共 361 页。 */
private const val SWIPE_RANGE_DAYS = 180

@Composable
fun CalendarScreen(
    onOpenDetail: (String) -> Unit,
    scopeFilter: Flow<ScopeFilter?>,
    modifier: Modifier = Modifier,
    viewModel: CalendarViewModel = viewModel(),
) {
    val states = remember(viewModel, scopeFilter) { viewModel.observeState(scopeFilter) }
    val state by states.collectAsStateWithLifecycle(initialValue = viewModel.initialState)
    val colors = TodoTheme.colors
    val nowMs = TimeText.now()
    // 下拉展开月视图需要知道「当前页列表是否在顶部」。
    // pager 每页有自己的滚动状态，所以这里用共享标记：当前页的列表把 canScrollBackward 写出来。
    var atListTop by remember { mutableStateOf(true) }
    // 长按任务 → 改期（移动端用日期选择器代替桌面端拖拽）
    var rescheduleTarget by remember { mutableStateOf<com.todo.android.core.domain.TaskItem?>(null) }

    // 左右滑翻日期：与设置页、待办页同一套机制 —— 拖动时页面跟手位移，
    // 松手按滑动速度吸附到相邻页，而不是攒位移过阈值后瞬间跳变。
    // 页数是有限滑窗：只渲染今天前后各 180 天，避免无限页面。
    val today = remember { viewModel.todayDate() }
    val pageCount = SWIPE_RANGE_DAYS * 2 + 1
    // 页码 → 日期。用 today 做锚点，避免每次重组都重新取时钟。
    fun dateOfPage(page: Int): LocalDate = today.plusDays((page - SWIPE_RANGE_DAYS).toLong())
    fun pageOf(date: LocalDate): Int =
        SWIPE_RANGE_DAYS + ChronoUnit.DAYS.between(today, date).toInt()

    // 初始页必须来自当前选中日，不能用固定中点。
    //
    // 原来写的是 initialPage = SWIPE_RANGE_DAYS（等于「今天」）。切到别的 tab 再回来时
    // Composable 重建、pager 回到「今天」，而 ViewModel 里还记着用户上次选的日期，
    // 下面两个 effect 于是分别把对方改回自己那一侧、来回覆盖 —— 这就是日期高亮反复闪动。
    val initialPage = remember { pageOf(state.selectedDate).coerceIn(0, pageCount - 1) }
    val pagerState = rememberPagerState(
        initialPage = initialPage,
        pageCount = { pageCount },
    )

    // 手指滑页 → 把选中日同步过去。
    //
    // 只认 settledPage（手指松开、吸附完成后的稳定页），并跳过首次发射：首帧的 settle 值
    // 是 rememberPagerState 的初始页、不是用户滑动，回写它就会在重建时用「今天」覆盖
    // 用户的选中日。原先用 currentPage，动画途中每经过一页都回写一次，是闪动的直接来源。
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }
            .drop(1)
            .collect { page -> viewModel.selectPageDate(dateOfPage(page)) }
    }

    // 其它入口改了选中日（点周条、点月格、顶部箭头）→ 把 pager 挪到对应页。
    LaunchedEffect(state.selectedDate) {
        val target = pageOf(state.selectedDate)
        if (target in 0 until pageCount && target != pagerState.settledPage) {
            // 用 scrollToPage 而不是 animate：跨多天时 animate 会一路掠过中间页。
            pagerState.scrollToPage(target)
        }
    }


    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.bg)

            .nestedScroll(
                rememberMonthOverscroll(
                    expanded = state.expanded,
                    atTop = atListTop,
                    onExpand = viewModel::toggleExpanded,
                    onCollapse = viewModel::collapse,
                ),
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Rounded.ChevronLeft,
                contentDescription = if (state.expanded) "上一个月" else "上一周",
                tint = colors.text2,
                modifier = Modifier.size(24.dp).clickable {
                    if (state.expanded) viewModel.shiftMonth(-1) else viewModel.shiftWeek(-7)
                },
            )
            Spacer(Modifier.width(12.dp))
            Column(
                modifier = Modifier
                    .clip(RoundedCornerShape(Tokens.Radius.sm))
                    .clickable { viewModel.toggleExpanded() }
                    .padding(vertical = 2.dp, horizontal = 2.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    // 只在「月份真的变了」时播动画：同日翻页（8 日 → 9 日）月份没变，
                    // 标题保持静止；跨月（30 日 → 1 日）才滑入淡入。
                    // 所以 key 取年月，不是日期——之前用日期做 targetState，每翻一天都重播一次。
                    AnimatedContent(
                        targetState = YearMonth.from(state.selectedDate),
                        transitionSpec = {
                            // 按月份先后定方向，不能用标题字符串比较（"12月" < "9月"）。
                            val forward = targetState.isAfter(initialState)
                            (slideInHorizontally { width -> if (forward) width / 3 else -width / 3 } + fadeIn())
                                .togetherWith(
                                    slideOutHorizontally { width -> if (forward) -width / 3 else width / 3 } + fadeOut(),
                                )
                        },
                        label = "monthTitle",
                    ) { month ->
                        Text(
                            // 展开态带年份，收起态只显示月；两种都用动画自己那份月份算，
                            // 否则动画期间旧页也会读到最新月份，等于没动画。
                            text = if (state.expanded) {
                                "${month.year} 年 ${month.monthValue} 月"
                            } else {
                                "${month.monthValue}月"
                            },
                            style = Tokens.Type.pageTitle,
                            color = colors.text,
                        )
                    }
                    Icon(
                        if (state.expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                        contentDescription = if (state.expanded) "收起月视图" else "展开月视图",
                        tint = colors.text3,
                        modifier = Modifier.size(16.dp),
                    )
                }
                if (!state.expanded) {
                    Text("${state.selectedDate.year}", style = Tokens.Type.meta, color = colors.text3)
                }
            }
            val scopeLabel = state.scopeLabel
            if (scopeLabel != null) {
                Text(
                    text = scopeLabel,
                    style = Tokens.Type.chip,
                    color = colors.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.End,
                    modifier = Modifier.weight(1f).padding(start = 8.dp),
                )
            } else {
                Spacer(Modifier.weight(1f))
                ScopePill("今天", !state.allSelected) { viewModel.selectScope(false) }
                Spacer(Modifier.width(6.dp))
                ScopePill("全部", state.allSelected) { viewModel.selectScope(true) }
            }
            Spacer(Modifier.width(8.dp))
            Icon(
                Icons.Rounded.ChevronRight,
                contentDescription = if (state.expanded) "下一个月" else "下一周",
                tint = colors.text2,
                modifier = Modifier.size(24.dp).clickable {
                    if (state.expanded) viewModel.shiftMonth(1) else viewModel.shiftWeek(7)
                },
            )
        }

        AnimatedVisibility(
            visible = state.expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            MonthSection(state = state, onSelect = viewModel::selectFromMonth)
        }

        AnimatedVisibility(visible = !state.expanded, enter = fadeIn(), exit = fadeOut()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                state.days.forEach { day ->
                    DayCell(
                        day = day,
                        selected = day.date == state.selectedDate,
                        modifier = Modifier.weight(1f),
                    ) { viewModel.select(day.date) }
                }
            }
        }

        if (state.overdueCount > 0) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp)
                    .clip(RoundedCornerShape(Tokens.Radius.sm))
                    .background(colors.warning50)
                    .border(1.dp, colors.warning, RoundedCornerShape(Tokens.Radius.sm))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(
                    "${state.overdueCount} 项任务已逾期，建议尽快处理",
                    style = Tokens.Type.chip,
                    color = colors.warningFg,
                )
            }
        }

        SectionTitle(
            // 「全部」范围列出全部任务，标题不能再写选中日。
            text = state.listTitle,
            count = "${state.tasks.size} 项",
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        )

        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
            // 只在切换到相邻页时才预载：日历每页都要算列表，预载太多没必要。
            beyondViewportPageCount = 0,
        ) { page ->
            val pageDate = dateOfPage(page)
            val pageTasks by remember(pageDate, scopeFilter) {
                viewModel.tasksOn(pageDate, scopeFilter)
            }.collectAsStateWithLifecycle(initialValue = emptyList())
            // 每页各自一份滚动状态：翻页回来时不会被上一页的位置带着走。
            val pageListState = rememberLazyListState()
            // 只有当前页有权改 atListTop，否则预载页会把判断搅乱。
            LaunchedEffect(pageListState, page, pagerState.currentPage) {
                if (page == pagerState.currentPage) {
                    snapshotFlow { pageListState.canScrollBackward }.collect { canScrollBack ->
                        atListTop = !canScrollBack
                    }
                }
            }

            LazyColumn(
                state = pageListState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    bottom = 96.dp,
                ),
            ) {
                if (pageTasks.isEmpty()) {
                    // 空态也放进列表里：这样下拉手势仍能拿到嵌套滚动事件。
                    item {
                        EmptyState(
                            title = if (state.allSelected) "还没有任务" else "这一天没有其他任务了",
                        )
                    }
                }
                items(pageTasks, key = { it.id }) { task ->
                    TaskRow(
                        task = task,
                        tagsById = emptyMap(),
                        nowMs = nowMs,
                        onToggle = { },
                        onClick = { onOpenDetail(task.id) },
                        onLongClick = { rescheduleTarget = task },
                    )
                }
            }
        }
    }

    rescheduleTarget?.let { task ->
        LunarDatePickerDialog(
            title = "改期到哪天？",
            initialDate = task.dueAtMs?.let {
                Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate()
            },
            onDismiss = { rescheduleTarget = null },
            onConfirm = { date ->
                viewModel.reschedule(task.id, date)
                rescheduleTarget = null
            },
        )
    }
}

@Composable
private fun DayCell(day: CalendarDay, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val colors = TodoTheme.colors
    // 选中态用颜色动画过渡：翻页时高亮是「滑过去」而不是整块瞬间跳变。
    // 时长取 Tokens.Motion.FAST，与全站悬停/颜色变化同一节奏。
    val highlight by animateColorAsState(
        targetValue = if (selected) colors.primary else androidx.compose.ui.graphics.Color.Transparent,
        animationSpec = tween(Tokens.Motion.FAST),
        label = "dayHighlight",
    )
    val onSelectedColor by animateColorAsState(
        targetValue = if (selected) colors.onPrimary else colors.text3,
        animationSpec = tween(Tokens.Motion.FAST),
        label = "dayMetaColor",
    )
    val dayColor by animateColorAsState(
        targetValue = if (selected) colors.onPrimary else colors.text,
        animationSpec = tween(Tokens.Motion.FAST),
        label = "dayNumberColor",
    )
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(Tokens.Radius.md))
            .background(highlight)
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = TimeText.weekdayShort(day.date),
            style = Tokens.Type.meta,
            color = onSelectedColor,
        )
        Text(
            text = "${day.date.dayOfMonth}",
            style = Tokens.Type.section.copy(fontWeight = FontWeight.SemiBold),
            color = dayColor,
        )
        Box(
            modifier = Modifier
                .size(4.dp)
                .clip(CircleShape)
                .background(
                    when {
                        day.hasOverdue -> if (selected) colors.onPrimary else colors.danger
                        day.count > 0 -> if (selected) colors.onPrimary else colors.primary
                        else -> androidx.compose.ui.graphics.Color.Transparent
                    },
                ),
        )
    }
}

@Composable
private fun ScopePill(label: String, active: Boolean, onClick: () -> Unit) {
    val colors = TodoTheme.colors
    Text(
        text = label,
        style = Tokens.Type.chip,
        color = if (active) colors.onPrimary else colors.text2,
        modifier = Modifier
            .clip(RoundedCornerShape(Tokens.Radius.full))
            .background(if (active) colors.primary else colors.card)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

@Composable
private fun MonthSection(state: CalendarUiState, onSelect: (LocalDate) -> Unit) {
    val colors = TodoTheme.colors
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)) {
        Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp)) {
            listOf("一", "二", "三", "四", "五", "六", "日").forEach { label ->
                Text(
                    text = label,
                    style = Tokens.Type.meta,
                    color = colors.text3,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            state.monthWeeks.forEach { week ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    week.forEach { cell ->
                        MonthDayCell(
                            cell = cell,
                            selected = cell.date == state.selectedDate,
                            modifier = Modifier.weight(1f),
                        ) { onSelect(cell.date) }
                    }
                }
            }
        }
    }
}

@Composable
private fun MonthDayCell(
    cell: MonthCell,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val colors = TodoTheme.colors
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(Tokens.Radius.sm))
            .background(if (selected) colors.primary else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(vertical = 5.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = "${cell.date.dayOfMonth}",
            style = Tokens.Type.section,
            fontWeight = if (cell.isToday && !selected) FontWeight.Bold else FontWeight.Normal,
            color = when {
                selected -> colors.onPrimary
                !cell.inMonth -> colors.text3.copy(alpha = 0.5f)
                cell.isToday -> colors.primary
                else -> colors.text
            },
        )
        Box(
            modifier = Modifier
                .size(4.dp)
                .clip(CircleShape)
                .background(
                    when {
                        cell.hasOverdue -> if (selected) colors.onPrimary else colors.danger
                        cell.count > 0 -> if (selected) colors.onPrimary else colors.primary
                        else -> Color.Transparent
                    },
                ),
        )
    }
}

/**
 * 列表在顶部时继续下拉（>72dp）展开月视图；展开状态下上推（>72dp）收起。
 * 在 `onPreScroll` 里处理并消费掉位移，避免被 overscroll 拉伸效果吞掉。
 */
@Composable
private fun rememberMonthOverscroll(
    expanded: Boolean,
    atTop: Boolean,
    onExpand: () -> Unit,
    onCollapse: () -> Unit,
): NestedScrollConnection {
    val threshold = with(LocalDensity.current) { 72.dp.toPx() }
    val accumulator = remember { mutableFloatStateOf(0f) }
    return remember(expanded, threshold, atTop) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (!expanded) {
                    if (available.y > 0f && atTop) {
                        accumulator.floatValue += available.y
                        if (accumulator.floatValue > threshold) {
                            accumulator.floatValue = 0f
                            onExpand()
                        }
                        return Offset(0f, available.y)
                    }
                    accumulator.floatValue = 0f
                } else {
                    if (available.y < 0f && atTop) {
                        accumulator.floatValue += available.y
                        if (accumulator.floatValue < -threshold) {
                            accumulator.floatValue = 0f
                            onCollapse()
                        }
                        return Offset(0f, available.y)
                    }
                    accumulator.floatValue = 0f
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                accumulator.floatValue = 0f
                return Velocity.Zero
            }
        }
    }
}
