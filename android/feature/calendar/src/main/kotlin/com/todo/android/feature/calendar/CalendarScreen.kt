package com.todo.android.feature.calendar

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.todo.android.core.designsystem.EmptyState
import com.todo.android.core.designsystem.ClosedBranchesToggle
import com.todo.android.core.designsystem.LunarDatePickerDialog
import com.todo.android.core.designsystem.SectionTitle
import com.todo.android.core.designsystem.TaskRow
import com.todo.android.core.designsystem.TimeText
import com.todo.android.core.designsystem.TodoTheme
import com.todo.android.core.designsystem.Tokens
import com.todo.android.core.designsystem.PagerMotion
import com.todo.android.core.designsystem.PagerSlideMotion
import com.todo.android.core.designsystem.positionInGroup
import com.todo.android.core.designsystem.selectionEmphasis
import com.todo.android.core.domain.ClosedBranchVisibility
import com.todo.android.core.domain.ScopeFilter
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop

/** 左右滑的范围：今天前后各 180 天，共 361 页。 */
private const val SWIPE_RANGE_DAYS = 180

/** 月视图格子固定高度：底板要按行列算位置，高度必须可知。 */
private val MonthCellHeight = 38.dp
private val MonthStatusBarWidth = 18.dp
private val MonthStatusBarHeight = 3.dp


/** 一次翻月需要的垂直拖动距离：太短会误触，太长又拖不动。 */
private val MonthSwipeThreshold = 48.dp

/**
 * 月视图上的手势仲裁，优先级固定：上下滑翻月 → 左右滑翻日 → 点击选中那天。
 * 三样都不够阈值时什么都不做。
 *
 * 必须由同一段指针逻辑裁决。之前只有竖直专用版本（detectVerticalDragGestures），
 * 它要等「垂直方向的 touch slop」，斜着滑或先横后竖就一直等不到 —— 表现就是
 * 「有时候滑不动」。这里换成任意方向的 detectDragGestures，松手再按主轴判方向。
 */
private fun Modifier.monthGestures(
    enabled: Boolean,
    onShiftMonth: (Int) -> Unit,
    onShiftDay: (Int) -> Unit,
): Modifier {
    if (!enabled) return this
    return pointerInput(Unit) {
        val threshold = MonthSwipeThreshold.toPx()
        var dx = 0f
        var dy = 0f
        detectDragGestures(
            onDragStart = { dx = 0f; dy = 0f },
            onDragCancel = { dx = 0f; dy = 0f },
            onDragEnd = {
                // 方向判定在 MonthGrid.resolveGesture 里，纯函数、有单测。
                when (MonthGrid.resolveGesture(dx, dy, threshold)) {
                    MonthGesture.NextMonth -> onShiftMonth(1)
                    MonthGesture.PrevMonth -> onShiftMonth(-1)
                    MonthGesture.NextDay -> onShiftDay(1)
                    MonthGesture.PrevDay -> onShiftDay(-1)
                    // 主轴不明确或没到阈值：什么都不做，不退化成点击。
                    MonthGesture.None -> Unit
                }
                dx = 0f; dy = 0f
            },
        ) { _, drag ->
            dx += drag.x
            dy += drag.y
        }
    }
}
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

    // 月视图面板的展开进度：0 = 收起（只显示周条），1 = 完全展开（月网格铺满）。
    // 拖动时直接写这个值（跟手），松手后动画补齐；顶栏箭头等外部入口改 expanded 时，
    // 由下面的 effect 把进度推过去 —— 两条入口共用同一个视觉量，不会各走各的。
    val panelProgress = remember { mutableFloatStateOf(if (state.expanded) 1f else 0f) }
    LaunchedEffect(state.expanded) {
        val target = if (state.expanded) 1f else 0f
        if (panelProgress.floatValue != target) {
            animate(
                initialValue = panelProgress.floatValue,
                targetValue = target,
                animationSpec = tween(Tokens.Motion.SLOW, easing = FastOutSlowInEasing),
            ) { value, _ ->
                panelProgress.floatValue = value
            }
        }
    }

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
    // 连续页码不在这里读：它拖动时每帧都变，读到屏幕顶层会把整棵子树拖进每帧重组。
    // 需要跟手的只有周条（见 WeekStrip），读取下放到那里。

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
            // 相邻一天动画滑过去（方向感）；跨多天直接跳，否则 animate 会一路掠过中间页，
            // 每页都要现算列表，既卡顿又看不出中间那些天。跳转时高亮仍由 pagerSelection
            // 平滑插值，所以看起来是「高亮滑到新位置」，不是闪。
            if (abs(target - pagerState.settledPage) <= 1) {
                pagerState.animateScrollToPage(target, animationSpec = PagerMotion)
            } else {
                pagerState.scrollToPage(target)
            }
        }
    }


    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.bg)

            .nestedScroll(
                rememberMonthPanelDrag(
                    atTop = atListTop,
                    progress = panelProgress,
                    onSettle = { expanded ->
                        if (expanded) viewModel.expand() else viewModel.collapse()
                    },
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
                            (slideInHorizontally(PagerSlideMotion) { width ->
                                if (forward) width / 3 else -width / 3
                            } + fadeIn(PagerMotion))
                                .togetherWith(
                                    slideOutHorizontally(PagerSlideMotion) { width ->
                                        if (forward) -width / 3 else width / 3
                                    } + fadeOut(PagerMotion),
                                )
                        },
                        label = "monthTitle",
                    ) { month ->
                        Text(
                            // 收起态和展开态都排成「月」+ 下方「年」两行，两种状态的高度和宽度
                            // 完全一致，切换时顶栏不会跳；展开多出来的只是下面的月网格。
                            text = "${month.monthValue}月",
                            style = Tokens.Type.pageTitle,
                            color = colors.text,
                        )
                    }
                    Icon(
                        Icons.Rounded.KeyboardArrowDown,
                        contentDescription = if (state.expanded) "收起月视图" else "展开月视图",
                        tint = colors.text3,
                        modifier = Modifier
                            .size(16.dp)
                            // 单图标转 180°，比上、下两个图元直接互换更连贯。
                            .rotate(
                                animateFloatAsState(
                                    targetValue = if (state.expanded) 180f else 0f,
                                    animationSpec = tween(Tokens.Motion.PAGER),
                                    label = "monthArrow",
                                ).value,
                            ),
                    )
                }
                Text("${state.selectedDate.year}", style = Tokens.Type.meta, color = colors.text3)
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

        // 月视图面板始终参与组合，只按展开进度占用高度：下拉时面板从顶栏下方逐步露出，
        // 内容仍按完整高度绘制、超出部分裁掉。这样不会出现「拖了没反应、到阈值突然弹出」。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                // 面板必须画在周条上面。Column 里后声明的子项绘制在上层，周条排在面板
                // 之后，不提升层级的话展开中的月网格会被周条压着 —— 就是「垫在下面」的观感。
                .zIndex(1f)
                .clipToBounds()
                .partialHeight { panelProgress.floatValue }
                // 跟着进度淡入，与周条的淡出交叉。缺了这一层时面板一露头就是全不透明，
                // 和下面还没收完的周条硬叠在一起，中间态就会同时看到两份日期。
                .graphicsLayer { alpha = panelProgress.floatValue }
                // 完全展开后这块区域归月视图自己的手势：上下滑翻月、左右滑翻日、点击选日。
                // 收起和展开中不挂，免得和外层的「下拉展开 / 上推收起」抢同一片触摸区。
                .then(
                    if (state.expanded) {
                        Modifier.monthGestures(
                            enabled = true,
                            onShiftMonth = { viewModel.shiftMonth(it.toLong()) },
                            onShiftDay = { viewModel.shiftDay(it.toLong()) },
                        )
                    } else {
                        Modifier
                    },
                ),
        ) {
            MonthSection(state = state, pagerState = pagerState, today = today, onSelect = viewModel::selectFromMonth)
        }

        // 周条同步让位：高度收缩 + 淡出，展开完成后不再占位。
        // 淡出比收缩快一倍，进度过半时周条已经看不见 —— 否则它会一直留着一层
        // 半透明的残影，和上面正在淡入的月网格叠成两份日期。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clipToBounds()
                .partialHeight { 1f - panelProgress.floatValue }
                .graphicsLayer { alpha = (1f - panelProgress.floatValue * 2f).coerceIn(0f, 1f) },
        ) {
            WeekStrip(
                days = state.days,
                pagerState = pagerState,
                // pager 的页号是「绝对天数」，周条只需要「周内第几格」：减去本周周一的页号。
                weekStartPage = state.days.firstOrNull()?.let { day -> pageOf(day.date).toFloat() },
                onSelect = viewModel::select,
            )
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

        // 「显示已关闭分支」：默认隐藏；打开后关闭分支的任务以半透明 + 徽标出现。
        ClosedBranchesToggle(
            showClosed = state.showClosed,
            closedCount = state.closedCount,
            onToggle = viewModel::toggleShowClosed,
            modifier = Modifier.padding(horizontal = 16.dp),
        )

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
                        // 已关闭分支的任务在开关打开时半透明 + 挂徽标：看得见，但不与常规任务混淆。
                        modifier = Modifier.alpha(
                            ClosedBranchVisibility.contentAlpha(task, state.showClosed),
                        ),
                        showClosedBadge = ClosedBranchVisibility.showBadge(task, state.showClosed),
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

/**
 * 一周七天的日期条。
 *
 * 高亮不是「每个格子各自判断是否选中」，而是一块按连续格位定位的底板：
 * 拖动翻页时底板跟着手指连续移动，点选或跳转时底板滑到目标格。
 * 原先的做法是每格自己比 selected 布尔值再加颜色动画，只能在两格之间淡入淡出 ——
 * 看起来像「闪一下」；而且拖动途中布尔值不更新，高亮完全不动（不跟手）。
 */
@Composable
private fun WeekStrip(
    days: List<CalendarDay>,
    pagerState: PagerState,
    weekStartPage: Float?,
    onSelect: (LocalDate) -> Unit,
) {
    val colors = TodoTheme.colors
    val gap = 4.dp
    val density = LocalDensity.current
    val gapPx = with(density) { gap.toPx() }
    val radiusPx = with(density) { Tokens.Radius.md.toPx() }
    val count = days.size.coerceAtLeast(1)
    val startPage = weekStartPage ?: 0f

    // 高亮位置（单位是格）。跨周时它也必须连续：周日(6) 切到下周周一(0) 时，
    // 底板横穿整条从右端滑到左端；反向则从左端滑到右端。
    // 时长固定取 PAGER，所以跨度越大滑得越快，用户不必为此多等。
    val position = remember {
        Animatable(positionInGroup(pagerState.currentPage.toFloat(), startPage, count))
    }
    LaunchedEffect(pagerState, startPage, count) {
        var last = pagerState.currentPage + pagerState.currentPageOffsetFraction
        snapshotFlow {
            val selection = pagerState.currentPage + pagerState.currentPageOffsetFraction
            Triple(
                selection,
                pagerState.isScrollInProgress,
                positionInGroup(selection, startPage, count),
            )
        }.collect { (selection, scrolling, target) ->
            val jump = abs(selection - last)
            last = selection
            // 拖动跟手；相邻一天平滑（跨周时是横穿整条）；跨多天一次到位。
            if (scrolling || jump > 1.05f) {
                position.snapTo(target)
            } else {
                position.animateTo(target, PagerMotion)
            }
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            // 底板画在 Row 自己的绘制层里：不用撑一个覆盖层，也就没有「量不出格子高度」的问题。
            .drawBehind {
                if (days.isEmpty()) return@drawBehind
                val cellWidth = (size.width - gapPx * (count - 1)) / count
                val index = position.value.coerceIn(0f, (count - 1).toFloat())
                drawRoundRect(
                    color = colors.primary,
                    topLeft = Offset((cellWidth + gapPx) * index, 0f),
                    size = Size(cellWidth, size.height),
                    cornerRadius = CornerRadius(radiusPx),
                )
            },
        horizontalArrangement = Arrangement.spacedBy(gap),
    ) {
        days.forEachIndexed { index, day ->
            DayCell(
                day = day,
                // 0 表示离底板一整格远，1 表示正落在底板上；中间值出现在底板跨格移动的瞬间。
                emphasis = selectionEmphasis(index, position.value),
                modifier = Modifier.weight(1f),
            ) { onSelect(day.date) }
        }
    }
}
@Composable
private fun DayCell(day: CalendarDay, emphasis: Float, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val colors = TodoTheme.colors
    // 底色由 WeekStrip 的底板统一画，这里只按「离底板多近」插值文字与圆点颜色，
    // 于是高亮移动时文字颜色是连续过渡，不会整块跳。
    val weekdayColor = lerp(colors.text3, colors.onPrimary, emphasis)
    val dayColor = lerp(colors.text, colors.onPrimary, emphasis)
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(Tokens.Radius.md))
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = TimeText.weekdayShort(day.date),
            style = Tokens.Type.meta,
            color = weekdayColor,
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
                        day.hasOverdue -> lerp(colors.danger, colors.onPrimary, emphasis)
                        day.count > 0 -> lerp(colors.primary, colors.onPrimary, emphasis)
                        else -> Color.Transparent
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
private fun MonthSection(
    state: CalendarUiState,
    pagerState: PagerState,
    today: LocalDate,
    onSelect: (LocalDate) -> Unit,
) {
    // 跨月时整块网格上下滑动切换：下个月从下方推入、旧月向上退出（往前翻相反）。
    // 月内换日时高亮在格与格之间滑过去 —— 跨行也是这样，不会瞬间跳。
    AnimatedContent(
        targetState = state.monthWeeks,
        contentKey = { weeks -> weeks.firstOrNull()?.firstOrNull()?.let { java.time.YearMonth.from(it.date) } },
        transitionSpec = {
            val forward = if (initialState.isEmpty() || targetState.isEmpty()) {
                true
            } else {
                targetState.first().first().date >= initialState.first().first().date
            }
            // 整块月份替换是大幅位移：用 SLOW 而不是翻页的 PAGER。180ms 滑一整屏太快，
            // 看不清内容从哪来、往哪去，就显得突兀。
            // 只平移，不叠淡入淡出：`date total` 视图里任何交叉淡化都会让日期"虚一下"。
            val slide = tween<IntOffset>(Tokens.Motion.SLOW, easing = FastOutSlowInEasing)
            slideInVertically(slide) { height -> if (forward) height else -height }
                .togetherWith(
                    // 两个月份整块对穿：上一张滑走、下一张补位，就是纵向排布一起滚动的观感。
                    slideOutVertically(slide) { height -> if (forward) -height else height },
                )
        },
        label = "monthGrid",
    ) { weeks ->
        MonthGridBlock(weeks = weeks, pagerState = pagerState, today = today, onSelect = onSelect)
    }
}

@Composable
private fun MonthGridBlock(
    weeks: List<List<MonthCell>>,
    pagerState: PagerState,
    today: LocalDate,
    onSelect: (LocalDate) -> Unit,
) {
    val colors = TodoTheme.colors
    val density = LocalDensity.current
    val gridStart = weeks.firstOrNull()?.firstOrNull()?.date
    val baseOffset = gridStart?.let { ChronoUnit.DAYS.between(it, today).toFloat() } ?: 0f
    // 格坐标换算在 MonthGrid 里（纯函数 + 单元测试）：跨行时在相邻两个整数日之间做二维
    // 线性插值，底板走点到点的斜线，不会滑出网格右边界再跳回行首。
    fun cellAt(dayIndex: Float): Offset =
        MonthGrid.cellAt(dayIndex).let { Offset(it.column, it.row) }
    val initial = baseOffset + (pagerState.currentPage.toFloat() - SWIPE_RANGE_DAYS)
    val position = remember { Animatable(cellAt(initial), Offset.VectorConverter) }
    LaunchedEffect(pagerState, gridStart) {
        var last = pagerState.currentPage + pagerState.currentPageOffsetFraction
        position.snapTo(cellAt(baseOffset + (last - SWIPE_RANGE_DAYS)))
        snapshotFlow {
            (pagerState.currentPage + pagerState.currentPageOffsetFraction) to pagerState.isScrollInProgress
        }.collect { (selection, scrolling) ->
            val jump = abs(selection - last)
            last = selection
            val target = cellAt(baseOffset + (selection - SWIPE_RANGE_DAYS))
            val spec = tween<Offset>(Tokens.Motion.FAST, easing = FastOutSlowInEasing)
            when {
                // 跨多天（点月格里隔几天、换周）：不让底板瞬移，一次斜线滑到位。
                jump > 1.05f -> position.animateTo(target, spec)
                // 同一次跳转里 isScrollInProgress 会翻面。目标没变就不要打断正在跑的动画，
                // 否则动画跑到一半被 snapTo 拽到终点 —— 那一下就是「停止时的顿挫」。
                position.isRunning && position.targetValue == target -> Unit
                // 拖动或翻页动画进行中：逐帧贴合，保持跟手。
                scrolling -> position.snapTo(target)
                // 相邻一天：平滑过渡。
                else -> position.animateTo(target, spec)
            }
        }
    }
    val gapPx = with(density) { 4.dp.toPx() }
    val cellHeightPx = with(density) { MonthCellHeight.toPx() }
    val rowStepPx = with(density) { (MonthCellHeight + 2.dp).toPx() }
    val radiusPx = with(density) { Tokens.Radius.sm.toPx() }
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
        Column(
            modifier = Modifier
                .fillMaxWidth()
                // 高亮是一块实体底板，位置由 (列, 行) 连续坐标直接给出。
                // 跨行时列与行同时过渡，底板走点到点的斜线，不会滑出行末再跳回行首。
                .drawBehind {
                    val cellWidth = (size.width - gapPx * 6) / 7
                    drawRoundRect(
                        color = colors.primary,
                        topLeft = Offset(
                            x = position.value.x * (cellWidth + gapPx),
                            y = position.value.y * rowStepPx,
                        ),
                        size = Size(cellWidth, cellHeightPx),
                        cornerRadius = CornerRadius(radiusPx),
                    )
                },
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            weeks.forEachIndexed { rowIndex, week ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    week.forEachIndexed { colIndex, cell ->
                        MonthDayCell(
                            cell = cell,
                            // 读取下放到格子内部：底板每帧都在移动，若在外层读成 Boolean 传进来，
                            // 42 个日期格会每帧全部重组，落点就是那一下细微顿挫。
                            isLit = {
                                position.value.y.roundToInt() == rowIndex &&
                                    position.value.x.roundToInt() == colIndex
                            },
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
    isLit: () -> Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val colors = TodoTheme.colors
    // 只有「亮/不亮」真的翻面时才重组这一格，动画期间不会把整片网格拖进每帧重组。
    val currentIsLit = rememberUpdatedState(isLit)
    val lit by remember { derivedStateOf { currentIsLit.value() } }
    Column(
        modifier = modifier
            .height(MonthCellHeight)
            .clip(RoundedCornerShape(Tokens.Radius.sm))
            // 点击必须「只观察、不消费」：clickable / detectTapGestures 会在手指移动时
            // 把事件标记为已消费，父级负责翻月翻日的手势就再也收不到未消费的位移，
            // 表现就是「几乎滑不动」。这里只读事件，不动 consumed 标记。
            .observeTap(onTap = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = "${cell.date.dayOfMonth}",
            style = Tokens.Type.section,
            fontWeight = if (cell.isToday && !lit) FontWeight.Bold else FontWeight.Normal,
            color = when {
                lit -> colors.onPrimary
                !cell.inMonth -> colors.text3.copy(alpha = 0.5f)
                cell.isToday -> colors.primary
                else -> colors.text
            },
        )
        Spacer(Modifier.height(3.dp))
        MonthStatusBar(cell = cell, lit = lit)
    }
}

/**
 * 日期下方那条比例色条：按四类任务的数量占比分段着色。
 *
 * 逾期红、明天到期黄、普通未完成绿、已完成灰 —— 一眼能看出这一天是「有活没干」、
 * 「快到期了」还是「已经清空」。高亮态（底板是主色）下整条改成反色，保证看得见。
 */
@Composable
private fun MonthStatusBar(cell: MonthCell, lit: Boolean) {
    val colors = TodoTheme.colors
    val total = cell.overdueCount + cell.dueTomorrowCount + cell.openCount + cell.doneCount
    if (total <= 0) {
        // 空着也要占同样的高度，否则有任务和没任务的行高不一致，网格会抖。
        Spacer(Modifier.height(MonthStatusBarHeight))
        return
    }
    val segments = listOf(
        cell.overdueCount to (if (lit) colors.onPrimary else colors.danger),
        cell.dueTomorrowCount to (if (lit) colors.onPrimary else colors.warning),
        cell.openCount to (if (lit) colors.onPrimary else colors.success),
        cell.doneCount to (if (lit) colors.onPrimary else colors.text3),
    )
    Row(
        modifier = Modifier
            .width(MonthStatusBarWidth)
            .height(MonthStatusBarHeight)
            .clip(RoundedCornerShape(MonthStatusBarHeight / 2)),
    ) {
        segments.forEach { (count, color) ->
            if (count > 0) {
                Box(
                    modifier = Modifier
                        .weight(count.toFloat())
                        .fillMaxHeight()
                        .background(color),
                )
            }
        }
    }
}

/**
 * 只观察、不消费触摸的点击检测。
 *
 * 不能用 clickable 或 detectTapGestures：它们在手指移动时会把事件标记为已消费，
 * 父级的手势检测器（`awaitTouchSlopOrCancellation` 会检查 isConsumed）因此永远等不到
 * 一次干净的拖动 —— 这就是「月历里 95% 的滑动触发不了」的直接原因。
 *
 * 代价是这里拿不到任何默认的按下反馈，正好符合「点击月格不要灰底」的要求。
 */
@Composable
private fun Modifier.observeTap(onTap: () -> Unit): Modifier {
    val touchSlop = LocalViewConfiguration.current.touchSlop
    val currentOnTap = rememberUpdatedState(onTap)
    return pointerInput(touchSlop) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            var moved = false
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!moved) {
                    val delta = change.positionChange()
                    // 超过 touch slop 就认定这是拖动，交给父级，这里不再算点击。
                    if (abs(delta.x) > touchSlop || abs(delta.y) > touchSlop) moved = true
                }
                if (change.changedToUpIgnoreConsumed()) {
                    if (!moved) currentOnTap.value()
                    break
                }
            }
        }
    }
}

/**
 * 只占用 [progress] 比例的高度，内容仍按完整高度测量和绘制。
 *
 * 用于「下拉展开」的月视图面板：面板高度随手指连续变化，下方内容一起被推开。
 * 超出部分由调用方的 `clipToBounds()` 裁掉，所以不需要预先知道面板有多高。
 */
private fun Modifier.partialHeight(progress: () -> Float): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints.copy(minHeight = 0))
    val revealed = (placeable.height * progress().coerceIn(0f, 1f)).roundToInt()
    layout(placeable.width, revealed) {
        placeable.placeRelative(0, 0)
    }
}

/**
 * 下拉 / 上推手势驱动月视图面板的展开进度。
 *
 * 旧实现只是把位移累加起来、超过 72dp 调一次 onExpand，拖动过程中界面毫无变化，
 * 所以感觉突兀。现在位移直接换算成进度，面板跟手露出；松手后按位置和速度补齐到端点。
 */
@Composable
private fun rememberMonthPanelDrag(
    atTop: Boolean,
    progress: MutableFloatState,
    onSettle: (Boolean) -> Unit,
): NestedScrollConnection {
    // 拖满整块面板需要的距离。取 200dp：比面板实际高度略短，拖起来不费力。
    val travel = with(LocalDensity.current) { 200.dp.toPx() }
    val settle = rememberUpdatedState(onSettle)
    return remember(atTop, travel) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                // 只接手用户拖动；fling 的剩余位移交给列表，否则松手瞬间进度会跳。
                if (!atTop || source != NestedScrollSource.UserInput) return Offset.Zero
                val current = progress.floatValue
                if (current <= 0f && available.y < 0f) return Offset.Zero
                if (current >= 1f && available.y > 0f) return Offset.Zero
                val next = (current + available.y / travel).coerceIn(0f, 1f)
                progress.floatValue = next
                return Offset(0f, (next - current) * travel)
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                val current = progress.floatValue
                if (current <= 0f || current >= 1f) return Velocity.Zero
                // 甩得够快就顺着方向补到底，否则按过半与否决定，避免「差一点却弹回去」。
                val expand = when {
                    available.y > 800f -> true
                    available.y < -800f -> false
                    else -> current >= 0.5f
                }
                animate(
                    initialValue = current,
                    targetValue = if (expand) 1f else 0f,
                    animationSpec = tween(Tokens.Motion.SLOW, easing = FastOutSlowInEasing),
                ) { value, _ ->
                    progress.floatValue = value
                }
                settle.value(expand)
                return Velocity.Zero
            }
        }
    }
}
