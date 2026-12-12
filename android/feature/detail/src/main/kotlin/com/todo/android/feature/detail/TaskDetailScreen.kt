package com.todo.android.feature.detail

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

import com.todo.android.core.designsystem.AiBadge
import com.todo.android.core.designsystem.GradientProgress
import com.todo.android.core.designsystem.SegmentedControl
import com.todo.android.core.designsystem.StatusBadge
import com.todo.android.core.designsystem.TodoSwitch
import com.todo.android.core.designsystem.DateTimePickerDialog
import com.todo.android.core.designsystem.EditDialog
import com.todo.android.core.designsystem.InlineWarning
import com.todo.android.core.designsystem.TagChip
import com.todo.android.core.designsystem.TodoCheckbox
import com.todo.android.core.designsystem.TodoTheme
import com.todo.android.core.designsystem.TodoToast
import com.todo.android.core.designsystem.Tokens
import com.todo.android.core.designsystem.TimeText
import com.todo.android.core.designsystem.priorityLabel
import com.todo.android.core.data.repository.TaskCommands
import com.todo.android.core.data.settings.TaskViewModes
import com.todo.android.core.domain.BranchMove
import com.todo.android.core.domain.BranchOrdering
import com.todo.android.core.domain.OpSource
import com.todo.android.core.domain.SubtaskItem
import com.todo.android.core.domain.TaskItem
import kotlinx.coroutines.delay

@Composable
fun TaskDetailScreen(
    taskId: String?,
    onBack: () -> Unit,
    onOpenHistory: (String) -> Unit,
    modifier: Modifier = Modifier,
    initialTagId: String? = null,
    /** 打开树中另一个任务的详情（子任务树节点的跳转）。 */
    onOpenTask: (String) -> Unit = {},
) {
    // 每个任务一个 ViewModel 实例：ViewModel 的作用域是 Activity，
    // 共用一个实例会把上一条任务的本地编辑状态（含已关闭标记）带进下一页。
    val viewModel: TaskDetailViewModel = viewModel(key = "task-detail-${taskId ?: "new"}")
    val state by viewModel.state.collectAsStateWithLifecycle()
    val colors = TodoTheme.colors

    LaunchedEffect(taskId, initialTagId) { viewModel.bind(taskId, initialTagId) }
    // 关闭用一次性事件：没有订阅者时丢弃，不会像布尔状态那样残留到下次进入。
    LaunchedEffect(Unit) { viewModel.closeRequests.collect { onBack() } }
    LaunchedEffect(state.toast) {
        if (state.toast != null) {
            delay(2200)
            viewModel.showToast(null)
        }
    }

    var priorityOpen by remember { mutableStateOf(false) }
    var dateField by remember { mutableStateOf<String?>(null) }
    var categoriesOpen by remember { mutableStateOf(false) }
    var tagsOpen by remember { mutableStateOf(false) }
    var subtaskOpen by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    // 删除带子项的任务时先选模式：只删当前任务，还是整棵分支。
    var deleteModeOpen by remember { mutableStateOf(false) }
    var parentPickerOpen by remember { mutableStateOf(false) }
    var childTaskOpen by remember { mutableStateOf(false) }
    // 新建模式：选择「所属任务」（创建即挂载）。
    var newParentPickerOpen by remember { mutableStateOf(false) }
    // 切到另一条任务时重置两步确认状态
    LaunchedEffect(taskId) {
        confirmDelete = false
        deleteModeOpen = false
        parentPickerOpen = false
        childTaskOpen = false
        newParentPickerOpen = false
    }

    Box(modifier = modifier.fillMaxSize().background(colors.bg).imePadding()) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Rounded.ChevronLeft,
                    contentDescription = "返回",
                    tint = colors.text2,
                    modifier = Modifier
                        .size(28.dp)
                        .clip(RoundedCornerShape(Tokens.Radius.sm))
                        .clickable(onClick = onBack)
                        .padding(4.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (state.isNew) "新建任务" else (state.listName ?: "任务详情"),
                    style = Tokens.Type.section,
                    color = colors.text2,
                )
                Spacer(Modifier.weight(1f))
            }

            LazyColumn(modifier = Modifier.weight(1f)) {
                item {
                    TitleCard(
                        state = state,
                        onTitleChange = viewModel::onTitleChange,
                        onToggleDone = viewModel::toggleDone,
                        onNewTipVisible = state.isNew,
                    )
                }
                item { Spacer(Modifier.height(10.dp)) }
                item {
                    FieldCard(
                        state = state,
                        onPriority = { priorityOpen = true },
                        onStart = { dateField = "start_at" },
                        onDue = { dateField = "due_at" },
                        onRemind = { dateField = "remind_at" },
                        onToggleRemind = viewModel::toggleRemind,
                        onCategories = { categoriesOpen = true },
                        onTags = { tagsOpen = true },
                    )
                }
                if (state.isNew) {
                    item { Spacer(Modifier.height(10.dp)) }
                    item {
                        NewParentCard(
                            state = state,
                            onPick = { newParentPickerOpen = true },
                            onClear = { viewModel.pickNewParentTask(null) },
                        )
                    }
                }
                item { Spacer(Modifier.height(10.dp)) }
                item {
                    SubtaskCard(
                        state = state,
                        onAdd = { subtaskOpen = true },
                        onToggle = viewModel::toggleSubtask,
                        onDelete = viewModel::deleteSubtask,
                        onPromote = viewModel::promoteSubtask,
                    )
                }
                if (!state.isNew && state.taskId != null) {
                    item { Spacer(Modifier.height(10.dp)) }
                    item {
                        ParentCard(
                            state = state,
                            onPickParent = { parentPickerOpen = true },
                            onDetach = viewModel::detachFromParent,
                        )
                    }
                    item { Spacer(Modifier.height(10.dp)) }
                    item {
                        ChildTreeCard(
                            state = state,
                            onViewMode = viewModel::setViewMode,
                            onSetDefaultView = viewModel::setTaskDefaultView,
                            onToggleCollapse = viewModel::toggleCollapsed,
                            onBranchEnabled = viewModel::setBranchEnabled,
                            onOpenTask = onOpenTask,
                            onAddChildTask = { childTaskOpen = true },
                            onToggleTask = viewModel::toggleTreeTask,
                            onToggleStep = viewModel::toggleTreeStep,
                            onMoveChild = viewModel::moveChild,
                            onMoveChildTo = viewModel::moveChildTo,
                        )
                    }
                }
                item { Spacer(Modifier.height(10.dp)) }
                item { NotesCard(state.notes, viewModel::onNotesChange) }
                if (!state.isNew && state.taskId != null) {
                    item { Spacer(Modifier.height(10.dp)) }
                    item {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp)
                                .clip(RoundedCornerShape(Tokens.Radius.lg))
                                .background(colors.card)
                                .clickable { state.taskId?.let(onOpenHistory) }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Rounded.History, contentDescription = null, tint = colors.text3, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("查看历史", style = Tokens.Type.body, color = colors.text)
                            Spacer(Modifier.weight(1f))
                            Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = colors.text3, modifier = Modifier.size(16.dp))
                        }
                    }
                }
                item { Spacer(Modifier.height(96.dp)) }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.card)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (confirmDelete) {
                    InlineWarning("再次点击「确认删除」将从当前工作区移除该任务，可在历史里撤销。")
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    DetailButton(
                        text = when {
                            state.isNew -> "取消"
                            confirmDelete -> "确认删除"
                            else -> "删除"
                        },
                        primary = false,
                        danger = !state.isNew,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            when {
                                state.isNew -> viewModel.cancel()
                                !confirmDelete -> confirmDelete = true
                                else -> deleteModeOpen = true
                            }
                        },
                    )
                    DetailButton(
                        text = if (state.isNew) "创建" else "保存",
                        primary = true,
                        danger = false,
                        modifier = Modifier.weight(1f),
                        onClick = viewModel::save,
                    )
                }
            }
        }

        TodoToast(
            message = state.toast,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 80.dp),
        )
    }

    if (priorityOpen) {
        ChoiceDialog(
            title = "优先级",
            options = listOf("high" to "高", "mid" to "中", "low" to "低"),
            selected = state.priority,
            onDismiss = { priorityOpen = false },
            onSelect = {
                viewModel.setPriority(it)
                priorityOpen = false
            },
        )
    }

    dateField?.let { field ->
        val initial = when (field) {
            "start_at" -> state.startAt
            "due_at" -> state.dueAt
            else -> state.remindAt
        }
        DateTimePickerDialog(
            title = when (field) {
                "start_at" -> "开始时间"
                "due_at" -> "截止时间"
                else -> "提醒时间"
            },
            initialIso = initial,
            onDismiss = { dateField = null },
            onConfirm = { iso ->
                when (field) {
                    "start_at" -> viewModel.setStart(iso)
                    "due_at" -> viewModel.setDue(iso)
                    else -> viewModel.setRemind(iso)
                }
                dateField = null
            },
        )
    }

    if (categoriesOpen) {
        CategoriesDialog(
            state = state,
            onToggle = viewModel::toggleCategory,
            onDismiss = { categoriesOpen = false },
        )
    }
    if (tagsOpen) {
        TagsDialog(
            state = state,
            onToggle = viewModel::toggleTag,
            onDismiss = { tagsOpen = false },
        )
    }

    if (subtaskOpen) {
        EditDialog(
            title = "添加子任务",
            initial = "",
            placeholder = "子任务内容",
            confirmLabel = "添加",
            onDismiss = { subtaskOpen = false },
            onConfirm = { text ->
                viewModel.addSubtask(text)
                subtaskOpen = false
                true
            },
        )
    }

    if (childTaskOpen) {
        EditDialog(
            title = "新建完整子任务",
            initial = "",
            placeholder = "子任务标题",
            confirmLabel = "创建",
            onDismiss = { childTaskOpen = false },
            onConfirm = { text ->
                viewModel.addChildTask(text)
                childTaskOpen = false
                true
            },
        )
    }

    if (newParentPickerOpen) {
        AlertDialog(
            onDismissRequest = { newParentPickerOpen = false },
            containerColor = colors.card,
            title = { Text("所属任务", style = Tokens.Type.section, color = colors.text) },
            text = {
                Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                    Text(
                        "可省略。选中后新任务会直接创建在该任务下面，并与它放在同一清单。",
                        style = Tokens.Type.meta,
                        color = colors.text3,
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                newParentPickerOpen = false
                                viewModel.pickNewParentTask(null)
                            }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "不挂到任何任务（顶层任务）",
                            style = Tokens.Type.body,
                            color = if (state.newParentTaskId == null) colors.primary else colors.text,
                            modifier = Modifier.weight(1f),
                        )
                        if (state.newParentTaskId == null) {
                            Text("当前", style = Tokens.Type.chip, color = colors.primary)
                        }
                    }
                    if (state.newParentCandidates.isEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "没有可选的任务（已删除或所在分支已关闭的任务不会出现在这里）",
                            style = Tokens.Type.meta,
                            color = colors.text3,
                        )
                    }
                    state.newParentCandidates.forEach { candidate ->
                        val selected = candidate.id == state.newParentTaskId
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    newParentPickerOpen = false
                                    viewModel.pickNewParentTask(candidate.id)
                                }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = candidate.title,
                                style = Tokens.Type.body,
                                color = if (selected) colors.primary else colors.text,
                                modifier = Modifier.weight(1f),
                            )
                            if (selected) {
                                Text("当前", style = Tokens.Type.chip, color = colors.primary)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Text(
                    "取消",
                    style = Tokens.Type.body,
                    color = colors.text2,
                    modifier = Modifier
                        .clickable { newParentPickerOpen = false }
                        .padding(8.dp),
                )
            },
        )
    }

    if (parentPickerOpen) {
        AlertDialog(
            onDismissRequest = { parentPickerOpen = false },
            containerColor = colors.card,
            title = { Text("设置所属任务", style = Tokens.Type.section, color = colors.text) },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    Text(
                        "只能挂到同一工作区的任务下；自己与自己的下级不会出现在这里。",
                        style = Tokens.Type.meta,
                        color = colors.text3,
                    )
                    if (state.parentCandidates.isEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Text("没有可选的父任务", style = Tokens.Type.body, color = colors.text3)
                    }
                    state.parentCandidates.forEach { candidate ->
                        val selected = candidate.id == state.parentTaskId
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    parentPickerOpen = false
                                    if (candidate.id != state.parentTaskId) viewModel.attachToParent(candidate.id)
                                }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = candidate.title,
                                style = Tokens.Type.body,
                                color = if (selected) colors.primary else colors.text,
                                modifier = Modifier.weight(1f),
                            )
                            if (selected) {
                                Text("当前", style = Tokens.Type.chip, color = colors.primary)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Text(
                    "取消",
                    style = Tokens.Type.body,
                    color = colors.text2,
                    modifier = Modifier.clickable { parentPickerOpen = false }.padding(8.dp),
                )
            },
        )
    }

    if (deleteModeOpen) {
        val childCount = state.childRows.count { it.depth == 1 && it.entry is TaskChildEntry.Branch }
        AlertDialog(
            onDismissRequest = { deleteModeOpen = false },
            containerColor = colors.card,
            title = { Text("删除任务", style = Tokens.Type.section, color = colors.text) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        if (childCount == 0) {
                            "该任务没有完整子任务，两种方式效果相同。"
                        } else {
                            "该任务有 $childCount 个完整子任务，请选择删除方式。"
                        },
                        style = Tokens.Type.meta,
                        color = colors.text3,
                    )
                    DetailButton(
                        text = "只删当前任务（直属子任务提升一级）",
                        primary = false,
                        danger = false,
                        onClick = {
                            deleteModeOpen = false
                            viewModel.deleteBranch(TaskCommands.BranchDeleteMode.PromoteChildren)
                        },
                    )
                    DetailButton(
                        text = "删除整个分支",
                        primary = false,
                        danger = true,
                        onClick = {
                            deleteModeOpen = false
                            viewModel.deleteBranch(TaskCommands.BranchDeleteMode.Cascade)
                        },
                    )
                }
            },
            confirmButton = {
                Text(
                    "取消",
                    style = Tokens.Type.body,
                    color = colors.text2,
                    modifier = Modifier.clickable { deleteModeOpen = false }.padding(8.dp),
                )
            },
        )
    }
}

@Composable
private fun TitleCard(
    state: TaskDetailUiState,
    onTitleChange: (String) -> Unit,
    onToggleDone: (Boolean) -> Unit,
    onNewTipVisible: Boolean,
) {
    val colors = TodoTheme.colors
    val task = state.projection.tasks.firstOrNull { it.id == state.taskId }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(Tokens.Radius.lg))
            .background(colors.card)
            .border(1.dp, colors.border2, RoundedCornerShape(Tokens.Radius.lg))
            .padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (!state.isNew) {
                TodoCheckbox(
                    checked = task?.done == true,
                    onCheckedChange = onToggleDone,
                    contentDescription = "任务完成状态",
                )
                Spacer(Modifier.width(4.dp))
            }
            BasicTextField(
                value = state.title,
                onValueChange = onTitleChange,
                modifier = Modifier.weight(1f),
                textStyle = Tokens.Type.pageTitle.copy(color = colors.text),
                keyboardOptions = KeyboardOptions.Default,
                decorationBox = { inner ->
                    if (state.title.isEmpty()) {
                        Text("输入任务标题", style = Tokens.Type.pageTitle, color = colors.text3)
                    }
                    inner()
                },
            )
        }
        if (!state.isNew && (task?.source == OpSource.AI || state.selectedTags.isNotEmpty())) {
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (task?.source == OpSource.AI) AiBadge()
                state.selectedTags.forEach { TagChip(it.name, it.bg, it.fg) }
            }
        }
        if (onNewTipVisible) {
            Spacer(Modifier.height(10.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Tokens.Radius.sm))
                    .background(colors.primary50)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            ) {
                Text(
                    "开始时间 = 创建时刻，截止时间 = 开始时间 + 7 天，可随时修改。",
                    style = Tokens.Type.meta,
                    color = colors.primary,
                )
            }
        }
    }
}

@Composable
private fun FieldCard(
    state: TaskDetailUiState,
    onPriority: () -> Unit,
    onStart: () -> Unit,
    onDue: () -> Unit,
    onRemind: () -> Unit,
    onToggleRemind: (Boolean) -> Unit,
    onCategories: () -> Unit,
    onTags: () -> Unit,
) {
    val colors = TodoTheme.colors
    val rows = listOf(
        Triple("优先级", priorityLabel(state.priority), onPriority),
        Triple("开始", TimeText.fullLabel(state.startAt) ?: "未设置", onStart),
        Triple("截止", TimeText.fullLabel(state.dueAt) ?: "未设置", onDue),
        Triple(
            "分类",
            state.selectedCategories.joinToString("、") { it.name }.ifEmpty { state.listName ?: "未选择" },
            onCategories,
        ),
        Triple("标签", if (state.selectedTags.isEmpty()) "未添加标签" else state.selectedTags.joinToString("、") { it.name }, onTags),
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(Tokens.Radius.lg))
            .background(colors.card)
            .border(1.dp, colors.border2, RoundedCornerShape(Tokens.Radius.lg)),
    ) {
        rows.forEachIndexed { index, row ->
            FieldRow(row.first, row.second, row.third)
            // 提醒接在「截止」之后：复选框打勾才设置提醒，默认取开始时间。
            if (index == 2) RemindRow(state, onRemind, onToggleRemind)
            if (index != rows.lastIndex) FieldDivider()
        }
    }
}

@Composable
private fun FieldRow(label: String, value: String, onClick: () -> Unit) {
    val colors = TodoTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = Tokens.Type.body, color = colors.text3, modifier = Modifier.width(60.dp))
        Text(
            value,
            style = Tokens.Type.body.copy(fontWeight = FontWeight.Medium),
            color = colors.text,
            modifier = Modifier.weight(1f),
        )
        Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = colors.text3, modifier = Modifier.size(14.dp))
    }
}

@Composable
private fun RemindRow(
    state: TaskDetailUiState,
    onRemind: () -> Unit,
    onToggleRemind: (Boolean) -> Unit,
) {
    val colors = TodoTheme.colors
    val enabled = state.remindAt != null
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { if (enabled) onRemind() else onToggleRemind(true) }
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("提醒", style = Tokens.Type.body, color = colors.text3, modifier = Modifier.width(60.dp))
        Text(
            TimeText.fullLabel(state.remindAt) ?: "不提醒",
            style = Tokens.Type.body.copy(fontWeight = FontWeight.Medium),
            color = if (enabled) colors.text else colors.text3,
            modifier = Modifier.weight(1f),
        )
        TodoCheckbox(
            checked = enabled,
            onCheckedChange = onToggleRemind,
            size = Tokens.Size.miniCheckbox,
            contentDescription = "设置提醒",
        )
        Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = colors.text3, modifier = Modifier.size(14.dp))
    }
}

@Composable
private fun FieldDivider() {
    Box(Modifier.fillMaxWidth().height(1.dp).background(TodoTheme.colors.border2))
}

@Composable
private fun SubtaskCard(
    state: TaskDetailUiState,
    onAdd: () -> Unit,
    onToggle: (SubtaskItem, Boolean) -> Unit,
    onDelete: (SubtaskItem) -> Unit,
    onPromote: (SubtaskItem) -> Unit = {},
) {
    val colors = TodoTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(Tokens.Radius.lg))
            .background(colors.card)
            .border(1.dp, colors.border2, RoundedCornerShape(Tokens.Radius.lg))
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("子任务", style = Tokens.Type.section, color = colors.text)
            Spacer(Modifier.width(8.dp))
            Text("${state.subtaskDone} / ${state.subtasks.size}", style = Tokens.Type.chip, color = colors.text3)
            Spacer(Modifier.weight(1f))
            Icon(
                Icons.Rounded.Add,
                contentDescription = "添加子任务",
                tint = colors.primary,
                modifier = Modifier.size(18.dp).clickable(onClick = onAdd),
            )
        }
        if (state.subtasks.isEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text("暂无子任务", style = Tokens.Type.meta, color = colors.text3)
        } else {
            state.subtasks.forEach { subtask ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TodoCheckbox(
                        checked = subtask.done,
                        onCheckedChange = { onToggle(subtask, it) },
                        size = Tokens.Size.miniCheckbox,
                        contentDescription = "子任务完成状态",
                    )
                    Text(
                        text = subtask.text,
                        style = Tokens.Type.body,
                        color = if (subtask.done) colors.text3 else colors.text,
                        textDecoration = if (subtask.done) TextDecoration.LineThrough else null,
                        modifier = Modifier.weight(1f),
                    )
                    // 提升为完整子任务：单事务建任务 + 移除步骤，见 TaskCommands.promoteSubtask。
                    Icon(
                        Icons.Rounded.ArrowUpward,
                        contentDescription = "提升为完整子任务",
                        tint = colors.text3,
                        modifier = Modifier.size(18.dp).clickable { onPromote(subtask) },
                    )
                    Spacer(Modifier.width(6.dp))
                    Icon(
                        Icons.Rounded.DeleteOutline,
                        contentDescription = "删除子任务",
                        tint = colors.text3,
                        modifier = Modifier.size(18.dp).clickable { onDelete(subtask) },
                    )
                }
            }
        }
    }
}

/**
 * 新建模式下的「所属任务」卡片：先选父任务，保存时一次写成子树。
 *
 * 与 [ParentCard] 的区别：这里改的是**本地草稿**（`pickNewParentTask`），
 * 不写 op；已有任务改归属才走 `attachToParent`（立刻落库）。
 */
@Composable
private fun NewParentCard(
    state: TaskDetailUiState,
    onPick: () -> Unit,
    onClear: () -> Unit,
) {
    val colors = TodoTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(Tokens.Radius.lg))
            .background(colors.card)
            .border(1.dp, colors.border2, RoundedCornerShape(Tokens.Radius.lg))
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("所属任务", style = Tokens.Type.section, color = colors.text)
            Spacer(Modifier.weight(1f))
            Text(
                text = if (state.newParentTaskId == null) "选择" else "更换",
                style = Tokens.Type.chip,
                color = colors.primary,
                modifier = Modifier.clickable(onClick = onPick),
            )
        }
        Spacer(Modifier.height(6.dp))
        val parent = state.newParentTitle
        if (parent == null) {
            Text(
                "可选。选中后新任务会成为该任务的下级，并出现在它的子任务树里。",
                style = Tokens.Type.meta,
                color = colors.text3,
            )
        } else {
            Text(text = parent, style = Tokens.Type.body, color = colors.text)
            Spacer(Modifier.height(4.dp))
            Text(
                "新任务将创建在「$parent」下，并与它放在同一清单。",
                style = Tokens.Type.meta,
                color = colors.text3,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "取消归属",
                style = Tokens.Type.chip,
                color = colors.danger,
                modifier = Modifier.clickable(onClick = onClear),
            )
        }
    }
}

/**
 * 所属任务：普通待办从这里挂入复杂任务，或者解除归属。
 *
 * 解除归属只写 `parent_task_id = null`，任务 ID、清单、日期与历史都保留。
 */
@Composable
private fun ParentCard(
    state: TaskDetailUiState,
    onPickParent: () -> Unit,
    onDetach: () -> Unit,
) {
    val colors = TodoTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(Tokens.Radius.lg))
            .background(colors.card)
            .border(1.dp, colors.border2, RoundedCornerShape(Tokens.Radius.lg))
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("所属任务", style = Tokens.Type.section, color = colors.text)
            Spacer(Modifier.weight(1f))
            Text(
                text = if (state.parentTaskId == null) "未归属" else "更换",
                style = Tokens.Type.chip,
                color = colors.primary,
                modifier = Modifier.clickable(onClick = onPickParent),
            )
        }
        Spacer(Modifier.height(6.dp))
        if (state.parentTaskId == null) {
            Text(
                "顶层任务。可以挂到另一个复杂任务下面，形成可勾选的分支。",
                style = Tokens.Type.meta,
                color = colors.text3,
            )
        } else {
            Text(
                text = (state.parentPath.map { it.title } + listOfNotNull(state.parentTitle))
                    .joinToString(" → "),
                style = Tokens.Type.body,
                color = colors.text,
            )
            if (!state.effectiveEnabled) {
                Spacer(Modifier.height(4.dp))
                Text("所属分支已关闭，该任务暂不进入活动列表与提醒。", style = Tokens.Type.meta, color = colors.text3)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = "解除归属",
                style = Tokens.Type.chip,
                color = colors.danger,
                modifier = Modifier.clickable(onClick = onDetach),
            )
        }
    }
}

/**
 * 子任务树：清单步骤与完整子任务混排，按 `(位置, 类型, ID)` 排序。
 *
 * 两种视图读同一份数据：列表按层级缩进，流程图用连线表达父子归属；
 * 关闭的分支仍然显示（只是禁用 + 开关），因为它「仍可查看」。
 */
@Composable
private fun ChildTreeCard(
    state: TaskDetailUiState,
    onViewMode: (String) -> Unit,
    onSetDefaultView: (String?) -> Unit,
    onToggleCollapse: (String) -> Unit,
    onBranchEnabled: (Boolean) -> Unit,
    onOpenTask: (String) -> Unit,
    onAddChildTask: () -> Unit,
    onToggleTask: (String, Boolean) -> Unit,
    onToggleStep: (String, SubtaskItem, Boolean) -> Unit,
    onMoveChild: (String, String, BranchMove) -> Unit,
    onMoveChildTo: (String, String, Int) -> Unit,
) {
    val colors = TodoTheme.colors
    val graph = state.viewMode == TaskViewModes.GRAPH
    // 排序弹窗：记录「哪个父任务下的哪个子项」正在调整顺序。
    var sorting by remember { mutableStateOf<Pair<String, String>?>(null) }

    // —— 长按拖拽排序 ——
    // 只在列表视图且同一父任务下至少两个直接子项时启用拖拽。
    val haptic = LocalHapticFeedback.current
    val rows = state.childRows
    val graphRows = remember(state.taskId, state.projection.tasks, graph) {
        if (!graph) emptyList()
        else state.projection.tasks.firstOrNull { it.id == state.taskId }?.let { root ->
            TaskTreeLayout.rows(root, state.projection.tasks, collapsed = emptySet())
        }.orEmpty()
    }
    // 每行中心的纵向坐标（相对行容器，像素）。只给手势回调读，故意不做成组合状态：
    // 布局阶段写入不会触发重组，拖拽时也不会因坐标变化引出额外的重组循环。
    val rowCenters = remember { HashMap<String, Float>() }
    var dragKey by remember { mutableStateOf<String?>(null) }
    var dragParentId by remember { mutableStateOf<String?>(null) }
    var dragStartCenter by remember { mutableFloatStateOf(0f) }
    val dragOffset = remember { mutableFloatStateOf(0f) }
    var dragTarget by remember { mutableStateOf(0) }

    fun siblingsOf(parentId: String): List<String> =
        rows.filter { parentIdOf(it) == parentId }.map { it.entry.key }

    /**
     * 落点换算：同级项之间可能夹着已展开的下级行，所以只和同级行的中心比较，
     * 越过下级行不改变目标位置。返回值是松手后该子项在同级里的下标。
     */
    fun targetIndexOf(parentId: String, draggedKey: String, centerY: Float): Int {
        val others = siblingsOf(parentId).filter { it != draggedKey }
        return others.count { (rowCenters[it] ?: Float.MAX_VALUE) < centerY }
    }

    val startDrag: (TaskTreeRow) -> Unit = dragStart@{ row ->
        if (graph) return@dragStart
        val parentId = parentIdOf(row) ?: return@dragStart
        val center = rowCenters[row.entry.key] ?: return@dragStart
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        dragKey = row.entry.key
        dragParentId = parentId
        dragStartCenter = center
        dragOffset.floatValue = 0f
        dragTarget = siblingsOf(parentId).indexOf(row.entry.key).coerceAtLeast(0)
    }

    val dragBy: (Float) -> Unit = { delta ->
        val key = dragKey
        val parentId = dragParentId
        if (key != null && parentId != null) {
            dragOffset.floatValue += delta
            val target = targetIndexOf(parentId, key, dragStartCenter + dragOffset.floatValue)
            // 只在跨越同级项时更新提示，避免每一帧都重组头部。
            if (target != dragTarget) dragTarget = target
        }
    }

    val endDrag: (Boolean) -> Unit = { commit ->
        val key = dragKey
        val parentId = dragParentId
        val target = dragTarget
        dragKey = null
        dragParentId = null
        dragOffset.floatValue = 0f
        // 一次拖拽只提交一次命令；列表顺序始终来自投影，命令失败时列表保持原样，
        // 浮起的行在松手时已经复位，因此不需要额外的回滚。
        if (commit && key != null && parentId != null) onMoveChildTo(parentId, key, target)
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(Tokens.Radius.lg))
            .background(colors.card)
            .border(1.dp, colors.border2, RoundedCornerShape(Tokens.Radius.lg))
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("子任务树", style = Tokens.Type.section, color = colors.text)
            Spacer(Modifier.width(8.dp))
            Text(
                // 拖拽时把进度换成落点提示：不改变布局，不会把整棵树顶下去。
                text = if (dragKey != null) {
                    "拖到第 ${dragTarget + 1} 位"
                } else {
                    "${state.progressDone} / ${state.progressTotal}"
                },
                style = Tokens.Type.chip,
                color = if (dragKey != null) colors.primary else colors.text3,
            )
            Spacer(Modifier.weight(1f))
            SegmentedControl(
                options = listOf("列表", "流程图"),
                selectedIndex = if (graph) 1 else 0,
                onSelected = { index -> onViewMode(if (index == 1) TaskViewModes.GRAPH else TaskViewModes.LIST) },
            )
        }
        Spacer(Modifier.height(8.dp))
        GradientProgress(progress = if (state.progressTotal == 0) 0f else state.progressDone.toFloat() / state.progressTotal)
        if (!state.effectiveEnabled) {
            Spacer(Modifier.height(8.dp))
            InlineWarning(
                if (state.branchEnabled) "因上级分支关闭而暂停"
                else "分支已关闭，保留任务和进度",
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("分支开关", style = Tokens.Type.meta, color = colors.text2)
            Spacer(Modifier.weight(1f))
            TodoSwitch(checked = state.branchEnabled, onCheckedChange = onBranchEnabled)
        }
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "任务默认视图：${viewLabel(state.branchViewDefault)}",
                style = Tokens.Type.meta,
                color = colors.text3,
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = if (state.branchViewDefault == state.viewMode) "清除" else "设为当前视图",
                style = Tokens.Type.chip,
                color = colors.primary,
                modifier = Modifier.clickable {
                    // 清除与设置共用同一入口：已经是当前视图时点一下回到「跟随全局默认」。
                    onSetDefaultView(if (state.branchViewDefault == state.viewMode) null else state.viewMode)
                },
            )
        }
        Spacer(Modifier.height(8.dp))
        if (!state.hasEnabledChildren) {
            // 明确空态：分母为 0 时不要只显示「0 / 0」，说清楚是没有启用子项还是完全没有子项。
            Text(
                text = if (state.childRows.isEmpty()) "暂无启用子项" else "暂无启用的直接子项（关闭的项不计入进度）",
                style = Tokens.Type.body,
                color = colors.text3,
            )
            if (state.childRows.isEmpty()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    "可以添加清单步骤（轻量勾选），或新建完整子任务（有独立的日期、提醒与历史）。",
                    style = Tokens.Type.meta,
                    color = colors.text3,
                )
            }
            Spacer(Modifier.height(6.dp))
        }
        if (graph && graphRows.isNotEmpty()) {
            BranchGraphNode(
                title = state.title,
                description = if (state.progressTotal > 0) "${state.progressDone}/${state.progressTotal} 已完成" else "",
                depth = 0,
            )
            graphRows.forEach { row ->
                val task = (row.entry as? TaskChildEntry.Branch)?.task ?: return@forEach
                val description = buildString {
                    append(
                        when {
                            !task.branchEnabled -> "已关闭"
                            row.closed -> "上级关闭"
                            task.done -> "已完成"
                            else -> "待办"
                        },
                    )
                    if (task.progressTotal > 0) append(" · ${task.progressDone}/${task.progressTotal}")
                    if (task.subtasks.isNotEmpty()) {
                        append(" · 步骤 ${task.subtasks.count { it.done }}/${task.subtasks.size}")
                    }
                }
                BranchGraphNode(
                    title = task.title,
                    description = description,
                    depth = row.depth,
                    onOpen = { onOpenTask(task.id) },
                )
            }
        } else if (rows.isNotEmpty()) {
            rows.forEach { row ->
                val sortable = canSort(row, state.projection.tasks)
                val dragEnabled = sortable
                ChildTreeRow(
                    row = row,
                    onToggleCollapse = onToggleCollapse,
                    onOpenTask = onOpenTask,
                    onToggleTask = onToggleTask,
                    onToggleStep = onToggleStep,
                    sortable = sortable,
                    onSort = { parentTaskId, childKey -> sorting = parentTaskId to childKey },
                    modifier = Modifier
                        // 记录每行中心：拖拽落点只和同级行比较。
                        .onGloballyPositioned { coordinates ->
                            rowCenters[row.entry.key] =
                                coordinates.positionInParent().y + coordinates.size.height / 2f
                        }
                        .then(
                            if (dragEnabled) {
                                Modifier.pointerInput(row.entry.key) {
                                    detectDragGesturesAfterLongPress(
                                        onDragStart = { startDrag(row) },
                                        onDrag = { change, amount ->
                                            change.consume()
                                            dragBy(amount.y)
                                        },
                                        onDragEnd = { endDrag(true) },
                                        onDragCancel = { endDrag(false) },
                                    )
                                }
                            } else {
                                Modifier
                            },
                        )
                        .graphicsLayer {
                            // 只读状态、只影响绘制：跟手移动不会每一帧都重组。
                            val active = dragKey == row.entry.key
                            translationY = if (active) dragOffset.floatValue else 0f
                            val scale = if (active) 1.03f else 1f
                            scaleX = scale
                            scaleY = scale
                        }
                        .zIndex(if (dragKey == row.entry.key) 1f else 0f),
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        TextButton(onClick = onAddChildTask) { Text("添加完整子任务") }
        sorting?.let { (parentTaskId, childKey) ->
            ChoiceDialog(
                title = "调整顺序",
                options = listOf(
                    "top" to "置顶",
                    "up" to "上移",
                    "down" to "下移",
                    "bottom" to "置底",
                ),
                selected = "",
                onDismiss = { sorting = null },
                onSelect = { value ->
                    sorting = null
                    val move = when (value) {
                        "top" -> BranchMove.TOP
                        "up" -> BranchMove.UP
                        "down" -> BranchMove.DOWN
                        else -> BranchMove.BOTTOM
                    }
                    onMoveChild(parentTaskId, childKey, move)
                },
            )
        }
    }
}

@Composable
private fun BranchGraphNode(
    title: String,
    description: String,
    depth: Int,
    onOpen: (() -> Unit)? = null,
) {
    val colors = TodoTheme.colors
    val level = depth.coerceIn(0, 5)
    val shape = RoundedCornerShape(Tokens.Radius.md)
    Row(
        modifier = Modifier.fillMaxWidth().drawBehind {
            if (level > 0) {
                val start = (level * 12).dp.toPx()
                val end = start + 12.dp.toPx()
                drawLine(colors.border2, Offset(start, 0f), Offset(start, size.height / 2), 1.dp.toPx())
                drawLine(colors.border2, Offset(start, size.height / 2), Offset(end, size.height / 2), 1.dp.toPx())
            }
        }.padding(start = (if (level == 0) 0 else (level + 1) * 12).dp, top = 4.dp, bottom = 4.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().clip(shape).background(colors.bg)
                .border(1.dp, if (level == 0) colors.primary else colors.border2, shape)
                .then(if (onOpen == null) Modifier else Modifier.clickable(onClick = onOpen))
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Text(title, style = Tokens.Type.body, color = colors.text)
            if (description.isNotEmpty()) Text(description, style = Tokens.Type.meta, color = colors.text2)
        }
    }
}

@Composable
private fun ChildTreeRow(
    row: TaskTreeRow,
    onToggleCollapse: (String) -> Unit,
    onOpenTask: (String) -> Unit,
    onToggleTask: (String, Boolean) -> Unit,
    onToggleStep: (String, SubtaskItem, Boolean) -> Unit,
    sortable: Boolean,
    onSort: (String, String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TodoTheme.colors
    val entry = row.entry
    val indent = (row.depth - 1).coerceIn(0, 5) * 14
    val alpha = if (row.closed) 0.45f else 1f
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = indent.dp)
            .padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when (entry) {
            is TaskChildEntry.Step -> {
                TodoCheckbox(
                    checked = entry.subtask.done,
                    onCheckedChange = { done -> onToggleStep(entry.ownerTaskId, entry.subtask, done) },
                    size = Tokens.Size.miniCheckbox,
                    contentDescription = "清单步骤完成状态",
                )
                Text(
                    text = entry.subtask.text,
                    style = Tokens.Type.body,
                    color = colors.text3.copy(alpha = alpha),
                    textDecoration = if (entry.subtask.done) TextDecoration.LineThrough else null,
                    modifier = Modifier.weight(1f),
                )
                Text("步骤", style = Tokens.Type.chip, color = colors.text3.copy(alpha = alpha))
                if (sortable) {
                    SortButton(onClick = { onSort(entry.ownerTaskId, entry.key) })
                }
            }

            is TaskChildEntry.Branch -> {
                val task = entry.task
                if (row.hasChildren) {
                    Icon(
                        imageVector = if (row.collapsed) Icons.Rounded.ChevronRight else Icons.Rounded.ExpandMore,
                        contentDescription = if (row.collapsed) "展开分支" else "折叠分支",
                        tint = colors.text3,
                        modifier = Modifier.size(16.dp).clickable { onToggleCollapse(task.id) },
                    )
                } else {
                    Spacer(Modifier.width(16.dp))
                }
                Spacer(Modifier.width(4.dp))
                TodoCheckbox(
                    checked = task.done,
                    onCheckedChange = { done -> onToggleTask(task.id, done) },
                    size = Tokens.Size.miniCheckbox,
                    contentDescription = "子任务完成状态",
                )
                Text(
                    text = task.title,
                    style = Tokens.Type.body,
                    color = if (task.done) colors.text3.copy(alpha = alpha) else colors.text.copy(alpha = alpha),
                    textDecoration = if (task.done) TextDecoration.LineThrough else null,
                    modifier = Modifier.weight(1f),
                )
                if (row.closed) {
                    StatusBadge(text = if (task.branchEnabled) "上级关闭" else "已关闭", bg = colors.track, fg = colors.text3)
                    Spacer(Modifier.width(6.dp))
                }
                if (task.progressTotal > 0) {
                    Text(
                        "${task.progressDone}/${task.progressTotal}",
                        style = Tokens.Type.chip,
                        color = colors.text3,
                    )
                    Spacer(Modifier.width(6.dp))
                }
                val sortingParentId = task.parentId
                if (sortable && sortingParentId != null) {
                    SortButton(onClick = { onSort(sortingParentId, entry.key) })
                }
                Icon(
                    Icons.Rounded.ChevronRight,
                    contentDescription = "打开子任务",
                    tint = colors.text3,
                    modifier = Modifier.size(16.dp).clickable { onOpenTask(task.id) },
                )
            }
        }
    }
}

/** 子项排序入口：同一父任务下至少两个直接子项时才出现。 */
@Composable
private fun SortButton(onClick: () -> Unit) {
    val colors = TodoTheme.colors
    Icon(
        imageVector = Icons.Rounded.SwapVert,
        contentDescription = "调整顺序",
        tint = colors.text3,
        modifier = Modifier
            .size(16.dp)
            .clip(RoundedCornerShape(Tokens.Radius.sm))
            .clickable(onClick = onClick),
    )
    Spacer(Modifier.width(6.dp))
}

/** 行所属的父任务：清单步骤挂在拥有它的任务下，完整子任务看有效父边。 */
private fun parentIdOf(row: TaskTreeRow): String? = when (val entry = row.entry) {
    is TaskChildEntry.Step -> entry.ownerTaskId
    is TaskChildEntry.Branch -> entry.task.parentId
}

/**
 * 该行是否提供排序入口（菜单与长按拖拽共用这个判据）。
 *
 * 排序规则只来自 [BranchOrdering]：界面不解释位置数值，只判断「同一父任务下是否
 * 至少有两个直接子项」——唯一子项的移动没有任何含义。
 */
private fun canSort(row: TaskTreeRow, tasks: List<TaskItem>): Boolean {
    val parentId = parentIdOf(row) ?: return false
    val parent = tasks.firstOrNull { it.id == parentId } ?: return false
    return BranchOrdering.directChildren(parent, tasks).size > 1
}

private fun viewLabel(view: String?): String = when (TaskViewModes.normalize(view)) {
    TaskViewModes.LIST -> "列表"
    TaskViewModes.GRAPH -> "流程图"
    else -> "跟随个人默认"
}

@Composable
private fun NotesCard(notes: String, onNotesChange: (String) -> Unit) {
    val colors = TodoTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(Tokens.Radius.lg))
            .background(colors.card)
            .border(1.dp, colors.border2, RoundedCornerShape(Tokens.Radius.lg))
            .padding(16.dp),
    ) {
        Text("备注", style = Tokens.Type.section, color = colors.text)
        Spacer(Modifier.height(8.dp))
        BasicTextField(
            value = notes,
            onValueChange = onNotesChange,
            modifier = Modifier.fillMaxWidth().height(72.dp),
            textStyle = Tokens.Type.body.copy(color = colors.text),
            decorationBox = { inner ->
                if (notes.isEmpty()) {
                    Text("点击添加备注…", style = Tokens.Type.body, color = colors.text3)
                }
                inner()
            },
        )
    }
}

@Composable
private fun DetailButton(
    text: String,
    primary: Boolean,
    danger: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val colors = TodoTheme.colors
    val background = when {
        primary -> colors.primary
        danger -> colors.danger50
        else -> colors.card
    }
    val border = when {
        primary -> colors.primary
        danger -> colors.dangerBorder
        else -> colors.border
    }
    val content = when {
        primary -> colors.onPrimary
        danger -> colors.danger
        else -> colors.text2
    }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(Tokens.Radius.sm))
            .background(background)
            .border(1.dp, border, RoundedCornerShape(Tokens.Radius.sm))
            .clickable(onClick = onClick)
            .padding(vertical = 11.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = Tokens.Type.section, color = content)
    }
}

@Composable
private fun ChoiceDialog(
    title: String,
    options: List<Pair<String, String>>,
    selected: String,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
) {
    val colors = TodoTheme.colors
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.card,
        title = { Text(title, style = Tokens.Type.pageTitle, color = colors.text) },
        text = {
            Column {
                options.forEach { (value, label) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Tokens.Radius.sm))
                            .background(if (value == selected) colors.primary50 else Color.Transparent)
                            .clickable { onSelect(value) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(label, style = Tokens.Type.body, color = colors.text)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭", color = colors.text2) }
        },
    )
}

@Composable
private fun CategoriesDialog(
    state: TaskDetailUiState,
    onToggle: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = TodoTheme.colors
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.card,
        title = { Text("分类（系统级）", style = Tokens.Type.pageTitle, color = colors.text) },
        text = {
            Column {
                Text(
                    "任务至少需要一个分类，可多选。",
                    style = Tokens.Type.body,
                    color = colors.text3,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
                state.categories.forEach { category ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onToggle(category.id) }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TodoCheckbox(
                            checked = state.categoryIds.contains(category.id),
                            onCheckedChange = { onToggle(category.id) },
                            size = Tokens.Size.miniCheckbox,
                            contentDescription = null,
                        )
                        TagChip(category.name, category.bg, category.fg)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成", color = colors.primary) }
        },
    )
}

@Composable
private fun TagsDialog(
    state: TaskDetailUiState,
    onToggle: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = TodoTheme.colors
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.card,
        title = { Text("标签", style = Tokens.Type.pageTitle, color = colors.text) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (state.userTags.isEmpty()) {
                    Text("当前工作区还没有附加标签", style = Tokens.Type.body, color = colors.text3)
                }
                state.userTags.forEach { tag ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onToggle(tag.id) }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TodoCheckbox(
                            checked = state.tagIds.contains(tag.id),
                            onCheckedChange = { onToggle(tag.id) },
                            size = Tokens.Size.miniCheckbox,
                            contentDescription = null,
                        )
                        TagChip(tag.name, tag.bg, tag.fg)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成", color = colors.primary) }
        },
    )
}
