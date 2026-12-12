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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.todo.android.core.data.schedule.CandidateRecord
import com.todo.android.core.designsystem.EmptyState
import com.todo.android.core.designsystem.SkeletonScreen
import com.todo.android.core.designsystem.StatusBadge
import com.todo.android.core.designsystem.TodoTheme
import com.todo.android.core.designsystem.TodoToast
import com.todo.android.core.designsystem.Tokens
import com.todo.android.core.domain.RecurrencePlan
import com.todo.android.core.domain.PlanRunRequest
import com.todo.android.core.domain.PlanRunRequestPolicy
import kotlinx.coroutines.delay

/**
 * 重演计划列表。
 *
 * 只读服务端 HTTP 数据；计划不进 op_log，因此这里也不会触发同步写入。
 */
@Composable
fun RecurrencePlansScreen(
    workspaceId: String,
    onBack: () -> Unit,
    onOpenPlan: (String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: RecurrencePlansViewModel = viewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val colors = TodoTheme.colors
    val now = com.todo.android.core.designsystem.TimeText.now()
    // 「查看草稿」「丢弃草稿」的当前目标计划；null 表示弹窗关闭。
    var draftPlanId by remember { mutableStateOf<String?>(null) }
    var discardPlanId by remember { mutableStateOf<String?>(null) }
    var createOpen by remember(workspaceId) { mutableStateOf(false) }
    val openCreate = {
        viewModel.preparePlanForm()
        createOpen = true
    }

    LaunchedEffect(state.createdPlanId) {
        if (state.createdPlanId != null) createOpen = false
    }
    if (createOpen && state.canEdit) {
        RecurrenceCreateSheet(
            state = state,
            onLoadTemplates = viewModel::loadPlanTemplates,
            onPreviewSchedule = viewModel::previewSchedule,
            onCreate = viewModel::createPlan,
            onDismiss = { createOpen = false },
        )
    }

    LaunchedEffect(workspaceId) { viewModel.start(workspaceId) }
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
                    Text("重演计划", style = Tokens.Type.pageTitle, color = colors.text)
                    Text(
                        text = buildString {
                            append(state.workspaceName.ifBlank { "当前工作区" })
                            append(" · ")
                            append(state.rows.size)
                            append(" 个计划")
                        },
                        style = Tokens.Type.meta,
                        color = colors.text3,
                    )
                }
                if (state.signedIn && state.canEdit) {
                    TextButton(onClick = openCreate) { Text("新建计划") }
                }
            }

            // 本机不能执行时把原因摆在顶部：避免用户以为「按钮坏了」。
            if (state.capability != null && !state.capability!!.isAvailable) {
                Text(
                    text = "本机只能管理计划或手动请求：${state.deviceExecutionHint}",
                    style = Tokens.Type.meta,
                    color = colors.warningFg,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .clip(RoundedCornerShape(Tokens.Radius.sm))
                        .background(colors.warning50)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                )
            }

            when {
                !state.signedIn -> EmptyState(
                    title = "计划管理需要登录服务器",
                    hint = "登录后可以查看重演计划、暂停或手动请求一轮",
                    actionLabel = "返回",
                    onAction = onBack,
                )

                state.loading && state.rows.isEmpty() -> SkeletonScreen(
                    modifier = Modifier.padding(top = 12.dp),
                )

                state.error != null && state.rows.isEmpty() -> EmptyState(
                    title = state.error.orEmpty(),
                    actionLabel = "重试",
                    onAction = { viewModel.refresh() },
                )

                state.rows.isEmpty() -> EmptyState(
                    title = "还没有重演计划",
                    actionLabel = if (state.canEdit) "新建计划" else "刷新",
                    onAction = { if (state.canEdit) openCreate() else viewModel.refresh() },
                )

                else -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 96.dp),
                ) {
                    item {
                        Text(
                            text = LocalScheduleText.summary(
                                availability = state.localScheduleAvailability,
                                schedule = state.localSchedule,
                                nowMs = now,
                            ),
                            style = Tokens.Type.meta,
                            color = if (state.localScheduleAvailability.isEnabled) {
                                colors.text3
                            } else {
                                colors.warningFg
                            },
                            modifier = Modifier.padding(top = 4.dp, bottom = 8.dp, start = 4.dp),
                        )
                    }
                    items(state.rows, key = { it.plan.planId }) { row ->
                        PlanCard(
                            row = row,
                            candidate = state.candidateFor(row.plan.planId),
                            requests = state.requests[row.plan.planId].orEmpty(),
                            localRequestIds = state.localRequestIds,
                            canRequestExecutor = state.canRequestExecutor(row.plan),
                            now = now,
                            onClick = { onOpenPlan(row.plan.planId) },
                            onViewDraft = { draftPlanId = row.plan.planId },
                            onDiscardDraft = { discardPlanId = row.plan.planId },
                            onRequestExecutorRun = { viewModel.requestExecutorRun(row.plan.planId) },
                            onCancelRequest = { requestId ->
                                viewModel.cancelRunRequest(row.plan.planId, requestId)
                            },
                        )
                    }
                    item {
                        Text(
                            "暂停、追加额度和切换执行方在计划详情里完成。",
                            style = Tokens.Type.meta,
                            color = colors.text3,
                            modifier = Modifier.padding(top = 8.dp, start = 4.dp),
                        )
                    }
                }
            }
        }

        // 候选草稿：只展示元数据（节点数、模板修订、错误码、生成时间），从不展示任务正文。
        val draftRecord = draftPlanId?.let { state.candidateFor(it) }
        if (draftRecord != null && draftRecord.isDraft) {
            AlertDialog(
                onDismissRequest = { draftPlanId = null },
                containerColor = colors.card,
                title = { Text("候选草稿", style = Tokens.Type.pageTitle, color = colors.text) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = state.rows.firstOrNull { row -> row.plan.planId == draftRecord.planId }
                                ?.plan?.name ?: draftRecord.planId,
                            style = Tokens.Type.body,
                            color = colors.text2,
                        )
                        LocalScheduleText.draftRows(draftRecord, now).forEach { (label, value) ->
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(label, style = Tokens.Type.meta, color = colors.text3)
                                Text(value, style = Tokens.Type.meta, color = colors.text2)
                            }
                        }
                        Text(
                            text = "草稿只保存在本机，界面不展示任务正文；修改计划来源后可以重新生成候选。",
                            style = Tokens.Type.meta,
                            color = colors.text3,
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = { draftPlanId = null }) { Text("关闭", color = colors.primary) }
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            draftPlanId = null
                            discardPlanId = draftRecord.planId
                        },
                    ) {
                        Text("丢弃草稿", color = colors.danger)
                    }
                },
            )
        }

        // 丢弃只清本地草稿；已提交的轮次在服务端，弹窗里必须说清楚不会被删。
        discardPlanId?.let { planId ->
            AlertDialog(
                onDismissRequest = { discardPlanId = null },
                containerColor = colors.card,
                title = { Text("丢弃候选草稿", style = Tokens.Type.pageTitle, color = colors.text) },
                text = {
                    Text(
                        text = "丢弃后本机不再保留该计划的候选草稿；已提交的轮次和已生成的任务不受影响。",
                        style = Tokens.Type.body,
                        color = colors.text2,
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            discardPlanId = null
                            viewModel.discardDraft(planId)
                        },
                    ) {
                        Text("丢弃草稿", color = colors.danger)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { discardPlanId = null }) { Text("取消", color = colors.text2) }
                },
            )
        }

        TodoToast(
            message = state.toast,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 40.dp),
        )
    }
}

@Composable
private fun PlanCard(
    row: PlanRow,
    candidate: CandidateRecord?,
    requests: List<PlanRunRequest>,
    localRequestIds: Set<String>,
    canRequestExecutor: Boolean,
    now: Long,
    onClick: () -> Unit,
    onViewDraft: () -> Unit,
    onDiscardDraft: () -> Unit,
    onRequestExecutorRun: () -> Unit,
    onCancelRequest: (String) -> Unit,
) {
    val colors = TodoTheme.colors
    val plan = row.plan
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp)
            .clip(RoundedCornerShape(Tokens.Radius.md))
            .background(colors.card)
            .border(1.dp, colors.border2, RoundedCornerShape(Tokens.Radius.md))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = plan.name,
                style = Tokens.Type.section,
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            PlanStatusBadge(plan)
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = plan.statusHint,
            style = Tokens.Type.meta,
            color = colors.text3,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                text = "执行方：${plan.executor.displayName()}",
                style = Tokens.Type.meta,
                color = colors.text2,
            )
            Text(text = plan.quotaLabel, style = Tokens.Type.meta, color = colors.text2)
        }
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(
                Icons.Rounded.Schedule,
                contentDescription = null,
                tint = colors.text3,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = buildString {
                    append("下次触发：")
                    append(PlanTimeFormat.nextDueHint(plan.nextDueAtMs, now, plan.isCron))
                    append(" · 已跑 ")
                    append(plan.runCount)
                    append(" 轮")
                },
                style = Tokens.Type.meta,
                color = colors.text3,
            )
        }
        row.latestRun?.let { run ->
            Spacer(Modifier.height(2.dp))
            Text(
                text = "最近一轮：${PlanTimeFormat.runTimeLabel(run.scheduledAtMs, now)} · ${run.statusLabel}",
                style = Tokens.Type.meta,
                color = colors.text3,
            )
        }
        // 候选状态：最近一次生成结果、失败原因与本地草稿；没生成过就不占位。
        LocalScheduleText.candidateLine(candidate, now)?.let { line ->
            Spacer(Modifier.height(2.dp))
            Text(
                text = line,
                style = Tokens.Type.meta,
                color = if (candidate?.isDraft == true) colors.warning else colors.text3,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        // 有草稿才给入口：查看只显示元数据（节点数、模板修订、错误码、生成时间），
        // 丢弃只清本地草稿（不清已提交轮次）。没有草稿时不占位置。
        if (candidate?.isDraft == true) {
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                Text(
                    text = "查看草稿",
                    style = Tokens.Type.chip,
                    color = colors.primary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(Tokens.Radius.sm))
                        .clickable(onClick = onViewDraft)
                        .padding(horizontal = 2.dp, vertical = 4.dp),
                )
                Text(
                    text = "丢弃草稿",
                    style = Tokens.Type.chip,
                    color = colors.danger,
                    modifier = Modifier
                        .clip(RoundedCornerShape(Tokens.Radius.sm))
                        .clickable(onClick = onDiscardDraft)
                        .padding(horizontal = 2.dp, vertical = 4.dp),
                )
            }
        }
        // 排队请求（协议 19.5）：执行方是另一台设备时，服务端只把请求排队。
        PlanRunRequestPolicy.summaryLine(requests, localRequestIds)?.let { line ->
            Spacer(Modifier.height(6.dp))
            Text(
                text = line,
                style = Tokens.Type.meta,
                color = colors.primary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val pending = requests.filter { it.pending }
            if (pending.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                    pending.forEach { request ->
                        Text(
                            text = "取消排队",
                            style = Tokens.Type.chip,
                            color = colors.danger,
                            modifier = Modifier
                                .clip(RoundedCornerShape(Tokens.Radius.sm))
                                .clickable { onCancelRequest(request.requestId) }
                                .padding(horizontal = 2.dp, vertical = 4.dp),
                        )
                    }
                }
            }
        }
        // 执行方是另一台设备：列表卡直接给入口，不必先进详情页。
        if (canRequestExecutor) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = "请求执行方运行",
                style = Tokens.Type.chip,
                color = colors.primary,
                modifier = Modifier
                    .clip(RoundedCornerShape(Tokens.Radius.sm))
                    .clickable(onClick = onRequestExecutorRun)
                    .padding(horizontal = 2.dp, vertical = 4.dp),
            )
        }
    }
}

@Composable
internal fun PlanStatusBadge(plan: RecurrencePlan) {
    val colors = TodoTheme.colors
    val (bg: Color, fg: Color) = statusColors(plan, colors)
    StatusBadge(plan.status.label, bg, fg)
}

private fun statusColors(
    plan: RecurrencePlan,
    colors: com.todo.android.core.designsystem.TodoColors,
): Pair<Color, Color> = when (plan.status) {
    com.todo.android.core.domain.PlanStatus.ACTIVE -> colors.success50 to colors.success
    com.todo.android.core.domain.PlanStatus.PAUSED,
    com.todo.android.core.domain.PlanStatus.PAUSE_REQUESTED,
    -> colors.warning50 to colors.warningFg

    com.todo.android.core.domain.PlanStatus.EXHAUSTED,
    com.todo.android.core.domain.PlanStatus.BLOCKED,
    -> colors.danger50 to colors.danger

    com.todo.android.core.domain.PlanStatus.TRANSFERRING -> colors.purple50 to colors.purpleFg
    com.todo.android.core.domain.PlanStatus.UNKNOWN -> colors.border2 to colors.text3
}

/** 供 UI 层统一使用的加粗小标题样式包装。 */
@Composable
internal fun SectionLabel(text: String) {
    val colors = TodoTheme.colors
    Text(text = text, style = Tokens.Type.badge, color = colors.text3, fontWeight = FontWeight.Medium)
}
