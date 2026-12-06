package com.todo.android.feature.ai

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.todo.android.core.ai.AiOperation
import com.todo.android.core.data.settings.AiChannels
import com.todo.android.core.designsystem.InlineWarning
import com.todo.android.core.designsystem.SegmentedControl
import com.todo.android.core.designsystem.StatusBadge
import com.todo.android.core.designsystem.TodoTheme
import com.todo.android.core.designsystem.TodoToast
import com.todo.android.core.designsystem.Tokens
import kotlinx.coroutines.delay

/** 标签页顺序固定为 [API 直连, 网页版 DeepSeek]，与 [AiChannels] 一一对应。 */
private val CHANNEL_OPTIONS = listOf(AiChannels.API, AiChannels.WEB)
private val CHANNEL_LABELS = listOf("API 直连", "网页版 DeepSeek")

@Composable
fun AiScreen(
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: AiViewModel = viewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val colors = TodoTheme.colors
    val clipboard = LocalClipboardManager.current
    var showImagesHint by remember { mutableStateOf(false) }

    // 标签页由持久化的通道决定：上次用网页版，这次打开就直接落在网页版。
    val tab = CHANNEL_OPTIONS.indexOf(state.channel).coerceAtLeast(0)

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(5),
    ) { uris ->
        uris.take(5).forEach(viewModel::addImage)
    }

    // 只有网页通道 + 已复制提示词 + 没有待确认草案时才监听剪贴板。
    rememberWebClipboardWatcher(
        armed = tab == 1 && state.clipboardArmed && state.intent == null,
        onCandidate = viewModel::importFromClipboard,
        clipboard = clipboard,
    )

    LaunchedEffect(Unit) { viewModel.refreshKeyState() }

    // AI 页面打开即把剪贴板切到隔离空间，离开时还原。
    // 用 DisposableEffect 而不是只在 onBack 里收尾：系统返回、进程被回收、
    // 从最近任务划掉都会走到 onDispose，不会把用户剪贴板留在空状态。
    DisposableEffect(Unit) {
        viewModel.enterAiPage()
        onDispose { viewModel.leaveAiPage() }
    }
    LaunchedEffect(state.toast) {
        if (state.toast != null) {
            delay(2200)
            viewModel.showToast(null)
        }
    }

    Box(modifier = modifier.fillMaxSize().background(colors.bg)) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("AI 助手", style = Tokens.Type.pageTitle, color = colors.text)
                Spacer(Modifier.weight(1f))
                Icon(
                    Icons.Rounded.Close,
                    contentDescription = "关闭",
                    tint = colors.text2,
                    modifier = Modifier
                        .size(28.dp)
                        .clip(RoundedCornerShape(Tokens.Radius.sm))
                        .clickable(onClick = onBack)
                        .padding(4.dp),
                )
            }

            Row(modifier = Modifier.padding(horizontal = 16.dp)) {
                SegmentedControl(
                    options = CHANNEL_LABELS,
                    selectedIndex = tab,
                    onSelected = { viewModel.setChannel(CHANNEL_OPTIONS[it]) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (tab == 1) {
                WebBridgePane(
                    state = state,
                    viewModel = viewModel,
                    clipboard = clipboard,
                    onCopyPrompt = { viewModel.buildWebPrompt() },
                )
                // 导入结果用弹窗确认：网页标签页里内嵌 WebView 会占满剩余高度，
                // 页内预览与底部按钮会被挤到屏幕外（导入后「停在预览」就是这么来的）。
                // 按 ui-implementation-spec.md 3.14，写入 op 之前必须先让用户确认。
                // 只对网页通道的导入弹窗：intent 是两条通道共用的 state，
                // 若用户在 API 直连生成了草案再切过来，不该被这里的弹窗盖住。
                state.intent?.takeIf { it.channel == AiChannels.WEB }?.let { intent ->
                    ImportReviewDialog(
                        intent = intent,
                        confirmPending = state.confirmPending,
                        onCancel = viewModel::cancelPlan,
                        onConfirm = viewModel::requestWrite,
                    )
                }
                return@Column
            }

            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (state.keyConfigured) colors.success else colors.text3),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "${state.settings.aiModel} · ${if (state.keyConfigured) "密钥已配置" else "未配置密钥"}",
                    style = Tokens.Type.chip,
                    color = colors.text2,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    "设置",
                    style = Tokens.Type.chip,
                    color = colors.primary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(Tokens.Radius.sm))
                        .clickable(onClick = onOpenSettings)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }

            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp),
            ) {
                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Tokens.Radius.lg))
                            .background(colors.card)
                            .border(1.dp, colors.border2, RoundedCornerShape(Tokens.Radius.lg))
                            .padding(12.dp),
                    ) {
                        BasicTextField(
                            value = state.input,
                            onValueChange = viewModel::onInputChange,
                            modifier = Modifier.fillMaxWidth().height(72.dp),
                            textStyle = Tokens.Type.body.copy(color = colors.text),
                            decorationBox = { inner ->
                                if (state.input.isEmpty()) {
                                    Text(
                                        "例如：帮我规划今晚的学习安排，8 点前完成笔记…",
                                        style = Tokens.Type.body,
                                        color = colors.text3,
                                    )
                                }
                                inner()
                            },
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(Tokens.Radius.sm))
                                    .clickable {
                                        if (state.imageCount >= 5) {
                                            showImagesHint = true
                                        } else {
                                            picker.launch(
                                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                            )
                                        }
                                    }
                                    .padding(horizontal = 6.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Rounded.Image, contentDescription = "添加图片", tint = colors.text2, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    if (state.imageCount == 0) "可添加最多 5 张图片" else "已添加 ${state.imageCount} 张图片",
                                    style = Tokens.Type.meta,
                                    color = colors.text3,
                                )
                            }
                            if (state.imageCount > 0) {
                                Text(
                                    "清除",
                                    style = Tokens.Type.meta,
                                    color = colors.danger,
                                    modifier = Modifier
                                        .clickable { viewModel.removeImages() }
                                        .padding(4.dp),
                                )
                            }
                            Spacer(Modifier.weight(1f))
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(Tokens.Radius.sm))
                                    .background(colors.primary)
                                    .clickable(enabled = !state.generating && state.keyConfigured) {
                                        viewModel.generate()
                                    }
                                    .padding(horizontal = 12.dp, vertical = 7.dp),
                            ) {
                                Text(
                                    if (state.generating) "生成中…" else "生成草案",
                                    style = Tokens.Type.chip,
                                    color = colors.onPrimary,
                                )
                            }
                        }
                    }
                }

                state.error?.let { error ->
                    item {
                        Spacer(Modifier.height(10.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(Tokens.Radius.sm))
                                .background(colors.danger50)
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                        ) {
                            Text(error, style = Tokens.Type.meta, color = colors.danger)
                        }
                    }
                }

                val intent = state.intent
                if (intent != null) {
                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("操作预览", style = Tokens.Type.section, color = colors.text2)
                            Spacer(Modifier.width(6.dp))
                            Text("${intent.operations.size} 条", style = Tokens.Type.meta, color = colors.text3)
                        }
                    }
                    items(intent.operations) { op -> OperationCard(op) }
                    if (intent.warnings.isNotEmpty()) {
                        item {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 8.dp)
                                    .clip(RoundedCornerShape(Tokens.Radius.sm))
                                    .background(colors.warning50)
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                intent.warnings.forEach {
                                    Text("· $it", style = Tokens.Type.meta, color = colors.warningFg)
                                }
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(96.dp)) }
            }

            if (state.intent != null) {
                PlanFooter(
                    intent = state.intent!!,
                    confirmPending = state.confirmPending,
                    onCancel = viewModel::cancelPlan,
                    onWrite = viewModel::requestWrite,
                )
            }
        }

        TodoToast(
            message = state.toast ?: if (showImagesHint) "最多添加 5 张图片" else null,
            // 纯信息提示：不拦截触摸，避免挡住下方网页/输入框的点击。
            passThroughTouches = true,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 80.dp),
        )
    }

    LaunchedEffect(showImagesHint) {
        if (showImagesHint) {
            delay(2200)
            showImagesHint = false
        }
    }
}

/* ------------------------------ 网页桥接页 ------------------------------ */

@Composable
private fun WebBridgePane(
    state: AiUiState,
    viewModel: AiViewModel,
    clipboard: androidx.compose.ui.platform.ClipboardManager,
    onCopyPrompt: () -> String?,
) {
    val colors = TodoTheme.colors

    Column(modifier = Modifier.fillMaxSize().padding(top = 8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(Tokens.Radius.lg))
                    .background(colors.card)
                    .border(1.dp, colors.border2, RoundedCornerShape(Tokens.Radius.lg))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            ) {
                BasicTextField(
                    value = state.webInput,
                    onValueChange = viewModel::onWebInputChange,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 72.dp),
                    textStyle = Tokens.Type.body.copy(color = colors.text),
                    decorationBox = { inner ->
                        if (state.webInput.isEmpty()) {
                            Text(
                                "想让 AI 做什么，如：把季度汇报拆成三个任务",
                                style = Tokens.Type.body,
                                color = colors.text3,
                                maxLines = 1,
                            )
                        }
                        inner()
                    },
                )
            }
            Spacer(Modifier.width(8.dp))
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(Tokens.Radius.sm))
                    .background(if (state.webInput.isBlank()) colors.text3 else colors.primary)
                    .clickable(enabled = state.webInput.isNotBlank()) {
                        val prompt = onCopyPrompt() ?: return@clickable
                        if (clipboard.copyText(prompt)) viewModel.onPromptCopied()
                        else viewModel.showToast("复制失败，请重试")
                    }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Rounded.ContentCopy,
                    contentDescription = null,
                    tint = colors.onPrimary,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text("复制提示词", style = Tokens.Type.chip, color = colors.onPrimary)
            }
        }

        // 手动导入入口：自动监听要满足「点过复制提示词 + 内容符合判定」才会触发，
        // 判定失败或用户直接复制了别处的 JSON 时，这里是唯一的送达通道。
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(Tokens.Radius.sm))
                    .border(1.dp, colors.border2, RoundedCornerShape(Tokens.Radius.sm))
                    .clickable {
                        val text = runCatching { clipboard.getText()?.text }.getOrNull()
                        viewModel.importFromClipboard(text.orEmpty(), manual = true)
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Rounded.ContentPaste,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text("从剪贴板导入", style = Tokens.Type.meta, color = colors.primary)
            }
        }

        if (state.clipboardArmed) {
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "已复制提示词：粘贴到下方输入框发送，待 AI 回复后点它下方的「复制」，这里会自动出现预览。",
                    style = Tokens.Type.meta,
                    color = colors.text3,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    "停止",
                    style = Tokens.Type.meta,
                    color = colors.danger,
                    modifier = Modifier
                        .clickable { viewModel.disarmClipboard() }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                )
            }
        }

        Spacer(Modifier.height(6.dp))

        // 内嵌网页占据标签页的剩余空间。
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(RoundedCornerShape(Tokens.Radius.lg))
                .background(colors.card)
                .border(1.dp, colors.border2, RoundedCornerShape(Tokens.Radius.lg)),
        ) {
            DeepSeekWebView(
                modifier = Modifier.fillMaxSize(),
                reloadToken = state.webReloadToken,
            )
            Icon(
                Icons.Rounded.Refresh,
                contentDescription = "刷新网页",
                tint = colors.text3,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(20.dp)
                    .clip(RoundedCornerShape(Tokens.Radius.sm))
                    .clickable { viewModel.reloadWebPage() },
            )
        }

        Spacer(Modifier.height(8.dp))
    }
}

/* ------------------------------ 复用组件 ------------------------------ */

/**
 * 网页导入的确认弹窗。
 *
 * 为什么用弹窗而不是页内面板：网页标签页的内嵌 WebView 用 `weight(1f)` 占满剩余高度，
 * 往里塞预览列表和底部按钮会被挤到屏幕外，用户点完导入就「停在预览」没法继续。
 *
 * 交互遵循 `ui-implementation-spec.md` 3.14 与投递清单第 10 条——
 * 写入 op 之前必须先确认，不允许先写后撤；含危险操作时在同一次交互里二次确认。
 */
@Composable
private fun ImportReviewDialog(
    intent: com.todo.android.core.ai.AiIntentPlan,
    confirmPending: Boolean,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    val colors = TodoTheme.colors
    AlertDialog(
        onDismissRequest = onCancel,
        containerColor = colors.card,
        title = {
            Column {
                Text(
                    "导入 ${intent.operations.size} 条操作",
                    style = Tokens.Type.pageTitle,
                    color = colors.text,
                )
                Text(
                    if (intent.channel == AiChannels.WEB) {
                        "来自网页版 DeepSeek，确认后写入本机"
                    } else {
                        "确认后写入本机"
                    },
                    style = Tokens.Type.meta,
                    color = colors.text3,
                )
            }
        },
        text = {
            Column {
                LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                    items(intent.operations) { op -> OperationCard(op) }
                    if (intent.warnings.isNotEmpty()) {
                        item {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 6.dp)
                                    .clip(RoundedCornerShape(Tokens.Radius.sm))
                                    .background(colors.warning50)
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                intent.warnings.forEach {
                                    Text("· $it", style = Tokens.Type.meta, color = colors.warningFg)
                                }
                            }
                        }
                    }
                }
                if (confirmPending) {
                    Spacer(Modifier.height(8.dp))
                    InlineWarning("其中包含删除或完成标记，再次点击「确认执行」生效。")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(
                    if (confirmPending) "确认执行" else "确认导入",
                    color = colors.primary,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text("取消", color = colors.text2)
            }
        },
    )
}

@Composable
private fun PlanFooter(
    intent: com.todo.android.core.ai.AiIntentPlan,
    confirmPending: Boolean,
    onCancel: () -> Unit,
    onWrite: () -> Unit,
) {
    val colors = TodoTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.card)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (confirmPending) {
            InlineWarning("其中包含删除或完成标记，再次点击「确认执行」生效。")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FooterButton("取消", false, Modifier.weight(1f)) { onCancel() }
            FooterButton(
                if (confirmPending) "确认执行" else "执行 ${intent.operations.size} 条操作",
                true,
                Modifier.weight(1f),
            ) { onWrite() }
        }
    }
}

@Composable
private fun OperationCard(op: AiOperation) {
    val colors = TodoTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp)
            .clip(RoundedCornerShape(Tokens.Radius.md))
            .background(colors.card)
            .border(
                width = 1.dp,
                color = if (op.dangerous) colors.dangerBorder else colors.border2,
                shape = RoundedCornerShape(Tokens.Radius.md),
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = op.summary,
            style = Tokens.Type.body,
            color = colors.text,
            modifier = Modifier.weight(1f),
        )
        if (op.dangerous) {
            Spacer(Modifier.width(8.dp))
            StatusBadge("危险", colors.danger50, colors.danger)
        }
    }
}

@Composable
private fun FooterButton(
    text: String,
    primary: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val colors = TodoTheme.colors
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(Tokens.Radius.sm))
            .background(if (primary) colors.primary else colors.card)
            .border(1.dp, if (primary) colors.primary else colors.border, RoundedCornerShape(Tokens.Radius.sm))
            .clickable(onClick = onClick)
            .padding(vertical = 11.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = Tokens.Type.section,
            color = if (primary) colors.onPrimary else colors.text2,
        )
    }
}
