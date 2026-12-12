package com.todo.android.feature.recurrence

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.todo.android.core.designsystem.DateTimePickerDialog
import com.todo.android.core.designsystem.EmptyState
import com.todo.android.core.designsystem.SkeletonScreen
import com.todo.android.core.designsystem.TimeText
import com.todo.android.core.designsystem.TodoTheme
import com.todo.android.core.designsystem.TodoToast
import com.todo.android.core.designsystem.Tokens
import com.todo.android.core.domain.PlanAction
import com.todo.android.core.domain.PlanRun
import com.todo.android.core.domain.PlanStatus
import com.todo.android.core.domain.PlanRunRequest
import com.todo.android.core.domain.PlanRunRequestPolicy
import com.todo.android.core.domain.ExecutorKind
import com.todo.android.core.domain.RecurrencePlan
import kotlinx.coroutines.delay

/**
 * 重演计划详情。
 *
 * 展示执行方、状态与原因、额度、下次触发和最近轮次，并提供暂停/恢复、手动运行、
 * 追加额度、删除、执行方交接与「用本机设备提交一轮」。
 */
@Composable
fun RecurrencePlanDetailScreen(
    workspaceId: String,
    planId: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: RecurrenceDetailViewModel = viewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val colors = TodoTheme.colors
    val now = TimeText.now()
    var quotaDialog by remember { mutableStateOf(false) }
    var deadlineDialog by remember { mutableStateOf(false) }
    var deleteDialog by remember { mutableStateOf(false) }
    var executorDialog by remember { mutableStateOf(false) }
    var quotaText by remember { mutableStateOf("3") }
    var quotaResume by remember { mutableStateOf(false) }

    LaunchedEffect(workspaceId, planId) { viewModel.start(workspaceId, planId) }
    LaunchedEffect(state.deleted) {
        if (state.deleted) onBack()
    }
    LaunchedEffect(state.toast) {
        if (state.toast != null) {
            delay(2_200)
            viewModel.showToast(null)
        }
    }

    Box(modifier = modifier.fillMaxSize().background(colors.bg)) {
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
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = state.plan?.name ?: "重演计划",
                        style = Tokens.Type.pageTitle,
                        color = colors.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    state.plan?.let { plan ->
                        Text(
                            text = "${plan.executor.displayName()}执行 · ${plan.status.label}",
                            style = Tokens.Type.meta,
                            color = colors.text3,
                        )
                    }
                }
            }

            val plan = state.plan
            when {
                state.loading && plan == null -> SkeletonScreen(modifier = Modifier.padding(top = 12.dp))

                state.error != null && plan == null -> EmptyState(
                    title = state.error.orEmpty(),
                    actionLabel = "重试",
                    onAction = { viewModel.refresh() },
                )

                plan == null -> EmptyState(
                    title = "计划不存在或已被删除",
                    actionLabel = "返回",
                    onAction = onBack,
                )

                else -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 96.dp),
                ) {
                    item { StatusSection(plan) }
                    item {
                        InfoSection(
                            title = "执行方",
                            rows = buildList {
                                add("当前执行方" to plan.executor.displayName())
                                add("执行版本" to "第 ${plan.executor.epoch} 版")
                                plan.pendingExecutor?.let { pending ->
                                    add("交接目标" to pending.displayName())
                                }
                            },
                        )
                    }
                    item {
                        InfoSection(
                            title = "额度",
                            rows = buildList {
                                add("已用次数" to plan.quotaLabel)
                                add("剩余" to (plan.remainingQuota?.let { "$it 次" } ?: "不限"))
                                plan.untilAt?.takeIf { it.isNotBlank() }?.let { add("截止时间" to it) }
                            },
                        )
                    }
                    item {
                        InfoSection(
                            title = "触发",
                            rows = listOf(
                                "规则" to PlanTimeFormat.triggerLabel(plan.isCron, plan.cron, plan.timezone),
                                "下次触发" to PlanTimeFormat.nextDueHint(plan.nextDueAtMs, now, plan.isCron),
                                "上一轮未结束" to if (plan.skipIfRunning) "跳过本轮" else "继续生成",
                            ),
                        )
                    }
                    val cron = plan.cron
                    val zone = plan.timezone
                    if (plan.status.runnable && plan.isCron && cron != null && zone != null) {
                        item {
                            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                                SchedulePreview(
                                    workspaceId, cron, zone, plan.untilAt,
                                    plan.remainingQuota?.toString().orEmpty(), viewModel::previewSchedule,
                                )
                            }
                        }
                    }
                    item {
                        InfoSection(
                            title = "本机调度",
                            rows = LocalScheduleText.rows(
                                availability = viewModel.localScheduleAvailability(),
                                schedule = state.localSchedule,
                                nowMs = now,
                            ),
                        )
                    }
                    item {
                        ActionsSection(
                            plan = plan,
                            state = state,
                            availability = viewModel::availability,
                            onPause = viewModel::pause,
                            onConfirmPause = viewModel::confirmPause,
                            onExtendDeadline = { deadlineDialog = true },
                            onResume = viewModel::resume,
                            onRun = viewModel::requestRun,
                            onAddQuota = { quotaDialog = true },
                            onTransfer = { executorDialog = true },
                            onSubmitFromDevice = viewModel::submitFromDevice,
                            onRequestExecutorRun = viewModel::requestRun,
                            onDelete = { deleteDialog = true },
                        )
                    }
                    if (state.requests.isNotEmpty()) {
                        item {
                            RunRequestsSection(
                                requests = state.requests,
                                now = now,
                                busy = state.busy,
                                onCancel = viewModel::cancelRunRequest,
                            )
                        }
                    }
                    item {
                        Text(
                            "最近轮次",
                            style = Tokens.Type.section,
                            color = colors.text,
                            modifier = Modifier.padding(top = 12.dp, bottom = 6.dp, start = 4.dp),
                        )
                    }
                    if (state.runs.isEmpty()) {
                        item {
                            Text(
                                "还没有轮次。手动运行或等到下一次触发后会出现在这里。",
                                style = Tokens.Type.meta,
                                color = colors.text3,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                            )
                        }
                    } else {
                        items(state.runs, key = { it.runId }) { run ->
                            RunRow(run = run, now = now)
                        }
                    }
                }
            }
        }

        TodoToast(
            message = state.toast,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 40.dp),
        )
    }

    if (deadlineDialog) {
        val current = state.plan?.untilAt
        DateTimePickerDialog(
            title = "延长截止时间",
            initialIso = current,
            onDismiss = { deadlineDialog = false },
            onConfirm = { iso ->
                val selected = TimeText.parse(iso)?.toEpochMilli()
                if (iso == null || selected == null || selected <= maxOf(TimeText.now(), TimeText.parse(current)?.toEpochMilli() ?: 0L)) {
                    viewModel.showToast("请选择晚于当前截止时间的未来日期")
                } else {
                    viewModel.extendDeadline(iso)
                    deadlineDialog = false
                }
            },
        )
    }

    if (quotaDialog) {
        AlertDialog(
            onDismissRequest = { quotaDialog = false },
            containerColor = colors.card,
            title = { Text("追加次数", style = Tokens.Type.pageTitle, color = colors.text) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = quotaText,
                        onValueChange = { input -> quotaText = input.filter { it.isDigit() }.take(5) },
                        label = { Text("追加多少次（正整数）") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        textStyle = Tokens.Type.body.copy(color = colors.text),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "追加后一并恢复计划",
                            style = Tokens.Type.meta,
                            color = colors.text2,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(checked = quotaResume, onCheckedChange = { quotaResume = it })
                    }
                    Text(
                        "追加是在历史累计量上加额度；恢复本身不会立刻生成任务。",
                        style = Tokens.Type.meta,
                        color = colors.text3,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !state.busy,
                    onClick = {
                        quotaDialog = false
                        val deadlineOpen = TimeText.parse(state.plan?.untilAt)?.toEpochMilli()
                            ?.let { it > TimeText.now() } ?: true
                        viewModel.addQuota(quotaText.toIntOrNull() ?: 0, quotaResume && deadlineOpen)
                    },
                ) {
                    Text("追加", color = colors.primary)
                }
            },
            dismissButton = {
                TextButton(onClick = { quotaDialog = false }) { Text("取消", color = colors.text2) }
            },
        )
    }

    if (deleteDialog) {
        AlertDialog(
            onDismissRequest = { deleteDialog = false },
            containerColor = colors.card,
            title = { Text("删除计划", style = Tokens.Type.pageTitle, color = colors.text) },
            text = {
                Text(
                    "删除后计划定义与控制记录都会被移除，已生成的轮次任务仍保留在待办里。",
                    style = Tokens.Type.body,
                    color = colors.text2,
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !state.busy,
                    onClick = {
                        deleteDialog = false
                        viewModel.deletePlan()
                    },
                ) {
                    Text("删除", color = colors.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteDialog = false }) { Text("取消", color = colors.text2) }
            },
        )
    }

    if (executorDialog && state.plan != null) {
        ExecutorDialog(
            plan = state.plan!!,
            state = state,
            onDismiss = { executorDialog = false },
            onRequestServer = {
                executorDialog = false
                viewModel.requestServerExecutor()
            },
            onRequestThisDevice = {
                executorDialog = false
                viewModel.requestThisDeviceExecutor()
            },
            onConfirm = {
                executorDialog = false
                viewModel.confirmTransfer()
            },
            onAbort = {
                executorDialog = false
                viewModel.abortTransfer()
            },
        )
    }
}

@Composable
private fun StatusSection(plan: RecurrencePlan) {
    val colors = TodoTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Tokens.Radius.md))
            .background(colors.card)
            .border(1.dp, colors.border2, RoundedCornerShape(Tokens.Radius.md))
            .padding(horizontal = 12.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PlanStatusBadge(plan)
            Text(
                text = plan.executor.displayName(),
                style = Tokens.Type.meta,
                color = colors.text3,
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(text = plan.statusHint, style = Tokens.Type.body, color = colors.text2)
        val pending = plan.pendingExecutor
        if (plan.isTransferring && pending != null) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = "等待交接确认：目标 ${pending.displayName()}。确认后才切换执行方。",
                style = Tokens.Type.meta,
                color = colors.warningFg,
            )
        }
    }
}

@Composable
private fun InfoSection(title: String, rows: List<Pair<String, String>>) {
    val colors = TodoTheme.colors
    Column(modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) {
        SectionLabel(title)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp)
                .clip(RoundedCornerShape(Tokens.Radius.md))
                .background(colors.card)
                .border(1.dp, colors.border2, RoundedCornerShape(Tokens.Radius.md))
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            rows.forEach { (label, value) ->
                Row(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                    Text(text = label, style = Tokens.Type.meta, color = colors.text3, modifier = Modifier.width(96.dp))
                    Text(text = value, style = Tokens.Type.meta, color = colors.text2, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun ActionsSection(
    plan: RecurrencePlan,
    state: RecurrenceDetailUiState,
    availability: (PlanAction) -> com.todo.android.core.domain.PlanActionAvailability,
    onPause: () -> Unit,
    onConfirmPause: () -> Unit,
    onExtendDeadline: () -> Unit,
    onResume: () -> Unit,
    onRun: () -> Unit,
    onAddQuota: () -> Unit,
    onTransfer: () -> Unit,
    onSubmitFromDevice: () -> Unit,
    onRequestExecutorRun: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = TodoTheme.colors
    Column(modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) {
        SectionLabel("操作")
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp)
                .clip(RoundedCornerShape(Tokens.Radius.md))
                .background(colors.card)
                .border(1.dp, colors.border2, RoundedCornerShape(Tokens.Radius.md)),
        ) {
            val localExecutor = plan.executor.kind == ExecutorKind.DEVICE && plan.executor.id == state.thisDeviceId
            val deadlineOpen = TimeText.parse(plan.untilAt)?.toEpochMilli()?.let { it > TimeText.now() } ?: true
            when {
                plan.status == PlanStatus.ACTIVE -> ActionRow(
                    title = "暂停计划",
                    description = "暂停期间的定时点不会补建",
                    enabled = state.canEdit && !state.busy,
                    onClick = onPause,
                )
                plan.status == PlanStatus.PAUSE_REQUESTED && localExecutor -> ActionRow(
                    title = "确认暂停",
                    description = "由本机确认暂停计划",
                    enabled = state.canEdit && !state.busy,
                    onClick = onConfirmPause,
                )
                (plan.status == PlanStatus.PAUSED || plan.status == PlanStatus.EXHAUSTED) &&
                    deadlineOpen && plan.remainingQuota != 0 -> ActionRow(
                    title = "恢复计划",
                    description = "从恢复时间计算下一次触发",
                    enabled = state.canEdit && !state.busy,
                    onClick = onResume,
                )
            }
            if (plan.status.runnable && plan.executor.kind == ExecutorKind.SERVER) {
                ActionRow(
                    title = "手动运行一轮",
                    description = "由服务器执行",
                    enabled = state.canEdit && !state.busy,
                    onClick = onRun,
                )
            }
            if (plan.untilAt != null) {
                ActionRow(
                    title = "延长截止时间",
                    description = "设置新的停止时间",
                    enabled = state.canEdit && !state.busy,
                    onClick = onExtendDeadline,
                )
            }
            // 执行方是另一台设备时才出现：本机没有设备持有证明，只能把请求排进队列。
            val requestExecutor = availability(PlanAction.REQUEST_EXECUTOR_RUN)
            if (plan.executor.kind == ExecutorKind.DEVICE &&
                plan.executor.id != state.thisDeviceId.ifBlank { null }
            ) {
                ActionRow(
                    title = "请求执行方运行",
                    description = if (state.thisDeviceId.isBlank()) {
                        "执行方是设备：请求会排队，等它上线后处理"
                    } else {
                        "执行方是另一台设备：请求排队后由它拉取处理，可随时取消"
                    },
                    enabled = requestExecutor.allowed && !state.busy,
                    hint = requestExecutor.reason,
                    onClick = onRequestExecutorRun,
                )
            }
            if (plan.countLimit != null) {
                ActionRow(
                    title = "追加额度",
                    description = "在现有上限上增加次数",
                    enabled = availability(PlanAction.ADD_QUOTA).allowed && !state.busy,
                    hint = availability(PlanAction.ADD_QUOTA).reason,
                    onClick = onAddQuota,
                )
            }
            val transferRequest = availability(PlanAction.TRANSFER_REQUEST)
            val transferConfirm = availability(PlanAction.TRANSFER_CONFIRM)
            val transferAbort = availability(PlanAction.TRANSFER_ABORT)
            ActionRow(
                title = if (plan.isTransferring) "执行方交接（待确认）" else "切换执行方",
                description = if (plan.isTransferring) {
                    "等待确认：确认后才切换执行方，或放弃本次交接"
                } else {
                    "服务器与设备之间交接：先请求，确认后才切换"
                },
                enabled = (transferRequest.allowed || transferConfirm.allowed || transferAbort.allowed) && !state.busy,
                hint = transferRequest.reason ?: transferConfirm.reason,
                onClick = onTransfer,
            )
            val deviceAvailability = availability(PlanAction.SUBMIT_FROM_DEVICE)
            ActionRow(
                title = "用本机设备提交一轮",
                description = if (state.capability?.isAvailable == true) {
                    "本机是执行方时可直接在本地生成整轮"
                } else {
                    state.deviceExecutionHint
                },
                enabled = deviceAvailability.allowed && !state.busy,
                hint = deviceAvailability.reason,
                onClick = onSubmitFromDevice,
            )
            ActionRow(
                title = "删除计划",
                description = "移除计划定义与控制记录，已生成的轮次任务保留",
                enabled = availability(PlanAction.DELETE).allowed && !state.busy,
                hint = availability(PlanAction.DELETE).reason,
                danger = true,
                onClick = onDelete,
            )
        }
    }
}

/**
 * 待处理的手动请求（协议 19.5）。
 *
 * 只有等待中的请求给出取消入口：已处理/已取消的请求服务端会原样返回，
 * 再点一次只会得到「已处理」，因此界面上直接不提供。
 */
@Composable
private fun RunRequestsSection(
    requests: List<PlanRunRequest>,
    now: Long,
    busy: Boolean,
    onCancel: (String) -> Unit,
) {
    val colors = TodoTheme.colors
    Column(modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) {
        SectionLabel(PlanRunRequestPolicy.sectionTitle(requests))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp)
                .clip(RoundedCornerShape(Tokens.Radius.md))
                .background(colors.card)
                .border(1.dp, colors.border2, RoundedCornerShape(Tokens.Radius.md)),
        ) {
            requests.forEach { request ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = request.statusLabel,
                            style = Tokens.Type.meta,
                            color = if (request.pending) colors.text else colors.text3,
                        )
                        Text(
                            text = PlanTimeFormat.runTimeLabel(request.createdAtMs, now),
                            style = Tokens.Type.meta,
                            color = colors.text3,
                        )
                    }
                    if (PlanRunRequestPolicy.cancelable(request) && !busy) {
                        Text(
                            text = "取消",
                            style = Tokens.Type.chip,
                            color = colors.danger,
                            modifier = Modifier
                                .clip(RoundedCornerShape(Tokens.Radius.sm))
                                .clickable { onCancel(request.requestId) }
                                .padding(horizontal = 2.dp, vertical = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ActionRow(
    title: String,
    description: String,
    enabled: Boolean,
    hint: String? = null,
    onClick: () -> Unit,
    danger: Boolean = false,
) {
    val colors = TodoTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(
            text = title,
            style = Tokens.Type.section,
            color = when {
                !enabled -> colors.text3
                danger -> colors.danger
                else -> colors.text
            },
        )
        Text(
            text = if (!enabled && !hint.isNullOrBlank()) hint else description,
            style = Tokens.Type.meta,
            color = colors.text3,
        )
    }
}

@Composable
private fun RunRow(run: PlanRun, now: Long) {
    val colors = TodoTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp)
            .clip(RoundedCornerShape(Tokens.Radius.md))
            .background(colors.card)
            .border(1.dp, colors.border2, RoundedCornerShape(Tokens.Radius.md))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = PlanTimeFormat.runTimeLabel(run.scheduledAtMs, now),
                style = Tokens.Type.meta,
                color = colors.text,
            )
            Text(
                text = buildString {
                    append(run.triggerLabel)
                    append(" · ")
                    append(run.statusLabel)
                    run.rootTaskId?.takeIf { it.isNotBlank() }?.let {
                        append(" · 根任务 ")
                        append(it)
                    }
                },
                style = Tokens.Type.meta,
                color = colors.text3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ExecutorDialog(
    plan: RecurrencePlan,
    state: RecurrenceDetailUiState,
    onDismiss: () -> Unit,
    onRequestServer: () -> Unit,
    onRequestThisDevice: () -> Unit,
    onConfirm: () -> Unit,
    onAbort: () -> Unit,
) {
    val colors = TodoTheme.colors
    val transferring = plan.isTransferring
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.card,
        title = { Text("切换执行方", style = Tokens.Type.pageTitle, color = colors.text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "当前：${plan.executor.displayName()}（第 ${plan.executor.epoch} 版）",
                    style = Tokens.Type.meta,
                    color = colors.text2,
                )
                if (transferring) {
                    Text(
                        "交接进行中：确认后才切换到 ${plan.pendingExecutor?.displayName() ?: "目标执行方"}，"
                            + "原执行方未确认前不会自动切换。",
                        style = Tokens.Type.meta,
                        color = colors.warningFg,
                    )
                    TextButton(onClick = onConfirm) { Text("确认切换", color = colors.primary) }
                    TextButton(onClick = onAbort) { Text("放弃交接", color = colors.text2) }
                } else {
                    Text(
                        "请求后计划进入等待交接状态并停止调度；只有工作区所有者可以操作。",
                        style = Tokens.Type.meta,
                        color = colors.text3,
                    )
                    TextButton(
                        enabled = !state.busy && plan.executor.kind != com.todo.android.core.domain.ExecutorKind.SERVER,
                        onClick = onRequestServer,
                    ) {
                        Text("请求改为服务器执行", color = colors.primary)
                    }
                    TextButton(
                        enabled = (state.capability?.isAvailable == true) && state.thisDeviceId.isNotBlank(),
                        onClick = onRequestThisDevice,
                    ) {
                        Text(
                            text = if (state.thisDeviceId.isBlank()) "请求改为本机执行（未取得设备标识）" else "请求改为本机执行",
                            color = colors.primary,
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭", color = colors.text2) }
        },
    )
}
