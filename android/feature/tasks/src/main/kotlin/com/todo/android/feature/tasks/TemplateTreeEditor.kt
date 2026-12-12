package com.todo.android.feature.tasks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.todo.android.core.designsystem.DateTimePickerDialog
import com.todo.android.core.designsystem.TimeText
import com.todo.android.core.designsystem.TodoTheme
import com.todo.android.core.designsystem.Tokens
import com.todo.android.core.domain.MemberItem
import com.todo.android.core.domain.TagItem
import com.todo.android.core.domain.TaskPriority
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

@Composable
internal fun TemplateTreeEditor(
    session: TemplateEditorSession,
    busy: Boolean,
    error: String?,
    members: List<MemberItem>,
    tags: List<TagItem>,
    onCancel: () -> Unit,
    onSave: (String, JsonObject, String) -> Unit,
) {
    val colors = TodoTheme.colors
    val initial = remember(session) {
        if (session.source == null) TemplateEditorModel.empty() else TemplateEditorModel.read(session.source.definition)
    }
    var model by remember(session) { mutableStateOf(initial) }
    var selectedId by remember(session) { mutableStateOf(initial?.rootId.orEmpty()) }
    var name by remember(session) {
        mutableStateOf(session.source?.name?.let { if (session.copy) "${it.take(57)} 副本" else it }.orEmpty())
    }
    var validation by remember(session) { mutableStateOf<String?>(null) }
    var confirmRemove by remember(selectedId) { mutableStateOf(false) }
    var attempt by remember(session) { mutableStateOf<Pair<String, String>?>(null) }
    val draft = model
    val enabled = !busy

    Text(
        if (session.source != null && !session.copy) "编辑模板" else "新建模板",
        style = Tokens.Type.pageTitle,
        color = colors.text,
    )
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (draft == null) {
            Text("无法识别此模板的结构，请刷新列表后重试。", color = colors.danger)
        } else {
            EditorText("模板名称", name, enabled, 60) { name = it }
            val rows = remember(draft) { draft.rows() }
            val node = draft.nodes.firstOrNull { it.id == selectedId }
            val labels = rows.map { row ->
                row.node.id to ("　".repeat(row.depth.coerceAtMost(4)) +
                    (row.node.name.ifBlank { if (row.node.isTask) "未命名任务" else "未命名步骤" }))
            }
            EditorOption("当前节点", selectedId, labels, enabled) { selectedId = it.orEmpty() }

            if (node != null) {
                val parentId = node.parentId
                val excluded = remember(draft, node.id) { draft.subtree(node.id) }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(true to "添加子任务", false to "添加步骤").forEach { (task, label) ->
                        OutlinedButton(
                            enabled = enabled && draft.nodes.size < 200,
                            onClick = {
                                val result = draft.add(if (node.isTask) node.id else node.parentId ?: draft.rootId, task)
                                model = result.first
                                selectedId = result.second
                            },
                        ) { Text(label) }
                    }
                }
                if (parentId != null) {
                    EditorOption(
                        "所属任务", parentId,
                        rows.filter { it.node.isTask && it.node.id !in excluded }.map {
                            it.node.id to it.node.name.ifBlank { "未命名任务" }
                        },
                        enabled,
                    ) { if (it != null) model = draft.move(node.id, it) }

                    val siblings = draft.children(parentId)
                    val position = siblings.indexOfFirst { it.id == node.id }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TextButton(
                            enabled = enabled && position > 0,
                            onClick = { model = draft.move(node.id, parentId, position - 1) },
                        ) { Text("同级上移") }
                        TextButton(
                            enabled = enabled && position in 0 until siblings.lastIndex,
                            onClick = { model = draft.move(node.id, parentId, position + 1) },
                        ) { Text("同级下移") }
                    }
                }

                EditorText(if (node.isTask) "任务标题" else "步骤名称", node.name, enabled,
                    if (node.isTask) 500 else 2000) { model = draft.replace(node.rename(it)) }

                if (node.isTask) {
                    val sync: (TemplateEditorNode) -> Unit = { model = draft.replace(it) }
                    key(node.id) { TaskTemplateDefaults(node, enabled, members, tags, sync) }
                } else {
                    EditorCheck("默认已勾选", node.done, enabled) {
                        model = draft.replace(node.set("done", JsonPrimitive(it)))
                    }
                }
                if (parentId != null) {
                    TextButton(
                        enabled = enabled,
                        onClick = {
                            if (!confirmRemove) confirmRemove = true
                            else {
                                model = draft.remove(node.id)
                                selectedId = parentId
                            }
                        },
                    ) {
                        Text(
                            if (confirmRemove) "确认移除 ${excluded.size} 项" else "移除节点",
                            color = colors.danger,
                        )
                    }
                }
            }
        }
        (validation ?: error)?.let { Text(it, color = colors.danger, style = Tokens.Type.body) }
        Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
            TextButton(onClick = onCancel, enabled = enabled) { Text("返回模板列表") }
            Button(enabled = enabled && draft != null, onClick = save@{
                val ready = draft ?: return@save
                validation = ready.validation(name)
                if (validation != null) return@save
                val definition = ready.definition()
                val signature = "${name.trim()}\n$definition"
                val command = attempt?.takeIf { it.first == signature }?.second ?: UUID.randomUUID().toString()
                attempt = signature to command
                onSave(name, definition, command)
            }) { Text(if (busy) "正在保存…" else "保存模板") }
        }
    }
}

@Composable
private fun TaskTemplateDefaults(
    node: TemplateEditorNode,
    enabled: Boolean,
    members: List<MemberItem>,
    tags: List<TagItem>,
    onChange: (TemplateEditorNode) -> Unit,
) {
    EditorText("备注", node.fields.text("notes").orEmpty(), enabled, 20000, singleLine = false) {
        onChange(node.setField("notes", JsonPrimitive(it)))
    }
    val priorities = listOf(null to "默认") + TaskPriority.entries.map { it.code to it.label }
    EditorOption("优先级", node.fields.text("priority"), priorities, enabled) {
        onChange(node.setField("priority", it?.let(::JsonPrimitive) ?: JsonNull))
    }
    val assignee = node.fields.text("assignee_id")
    val people = listOf(null to "未指定") + members.map { it.userId to it.name } +
        listOfNotNull(assignee?.takeUnless { id -> members.any { it.userId == id } }?.let { it to "已离开工作区" })
    EditorOption("负责人", assignee, people, enabled) {
        onChange(node.setField("assignee_id", it?.let(::JsonPrimitive) ?: JsonNull))
    }
    EditorOption(
        "默认视图", node.data.text("branch_view_default"),
        listOf(null to "沿用个人默认", "list" to "列表", "graph" to "流程图"), enabled,
    ) { onChange(node.set("branch_view_default", it?.let(::JsonPrimitive) ?: JsonNull)) }
    EditorCheck("默认启用分支", node.enabled, enabled) {
        onChange(node.set("branch_enabled", JsonPrimitive(it)))
    }
    if (tags.isNotEmpty() || node.tags.isNotEmpty()) {
        Text("标签", style = Tokens.Type.section)
        tags.forEach { tag ->
            EditorCheck(tag.name, tag.id in node.tags, enabled) { checked ->
                val ids = if (checked) node.tags + tag.id else node.tags - tag.id
                onChange(node.set("tag_ids", JsonArray(ids.distinct().map(::JsonPrimitive))))
            }
        }
        node.tags.filterNot { id -> tags.any { it.id == id } }.forEach { id ->
            TextButton(enabled = enabled, onClick = {
                onChange(node.set("tag_ids", JsonArray((node.tags - id).map(::JsonPrimitive))))
            }) { Text("移除失效标签") }
        }
    }
    listOf("start_at" to "开始时间", "due_at" to "截止时间", "remind_at" to "提醒时间").forEach { (field, label) ->
        key(field) {
            EditorDate(label, node.fields[field] as? JsonObject, enabled) {
                onChange(node.setField(field, it))
            }
        }
    }
}

@Composable
private fun EditorDate(label: String, value: JsonObject?, enabled: Boolean, onChange: (JsonObject) -> Unit) {
    val kind = value?.text("kind") ?: "unset"
    val offset = (value?.get("offset_seconds") as? JsonPrimitive)?.intOrNull
    val units = listOf(86400 to "天", 3600 to "小时", 60 to "分钟", 1 to "秒")
    var factor by remember { mutableStateOf(units.firstOrNull { offset == null || offset % it.first == 0 }?.first ?: 1) }
    var input by remember { mutableStateOf(offset?.let { (it / factor).toString() }.orEmpty()) }
    var pickDate by remember { mutableStateOf(false) }

    EditorOption(label, kind, listOf(
        "unset" to "不设置", "relative" to "相对本次开始", "absolute" to "固定日期",
    ), enabled) { choice ->
        if (choice != null) onChange(buildJsonObject {
            put("kind", choice)
            if (choice == "relative") put("offset_seconds", 0)
        })
        if (choice == "relative") input = "0"
    }
    if (kind == "relative") {
        val updateOffset: (String, Int) -> Unit = { text, unit ->
            val seconds = text.trim().toLongOrNull()?.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }
                ?.times(unit.toLong())?.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }
            onChange(buildJsonObject {
                put("kind", "relative")
                put("offset_seconds", seconds?.let(::JsonPrimitive) ?: JsonNull)
            })
        }
        OutlinedTextField(
            value = input,
            onValueChange = { input = it.take(12); updateOffset(input, factor) },
            enabled = enabled,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            label = { Text("${label}偏移") },
            modifier = Modifier.fillMaxWidth(),
        )
        EditorOption("偏移单位", factor.toString(), units.map { it.first.toString() to it.second }, enabled) {
            factor = it?.toIntOrNull() ?: factor
            updateOffset(input, factor)
        }
    } else if (kind == "absolute") {
        OutlinedButton(enabled = enabled, onClick = { pickDate = true }) {
            Text(TimeText.dateTimeLabel(value?.text("value")) ?: "选择${label}")
        }
    }
    if (pickDate) {
        DateTimePickerDialog(
            title = label,
            initialIso = value?.text("value"),
            onDismiss = { pickDate = false },
            onConfirm = { iso ->
                onChange(buildJsonObject {
                    put("kind", if (iso == null) "unset" else "absolute")
                    if (iso != null) put("value", iso)
                })
                pickDate = false
            },
        )
    }
}

@Composable
private fun EditorText(
    label: String, value: String, enabled: Boolean, limit: Int, singleLine: Boolean = true, onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value, onValueChange = { onChange(it.take(limit)) }, enabled = enabled,
        label = { Text(label) }, singleLine = singleLine, modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun EditorCheck(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = onChange, enabled = enabled)
        Text(label, style = Tokens.Type.body)
    }
}

@Composable
private fun EditorOption(
    label: String,
    value: String?,
    options: List<Pair<String?, String>>,
    enabled: Boolean,
    onSelect: (String?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Column {
        Text(label, style = Tokens.Type.meta, modifier = Modifier.padding(top = 4.dp))
        OutlinedButton(
            enabled = enabled && options.isNotEmpty(), onClick = { expanded = true },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(options.firstOrNull { it.first == value }?.second ?: "选择…") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (id, title) ->
                DropdownMenuItem(text = { Text(title) }, onClick = { onSelect(id); expanded = false })
            }
        }
    }
}
