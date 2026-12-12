package com.todo.android.feature.tasks

import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.runtime.collectAsState
import androidx.lifecycle.viewmodel.compose.viewModel
import com.todo.android.core.designsystem.EditDialog
import com.todo.android.core.designsystem.EmptyState
import com.todo.android.core.designsystem.GradientProgress
import com.todo.android.core.designsystem.InlineWarning
import com.todo.android.core.designsystem.QuickAddRow
import com.todo.android.core.designsystem.SectionTitle
import com.todo.android.core.designsystem.SkeletonScreen
import com.todo.android.core.designsystem.StatusBadge
import com.todo.android.core.designsystem.SwipeTaskRow
import com.todo.android.core.designsystem.TodoTheme
import com.todo.android.core.designsystem.TodoToast
import com.todo.android.core.designsystem.PagerMotion
import com.todo.android.core.designsystem.Tokens
import com.todo.android.core.designsystem.TimeText
import com.todo.android.core.domain.TaskItem
import com.todo.android.core.domain.TaskScope
import com.todo.android.core.domain.TaskScoping
import com.todo.android.core.domain.TaskScopeType
import com.todo.android.core.domain.WorkspaceItem
import com.todo.android.core.sync.SyncStatus
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TasksScreen(
    onOpenDetail: (String?) -> Unit,
    onOpenAi: () -> Unit,
    onOpenMembers: (String) -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: TasksViewModel = viewModel(),
    templateViewModel: TemplateInstantiateViewModel = viewModel(),
    onCreateInTag: (String) -> Unit,
) {
    // §4.1：用 collectAsState() 而不是 collectAsStateWithLifecycle()。
    // 后者在 STOPPED 时取消收集，于是「后台期间数据变了、界面状态却停在旧值」，
    // 恢复时因为值没变而不重组——这就是「切回前台不显示、下拉才出现」的根因。
    // 常驻收集的代价只是一次引用赋值（数据本来就在后台变化），换来的是一定不脱钩。
    val state by viewModel.state.collectAsState()
    val templateState by templateViewModel.state.collectAsState()

    // §4.3：resume 时对一次账。正常什么都不做，只在信号漏了时计数 + 补一次重组。
    LifecycleResumeEffect(Unit) {
        viewModel.reconcileUi()
        onPauseOrDispose { }
    }
    var draft by remember { mutableStateOf("") }
    var sheetOpen by remember { mutableStateOf(false) }
    var searchOpen by remember { mutableStateOf(false) }
    var actionTarget by remember(state.projection.activeWorkspaceId) { mutableStateOf<String?>(null) }

    // 管理弹层当前页签；null 表示关闭。页签分「分类」「标签」。
    var manageTab by remember(state.projection.activeWorkspaceId) { mutableStateOf<ManageTab?>(null) }
    // 标签不是平铺的，仍用选择器弹层。
    var tagsOpen by remember(state.projection.activeWorkspaceId) { mutableStateOf(false) }
    // 「从模板新建」底部弹层（协议 19.4）。
    var templateOpen by remember(state.projection.activeWorkspaceId) { mutableStateOf(false) }
    val createTask = {
        // 分类筛选下新建任务直接带上该分类；标签筛选沿用原「在标签里建任务」入口。
        val category = state.selectedCategory?.takeIf { state.scope.type == TaskScopeType.LIST }
        val tag = state.selectedTag?.takeIf { state.scope.type == TaskScopeType.TAG }
        when {
            category != null -> onCreateInTag(category.id)
            tag != null -> onCreateInTag(tag.id)
            else -> onOpenDetail(null)
        }
    }
    val colors = TodoTheme.colors
    val nowMs = TimeText.now()

    LaunchedEffect(state.toast, state.undoTaskId) {
        if (state.toast != null) {
            // 撤销只在 3 秒内可点，过后连提示一起消失。
            delay(if (state.undoTaskId != null) 3_000 else 2_200)
            viewModel.showToast(null)
        }
    }

    // 模板实例化成功：关掉弹层，并把结果提示交给列表页的 toast（用户马上就看得见）。
    LaunchedEffect(templateState.completed) {
        val message = templateState.completed
        if (message != null) {
            templateOpen = false
            viewModel.showToast(message)
            templateViewModel.dismiss()
        }
    }

    Box(modifier = modifier.fillMaxSize().background(colors.bg)) {
        Column(modifier = Modifier.fillMaxSize()) {            TopBar(
                workspace = state.projection.workspaces.firstOrNull { it.id == state.projection.activeWorkspaceId },
                onWorkspaceClick = { sheetOpen = true },
                onSearchClick = { searchOpen = !searchOpen },
                onAiClick = onOpenAi,
            )

            // A17：登录过期是常驻状态，不是一次性 Toast；条数取真实的待推送计数。
            if (state.sync.status == SyncStatus.AUTH_REQUIRED) {
                InlineWarning(
                    text = "登录已过期 · ${state.sync.pendingCount} 条修改待推送，点此重新登录",
                    modifier = Modifier
                        .padding(start = 16.dp, end = 16.dp, top = 4.dp)
                        .clip(RoundedCornerShape(Tokens.Radius.sm))
                        .clickable { onOpenSettings() },
                )
            }

            if (searchOpen || state.search.isNotEmpty()) {
                SearchRow(
                    query = state.search,
                    onQueryChange = viewModel::onSearchChange,
                    onClose = {
                        viewModel.clearSearch()
                        searchOpen = false
                    },
                )
            }

            val options = state.scopeOptions
            val searchMode = state.search.isNotEmpty()
            // 搜索结果不属于任何分类页，搜索时退化成单页。
            val pageCount = if (searchMode) 1 else options.size.coerceAtLeast(1)
            // scope 落在第几页（-1 表示当前 scope 不在选项里）。
            fun pageOf(items: List<ScopeOption>, scope: TaskScope): Int = items.indexOfFirst { option ->
                when (option.scopeType) {
                    TaskScopeType.TODAY -> scope.type == TaskScopeType.TODAY
                    TaskScopeType.ALL -> scope.type == TaskScopeType.ALL
                    TaskScopeType.LIST -> scope.type == TaskScopeType.LIST &&
                        option.listId == scope.listId
                    else -> false
                }
            }
            // 初始页必须落在当前 scope 那一页。
            //
            // 原来 rememberPagerState 没给 initialPage，默认第 0 页（「今天」）。切到别的
            // tab 再回来时 Composable 重建、pager 回到第 0 页，回写逻辑立刻把用户的分类
            // 选择改成「今天」；而另一侧又把 pager 拉回分类页 —— 两边来回覆盖，
            // 就是分类高亮反复闪动。
            val initialPage = remember { pageOf(options, state.scope).coerceIn(0, pageCount - 1) }
            val scopePager = rememberPagerState(initialPage = initialPage, pageCount = { pageCount })
            // 连续页码只在筛选行内部读取（见 ScopeFilterRow）：拖动时它每帧都变，
            // 在这里读会把整个待办页拖进每帧重组，反而是「不跟手」的一大来源。
            val optionsState = rememberUpdatedState(options)

            // 手指滑动 → 切换筛选范围（与设置页的页签手势同一套机制）。
            // 只认 settledPage 并跳过首次发射：首帧的稳定值来自 initialPage，不是用户滑动，
            // 回写它就会在重建时覆盖用户的分类选择。原先用 currentPage，吸附途中每经过
            // 一页都回写一次，是闪动的直接来源。
            LaunchedEffect(scopePager, searchMode) {
                if (searchMode) return@LaunchedEffect
                snapshotFlow { scopePager.settledPage }
                    .drop(1)
                    .collect { page ->
                        optionsState.value.getOrNull(page)?.let(viewModel::selectScopeOption)
                    }
            }

            // 点 chip / 选标签 / 其它入口改了 scope → 把 pager 挪到对应页。
            // 跨页直接跳转而不是 animate：否则 currentPage 会依次经过中间页，高亮来回闪。
            LaunchedEffect(state.scope.type, state.scope.listId, options.size, searchMode) {
                if (searchMode) return@LaunchedEffect
                val target = pageOf(options, state.scope)
                if (target >= 0 && target != scopePager.settledPage) {
                    // 相邻一片动画滑过去（内容和高亮一起动）；跨多片直接跳 —— 否则 animate
                    // 会一路掠过中间页，每页都在现算任务列表。跳转时高亮由 pagerSelection
                    // 插值，看到的是「高亮滑到新位置」而不是瞬切。
                    if (abs(target - scopePager.settledPage) <= 1) {
                        scopePager.animateScrollToPage(target, animationSpec = PagerMotion)
                    } else {
                        scopePager.scrollToPage(target)
                    }
                }
            }

            Column(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                    Spacer(Modifier.height(4.dp))
                    Text(TimeText.greeting(nowMs), style = Tokens.Type.greeting, color = colors.text)
                    Text(TimeText.dateLine(nowMs), style = Tokens.Type.chip, color = colors.text3)
                    Spacer(Modifier.height(12.dp))
                    ProgressCard(
                        title = when (state.scope.type) {
                            TaskScopeType.TAG -> "标签进度"
                            TaskScopeType.LIST -> "分类进度"
                            else -> "今日进度"
                        },
                        done = state.progressDone,
                        total = state.progressTotal,
                        percent = state.percent,
                    )
                    Spacer(Modifier.height(10.dp))
                    ScopeFilterRow(
                        options = options,
                        // 搜索模式退化成单页、不翻页，高亮就退回「当前 scope 是哪一项」。
                        pagerState = if (searchMode) null else scopePager,
                        staticActiveIndex = pageOf(options, state.scope).coerceAtLeast(0).toFloat(),
                        tagActive = state.scope.type == TaskScopeType.TAG,
                        tagLabel = state.selectedTag?.let { "标签：${it.name}" },
                        tagsEnabled = state.projection.activeWorkspaceId.isNotEmpty(),
                        onSelect = viewModel::selectScopeOption,
                        onTags = { tagsOpen = true },
                        onManage = { manageTab = ManageTab.CATEGORY },
                    )
                    Spacer(Modifier.height(10.dp))
                    QuickAddRow(
                        value = draft,
                        onValueChange = { draft = it },
                        onPlusClick = createTask,
                        onSubmit = {
                            if (viewModel.quickCreate(draft)) draft = ""
                        },
                    )
                    // 「从模板新建」：一行小链接，不抢 QuickAddRow 的主位。
                    Text(
                        text = "从模板新建",
                        style = Tokens.Type.chip,
                        color = colors.primary,
                        modifier = Modifier
                            .padding(start = 20.dp, top = 6.dp)
                            .clip(RoundedCornerShape(Tokens.Radius.sm))
                            .clickable { templateOpen = true }
                            .padding(horizontal = 2.dp, vertical = 4.dp),
                    )
                    ClosedBranchesToggle(state, viewModel::toggleClosedBranches)
                    SyncBanner(state)
                    Spacer(Modifier.height(6.dp))
                }

                if (state.loading) {
                    SkeletonScreen(modifier = Modifier.padding(top = 16.dp))
                } else {
                    HorizontalPager(
                        state = scopePager,
                        modifier = Modifier.fillMaxSize(),
                        // 页边距留一点，滑动时能看到相邻页的任务卡，方向感更清楚。
                        pageSpacing = 8.dp,
                    ) { page ->
                        TaskPage(
                            option = if (searchMode) null else options.getOrNull(page),
                            state = state,
                            nowMs = nowMs,
                            viewModel = viewModel,
                            onOpenDetail = onOpenDetail,
                            onMore = { actionTarget = it },
                            onCreate = createTask,
                        )
                    }
                }
            }
        }

        TodoToast(
            message = state.toast,
            actionLabel = if (state.undoTaskId != null) "撤销" else null,
            onAction = {
                state.undoTaskId?.let { taskId ->
                    viewModel.restoreTask(taskId)
                }
            },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 80.dp),
        )
    }

    if (sheetOpen) {
        ModalBottomSheet(
            onDismissRequest = { sheetOpen = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = colors.card,
        ) {
            WorkspaceSheet(
                workspaces = state.projection.workspaces,
                activeId = state.projection.activeWorkspaceId,
                memberCount = state.projection.members.size,
                onSwitch = {
                    viewModel.switchWorkspace(it)
                    sheetOpen = false
                },
                onCreate = { name -> viewModel.createWorkspace(name) },
                onRename = { id, name -> viewModel.renameWorkspace(id, name) },
                onDelete = { id -> viewModel.deleteWorkspace(id) },
                onManageMembers = {
                    sheetOpen = false
                    onOpenMembers(state.projection.activeWorkspaceId)
                },
            )
        }
    }

    if (tagsOpen) {
        TaskTagsSheet(
            state = state,
            viewModel = viewModel,
            onDismiss = { tagsOpen = false },
            onSelected = {
                viewModel.selectTag(state.projection.activeWorkspaceId, it)
                tagsOpen = false
                searchOpen = false
            },
        )
    }

    if (templateOpen) {
        // 每次打开都按需拉模板列表；LaunchedEffect 只跑一次，避免重组反复请求。
        LaunchedEffect(Unit) { templateViewModel.open() }
        TemplateInstantiateSheet(
            state = templateState,
            lists = state.projection.taskLists,
            canEdit = state.projection.members.any {
                it.userId == state.projection.currentUserId && it.role in setOf("owner", "editor")
            },
            members = state.projection.members,
            tags = state.projection.tags.filter { it.kind == "tag" },
            onOpenEditor = templateViewModel::openEditor,
            onCloseEditor = templateViewModel::closeEditor,
            onSaveEditor = templateViewModel::saveEditor,
            onCopyTemplate = templateViewModel::copyTemplate,
            onSelect = templateViewModel::select,
            onTitle = templateViewModel::setTitle,
            onPriority = templateViewModel::setPriority,
            onList = templateViewModel::setList,
            onToggleSkip = templateViewModel::toggleSkip,
            onToggleActivation = templateViewModel::toggleActivation,
            onSubmit = templateViewModel::submit,
            onReload = templateViewModel::reload,
            onDismiss = {
                templateOpen = false
                templateViewModel.dismiss()
            },
        )
    }

    manageTab?.let { tab ->
        TaskManageSheet(
            state = state,
            viewModel = viewModel,
            initialTab = tab,
            onDismiss = { manageTab = null },
            onCategorySelected = {
                viewModel.selectList(it)
                manageTab = null
                searchOpen = false
            },
            onTagSelected = {
                viewModel.selectTag(state.projection.activeWorkspaceId, it)
                manageTab = null
                searchOpen = false
            },
        )
    }

    state.projection.tasks.firstOrNull { it.id == actionTarget }?.let { target ->
        ModalBottomSheet(
            onDismissRequest = { actionTarget = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = colors.card,
        ) {
            TaskQuickActionSheet(
                task = target,
                tags = state.userTags,
                onDelete = {
                    actionTarget = null
                    viewModel.deleteTask(target)
                },
                onPriority = { priority ->
                    viewModel.setPriority(target, priority)
                    actionTarget = null
                },
                onToggleTag = { tagId, assigned ->
                    viewModel.toggleTag(target.id, tagId, assigned)
                },
            )
        }
    }
}

/**
 * 一个分类页：自行按 [option] 计算任务分组，所以左右滑到哪页就显示哪页的数据。
 *
 * [option] 为 `null` 表示搜索模式：搜索结果不属于任何分类，用单页承载。
 */
/**
 * 「显示已关闭分支」入口。
 *
 * 关闭的分支默认不进入列表、进度与提醒，但仍可查看——它们还保留着完成状态和历史，
 * 恢复后进度照旧。所以这里只做可见性开关，并且没有关闭分支时不占位置。
 */
@Composable
private fun ClosedBranchesToggle(state: TasksUiState, onToggle: () -> Unit) {
    val colors = TodoTheme.colors
    if (state.closedCount == 0) return
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(Tokens.Radius.sm))
            .clickable(onClick = onToggle)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = if (state.showClosedBranches) "隐藏已关闭分支" else "显示已关闭分支（${state.closedCount}）",
            style = Tokens.Type.chip,
            color = colors.text3,
        )
        Spacer(Modifier.weight(1f))
        Text(
            text = if (state.showClosedBranches) "已显示" else "已隐藏",
            style = Tokens.Type.chip,
            color = colors.text3,
        )
    }
}

@Composable
private fun TaskPage(
    option: ScopeOption?,
    state: TasksUiState,
    nowMs: Long,
    viewModel: TasksViewModel,
    onOpenDetail: (String?) -> Unit,
    onMore: (String) -> Unit,
    onCreate: () -> Unit,
) {
    val colors = TodoTheme.colors
    val scope = remember(option, state.search, state.projection) {
        when {
            state.search.isNotEmpty() -> TaskScope(TaskScopeType.SEARCH, query = state.search)
            option?.scopeType == TaskScopeType.LIST -> TaskScope(TaskScopeType.LIST, listId = option.listId)
            option?.scopeType == TaskScopeType.ALL -> TaskScope.All
            else -> TaskScope.Today
        }
    }
    val groups = remember(scope, state.projection.tasks, nowMs) {
        TaskScoping.group(
            TaskScoping.viewTasks(state.projection.tasks, scope, nowMs),
            nowMs,
            scope.type,
            TaskScoping.localOffsetMs(nowMs),
        )
    }
    val tasks = groups.today + groups.upcoming + groups.completed
    // 只有「全部」折叠已完成；其余范围全量展示。
    val doneVisible = if (scope.type == TaskScopeType.ALL) {
        groups.completed.take(state.doneLimit)
    } else {
        groups.completed
    }
    val doneRemaining = groups.completed.size - doneVisible.size
    val searching = state.search.isNotEmpty()
    val refreshState = rememberPullToRefreshState()
    // 「已完成」默认折叠：完成的任务不该占着列表主要位置。
    var doneExpanded by rememberSaveable(scope.type, scope.listId) { mutableStateOf(false) }
    val emptyTitle = when {
        searching -> "没有找到匹配的任务"
        scope.type == TaskScopeType.LIST -> "这个分类还没有任务"
        scope.type == TaskScopeType.ALL -> "还没有任务"
        scope.type == TaskScopeType.TAG -> "这个标签还没有任务"
        else -> "今天没有进行中的任务"
    }

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .pullToRefresh(
                    isRefreshing = state.refreshing,
                    state = refreshState,
                    onRefresh = { viewModel.refresh() },
                ),
        ) {
            if (tasks.isEmpty()) {
                item {
                    EmptyState(
                        title = emptyTitle,
                        hint = if (searching) null else "点右上角搜索或直接输入标题快速创建",
                        actionLabel = if (searching) "清除搜索" else "＋ 添加一个",
                        onAction = { if (searching) viewModel.clearSearch() else onCreate() },
                    )
                }
            } else {
                if (!searching && groups.today.isNotEmpty()) {
                    item {
                        SectionTitle(
                            text = "今天",
                            count = "${groups.today.size} 项待办",
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                    }
                    items(groups.today, key = { it.id }) { task ->
                        TaskListItem(task, state, nowMs, viewModel, onOpenDetail) { onMore(task.id) }
                    }
                }
                if (!searching && groups.upcoming.isNotEmpty()) {
                    item {
                        SectionTitle(
                            text = "即将到来",
                            count = "${groups.upcoming.size} 项",
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                    items(groups.upcoming, key = { it.id }) { task ->
                        TaskListItem(task, state, nowMs, viewModel, onOpenDetail) { onMore(task.id) }
                    }
                }
                if (searching) {
                    item {
                        SectionTitle(
                            text = "搜索结果",
                            count = "${tasks.size} 项",
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                    }
                    items(tasks, key = { it.id }) { task ->
                        TaskListItem(task, state, nowMs, viewModel, onOpenDetail) { onMore(task.id) }
                    }
                }
                if (!searching && groups.completed.isNotEmpty()) {
                    item {
                        SectionTitle(
                            text = "已完成",
                            count = "${groups.completed.size} 项",
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                            expanded = doneExpanded,
                            onToggle = { doneExpanded = !doneExpanded },
                        )
                    }
                    if (doneExpanded) {
                        items(doneVisible, key = { it.id }) { task ->
                            TaskListItem(task, state, nowMs, viewModel, onOpenDetail) { onMore(task.id) }
                        }
                        if (doneRemaining > 0) {
                            item {
                                TextButton(
                                    onClick = { viewModel.loadMoreDone() },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        "加载更多已完成（还剩 $doneRemaining 条）",
                                        style = Tokens.Type.chip,
                                        color = colors.primary,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(96.dp)) }
        }

        PullToRefreshDefaults.Indicator(
            state = refreshState,
            isRefreshing = state.refreshing,
            modifier = Modifier.align(Alignment.TopCenter),
            containerColor = colors.card,
            color = colors.primary,
        )
    }
}

@Composable
private fun TaskListItem(
    task: TaskItem,
    state: TasksUiState,
    nowMs: Long,
    viewModel: TasksViewModel,
    onOpenDetail: (String?) -> Unit,
    onMore: () -> Unit,
) {
    Box(modifier = Modifier.padding(horizontal = 16.dp)) {
        SwipeTaskRow(
            task = task,
            tagsById = state.tagsById,
            nowMs = nowMs,
            onToggle = { done -> viewModel.toggleTask(task, done) },
            onClick = { onOpenDetail(task.id) },
            onMore = onMore,
            titleStyle = Tokens.Type.taskTitleList,
            swipeEnabled = true,
            // 关闭分支只在「显示已关闭分支」打开时出现在列表里，行内必须有明确标记。
            showClosedBadge = true,
        )
    }
}

@Composable
private fun TopBar(
    workspace: WorkspaceItem?,
    onWorkspaceClick: () -> Unit,
    onSearchClick: () -> Unit,
    onAiClick: () -> Unit,
) {
    val colors = TodoTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(Tokens.Radius.md))
                .background(colors.card)
                .border(1.dp, colors.border, RoundedCornerShape(Tokens.Radius.md))
                .clickable(onClick = onWorkspaceClick)
                .padding(start = 6.dp, end = 10.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(Brush.linearGradient(listOf(colors.primary, colors.purple))),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = workspace?.name?.take(1) ?: "我",
                    style = Tokens.Type.badge,
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                )
            }
            Text(
                text = workspace?.name ?: "未登录",
                style = Tokens.Type.section,
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.width(120.dp),
            )
            Icon(
                Icons.Rounded.KeyboardArrowDown,
                contentDescription = "切换工作区",
                tint = colors.text3,
                modifier = Modifier.size(16.dp),
            )
        }
        Spacer(Modifier.weight(1f))
        CircleIconButton(
            icon = Icons.Rounded.Search,
            description = "搜索",
            onClick = onSearchClick,
            background = colors.card,
            tint = colors.text2,
        )
        Spacer(Modifier.width(8.dp))
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(Brush.linearGradient(listOf(colors.aiGradientStart, colors.aiGradientEnd)))
                .clickable(onClick = onAiClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Rounded.AutoAwesome,
                contentDescription = "AI 助手",
                tint = colors.aiFg,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun CircleIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    onClick: () -> Unit,
    background: Color,
    tint: Color,
) {
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(CircleShape)
            .background(background)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = description, tint = tint, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun SearchRow(
    query: String,
    onQueryChange: (String) -> Unit,
    onClose: () -> Unit,
) {
    val colors = TodoTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(Tokens.Radius.md))
            .background(colors.card)
            .border(1.dp, colors.border, RoundedCornerShape(Tokens.Radius.md))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.Search, contentDescription = null, tint = colors.text3, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(8.dp))
        BasicTextField(
            value = query,
            onValueChange = onQueryChange,
            modifier = Modifier.weight(1f),
            singleLine = true,
            textStyle = Tokens.Type.body.copy(color = colors.text),
            decorationBox = { inner ->
                if (query.isEmpty()) {
                    Text("搜索任务标题或备注", style = Tokens.Type.body, color = colors.text3)
                }
                inner()
            },
        )
        IconButton(onClick = onClose, modifier = Modifier.size(24.dp)) {
            Icon(Icons.Rounded.Close, contentDescription = "关闭搜索", tint = colors.text3, modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun ProgressCard(title: String, done: Int, total: Int, percent: Int) {
    val colors = TodoTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Tokens.Radius.lg))
            .background(Brush.linearGradient(listOf(colors.primary50, colors.success50)))
            .border(1.dp, colors.primary100, RoundedCornerShape(Tokens.Radius.lg))
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = Tokens.Type.chip, color = colors.text2)
            Spacer(Modifier.weight(1f))
            Text("$done / $total · $percent%", style = Tokens.Type.chip.copy(fontWeight = FontWeight.SemiBold), color = colors.text2)
        }
        Spacer(Modifier.height(8.dp))
        GradientProgress(progress = if (total == 0) 0f else done.toFloat() / total)
    }
}

@Composable
private fun SyncBanner(state: TasksUiState) {
    val colors = TodoTheme.colors
    val (text, bg, fg) = when (state.sync.status) {
        SyncStatus.AUTH_REQUIRED -> Triple("登录已过期，请重新登录", colors.danger50, colors.danger)
        SyncStatus.OFFLINE, SyncStatus.RETRYING -> Triple("网络不稳定，正在重试", colors.warning50, colors.warningFg)
        else -> Triple("", colors.card, colors.text3)
    }
    if (text.isEmpty()) return
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 10.dp)
            .clip(RoundedCornerShape(Tokens.Radius.sm))
            .background(bg)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Text(text, style = Tokens.Type.meta, color = fg)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WorkspaceSheet(
    workspaces: List<WorkspaceItem>,
    activeId: String,
    memberCount: Int,
    onSwitch: (String) -> Unit,
    onCreate: (String) -> Boolean,
    onRename: (String, String) -> Boolean,
    onDelete: (String) -> Boolean,
    onManageMembers: () -> Unit,
) {
    val colors = TodoTheme.colors
    var createOpen by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<WorkspaceItem?>(null) }
    var deleteTarget by remember { mutableStateOf<WorkspaceItem?>(null) }
    var menuFor by remember { mutableStateOf<String?>(null) }

    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        Text(
            "切换工作区",
            style = Tokens.Type.pageTitle,
            color = colors.text,
            modifier = Modifier.padding(bottom = 10.dp),
        )
        workspaces.forEach { workspace ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp)
                    .clip(RoundedCornerShape(Tokens.Radius.md))
                    .background(if (workspace.id == activeId) colors.primary50 else Color.Transparent)
                    .clickable { onSwitch(workspace.id) }
                    .padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(Brush.linearGradient(listOf(colors.primary, colors.purple))),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        workspace.name.take(1),
                        style = Tokens.Type.section,
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(workspace.name, style = Tokens.Type.section, color = colors.text)
                    Text(
                        "$memberCount 名成员",
                        style = Tokens.Type.meta,
                        color = colors.text3,
                    )
                }
                StatusBadge("所有者", colors.warning50, colors.warningFg)
                if (workspace.id == activeId) {
                    Icon(Icons.Rounded.Check, contentDescription = "当前工作区", tint = colors.primary, modifier = Modifier.size(18.dp))
                }
                Box {
                    IconButton(onClick = { menuFor = workspace.id }, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Rounded.MoreHoriz, contentDescription = "更多", tint = colors.text3, modifier = Modifier.size(18.dp))
                    }
                    DropdownMenu(expanded = menuFor == workspace.id, onDismissRequest = { menuFor = null }) {
                        DropdownMenuItem(
                            text = { Text("重命名", style = Tokens.Type.body) },
                            onClick = {
                                menuFor = null
                                renameTarget = workspace
                            },
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    "删除工作区",
                                    style = Tokens.Type.body,
                                    color = if (workspaces.size <= 1) colors.text3 else colors.danger,
                                )
                            },
                            enabled = workspaces.size > 1,
                            onClick = {
                                menuFor = null
                                deleteTarget = workspace
                            },
                        )
                    }
                }
            }
            if (deleteTarget?.id == workspace.id) {
                Column(modifier = Modifier.padding(bottom = 8.dp)) {
                    InlineWarning("删除「${workspace.name}」后，服务端会将其标记为已删除；本地数据不会立刻消失。")
                    TextButton(
                        onClick = {
                            onDelete(workspace.id)
                            deleteTarget = null
                        },
                        modifier = Modifier.align(Alignment.End),
                    ) {
                        Text("确认删除", style = Tokens.Type.chip, color = colors.danger)
                    }
                }
            }
        }

        if (workspaces.size <= 1) {
            Text(
                "至少需要保留一个工作区",
                style = Tokens.Type.meta,
                color = colors.text3,
                modifier = Modifier.padding(bottom = 6.dp, start = 10.dp),
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Tokens.Radius.md))
                .border(1.dp, colors.dashed, RoundedCornerShape(Tokens.Radius.md))
                .clickable { createOpen = true }
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(Icons.Rounded.Add, contentDescription = null, tint = colors.primary, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text("新建工作区", style = Tokens.Type.chip, color = colors.primary)
        }

        Spacer(Modifier.height(8.dp))
        TextButton(onClick = onManageMembers, modifier = Modifier.fillMaxWidth()) {
            Text("管理成员", style = Tokens.Type.chip, color = colors.text2)
        }
        Spacer(Modifier.height(8.dp))
    }

    if (createOpen) {
        EditDialog(
            title = "新建工作区",
            initial = "",
            placeholder = "工作区名称（1–24 字符）",
            confirmLabel = "创建",
            onDismiss = { createOpen = false },
            onConfirm = { name ->
                if (onCreate(name)) {
                    createOpen = false
                    true
                } else {
                    false
                }
            },
        )
    }

    renameTarget?.let { target ->
        EditDialog(
            title = "重命名工作区",
            initial = target.name,
            placeholder = "工作区名称（1–24 字符）",
            confirmLabel = "保存",
            onDismiss = { renameTarget = null },
            onConfirm = { name ->
                if (onRename(target.id, name)) {
                    renameTarget = null
                    true
                } else {
                    false
                }
            },
        )
    }
}


