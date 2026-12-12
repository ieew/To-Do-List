package com.todo.android.feature.recurrence

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.todo.android.core.designsystem.DateTimePickerDialog
import com.todo.android.core.designsystem.TimeText
import com.todo.android.core.designsystem.TodoTheme
import com.todo.android.core.designsystem.Tokens
import com.todo.android.core.network.ApiResult
import com.todo.android.core.network.wire.WireSchedulePreview
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RecurrenceCreateSheet(
    state: RecurrencePlansUiState,
    onLoadTemplates: () -> Unit,
    onPreviewSchedule: suspend (String, String, String?, Int?) -> ApiResult<WireSchedulePreview>,
    onCreate: (JsonObject, String?) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var source by remember { mutableStateOf("inline") }
    var sourceId by remember { mutableStateOf("") }
    var listId by remember { mutableStateOf(state.taskLists.firstOrNull()?.first.orEmpty()) }
    var mount by remember { mutableStateOf("") }
    var trigger by remember { mutableStateOf("manual") }
    var cron by remember { mutableStateOf("") }
    var timezone by remember { mutableStateOf(ZoneId.systemDefault().id) }
    var count by remember { mutableStateOf("") }
    var deadline by remember { mutableStateOf<String?>(null) }
    var pickDeadline by remember { mutableStateOf(false) }
    var local by remember { mutableStateOf(false) }
    var skip by remember { mutableStateOf(false) }
    var validation by remember { mutableStateOf<String?>(null) }
    var lastBody by remember { mutableStateOf<JsonObject?>(null) }
    var commandId by remember { mutableStateOf("") }

    val canChooseDevice = state.isOwner && state.capability?.isAvailable == true && state.thisDeviceId.isNotBlank()
    val sources = listOf("inline" to "轻量待办", "snapshot" to "已有任务的快照", "template" to "任务模板")
    val ready = !state.creating && name.isNotBlank() && listId.isNotBlank() &&
        (if (source == "inline") title.isNotBlank() else sourceId.isNotBlank())

    ModalBottomSheet(
        onDismissRequest = { if (!state.creating) onDismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = TodoTheme.colors.card,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("新建重演计划", style = Tokens.Type.pageTitle, color = TodoTheme.colors.text)
            PlanField("计划名称", name, !state.creating) { name = it.take(60) }
            PlanOption("任务来源", source, sources, !state.creating) {
                source = it
                sourceId = ""
                if (it == "template") onLoadTemplates()
            }
            when (source) {
                "inline" -> PlanField("任务标题", title, !state.creating) { title = it.take(500) }
                "snapshot" -> PlanOption("复制任务和子项", sourceId, state.tasks, !state.creating) { sourceId = it }
                else -> {
                    PlanOption(
                        "任务模板",
                        sourceId,
                        state.templates.map { it.templateId to it.name },
                        !state.creating,
                    ) { sourceId = it }
                    if (state.templatesLoading) Text("正在读取模板…")
                    state.templatesError?.let {
                        Text(it, color = TodoTheme.colors.danger)
                        TextButton(onClick = onLoadTemplates) { Text("重试") }
                    }
                    if (!state.templatesLoading && state.templatesError == null && state.templates.isEmpty()) {
                        Text("此工作区还没有模板")
                    }
                }
            }
            PlanOption("任务清单", listId, state.taskLists, !state.creating) { listId = it }
            PlanOption("生成位置", mount, listOf("" to "独立待办") + state.tasks, !state.creating) { mount = it }
            PlanOption(
                "触发方式", trigger, listOf("manual" to "手动触发", "cron" to "定时触发"), !state.creating,
            ) { trigger = it }
            if (trigger == "cron") {
                PlanField("Cron，例如 0 9 * * 1", cron, !state.creating) { cron = it.take(128) }
                PlanField("计划时区", timezone, !state.creating) { timezone = it.take(64) }
            }
            PlanField("次数上限（选填）", count, !state.creating) { count = it }
            Text("截止时间", style = Tokens.Type.meta, color = TodoTheme.colors.text2)
            OutlinedButton(
                onClick = { pickDeadline = true },
                enabled = !state.creating,
                modifier = Modifier.fillMaxWidth(),
            ) {
                val localTime = TimeText.localDateTime(deadline)
                Text(localTime?.toString()?.replace('T', ' ') ?: "不限 · 设置截止时间")
            }
            if (trigger == "cron") {
                SchedulePreview(state.workspaceId, cron, timezone, deadline, count, onPreviewSchedule)
            }
            PlanOption(
                "执行方",
                if (local && canChooseDevice) "device" else "server",
                if (canChooseDevice) listOf("server" to "服务器", "device" to "本机") else listOf("server" to "服务器"),
                !state.creating,
            ) { local = it == "device" }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = skip, onCheckedChange = { skip = it }, enabled = !state.creating)
                Text("上一轮未完成时跳过")
            }
            (validation ?: state.createError)?.let { Text(it, color = TodoTheme.colors.danger) }
            Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                TextButton(onClick = onDismiss, enabled = !state.creating) { Text("取消") }
                Button(enabled = ready, onClick = submit@{
                    val limit = count.trim().toIntOrNull()
                    val until = TimeText.parse(deadline)
                    validation = when {
                        trigger == "cron" && (cron.isBlank() || timezone.isBlank()) -> "请填写 Cron 和时区"
                        count.isNotBlank() && (limit == null || limit <= 0) -> "次数上限必须是正整数"
                        until != null && !until.isAfter(Instant.now()) -> "请选择未来的截止时间"
                        else -> null
                    }
                    if (validation != null) return@submit
                    val deviceId = state.thisDeviceId.takeIf { local && canChooseDevice }
                    val body = buildJsonObject {
                        put("workspace_id", state.workspaceId)
                        put("name", name.trim())
                        put("source_kind", source)
                        if (source != "inline") put("source_id", sourceId)
                        put("list_id", listId)
                        if (mount.isNotEmpty()) put("mount_task_id", mount)
                        put("trigger", trigger)
                        if (trigger == "cron") {
                            put("cron", cron.trim())
                            put("timezone", timezone.trim())
                        }
                        if (limit != null) put("count_limit", limit)
                        if (until != null) put("until_at", until.toString())
                        put("skip_if_running", skip)
                        put("executor_kind", if (deviceId != null) "device" else "server")
                        if (deviceId != null) put("executor_id", deviceId)
                        if (source == "inline") putJsonObject("definition") {
                            put("schema_version", 1)
                            put("root_id", "root")
                            putJsonArray("nodes") {
                                addJsonObject {
                                    put("node_id", "root")
                                    put("kind", "task")
                                    put("title", title.trim())
                                }
                            }
                        }
                    }
                    if (body != lastBody) {
                        lastBody = body
                        commandId = UUID.randomUUID().toString()
                    }
                    onCreate(JsonObject(body + ("command_id" to JsonPrimitive(commandId))), deviceId)
                }) { Text(if (state.creating) "正在创建…" else "创建计划") }
            }
        }
    }
    if (pickDeadline) {
        DateTimePickerDialog(
            title = "重演截止时间",
            initialIso = deadline,
            onDismiss = { pickDeadline = false },
            onConfirm = {
                deadline = it
                pickDeadline = false
            },
        )
    }
}

@Composable
internal fun SchedulePreview(
    workspaceId: String,
    cron: String,
    timezone: String,
    untilAt: String?,
    count: String,
    onPreview: suspend (String, String, String?, Int?) -> ApiResult<WireSchedulePreview>,
) {
    val limit = count.trim().toIntOrNull()
    if (cron.isBlank() || timezone.isBlank() || (count.isNotBlank() && (limit == null || limit < 0))) return

    var result by remember(workspaceId, cron, timezone, untilAt, limit) {
        mutableStateOf<ApiResult<WireSchedulePreview>?>(null)
    }
    LaunchedEffect(workspaceId, cron, timezone, untilAt, limit) {
        delay(350)
        result = onPreview(cron.trim(), timezone.trim(), untilAt, limit)
    }
    Text("接下来的触发时间 · ${timezone.trim()}", style = Tokens.Type.section)
    when (val current = result) {
        null -> Text("正在计算…", style = Tokens.Type.meta)
        is ApiResult.Failure -> Text(current.failure.message, color = TodoTheme.colors.danger)
        is ApiResult.Success -> {
            if (current.value.occurrences.isEmpty()) Text("当前规则和限额下没有可预览的定时点。")
            current.value.occurrences.forEach { value ->
                Text(value.replace('T', ' '), style = Tokens.Type.meta)
            }
        }
    }
}

@Composable
private fun PlanField(label: String, value: String, enabled: Boolean, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun PlanOption(
    label: String,
    value: String,
    options: List<Pair<String, String>>,
    enabled: Boolean,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Column {
        Text(label, style = Tokens.Type.meta, color = TodoTheme.colors.text2)
        OutlinedButton(
            enabled = enabled && options.isNotEmpty(),
            onClick = { expanded = true },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(options.firstOrNull { it.first == value }?.second ?: "选择…")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (id, title) ->
                DropdownMenuItem(text = { Text(title) }, onClick = {
                    onSelect(id)
                    expanded = false
                })
            }
        }
    }
}
