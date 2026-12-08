package com.todo.android.feature.tasks

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.todo.android.core.designsystem.TagChip
import com.todo.android.core.designsystem.TodoTheme
import com.todo.android.core.designsystem.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private data class TagPalette(val name: String, val bg: String, val fg: String)

private val tagPalettes = listOf(
    TagPalette("蓝色", "#EFF6FF", "#2563EB"),
    TagPalette("绿色", "#DCFCE7", "#166534"),
    TagPalette("橙色", "#FFEDD5", "#9A3412"),
    TagPalette("红色", "#FEE2E2", "#991B1B"),
    TagPalette("紫色", "#F3E8FF", "#6B21A8"),
    TagPalette("灰色", "#F3F4F6", "#374151"),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TaskTagsSheet(
    state: TasksUiState,
    viewModel: TasksViewModel,
    onDismiss: () -> Unit,
    onSelected: (String) -> Unit,
    /** `true` 时只输出内容，由「管理」弹层的页签统一承载。 */
    embedded: Boolean = false,
) {
    val colors = TodoTheme.colors
    val workspaceId = state.projection.activeWorkspaceId
    val tags = state.userTags
    val visibleTags = tags.filter { it.showInSidebar == true }
    val pendingByTag = remember(state.projection.tasks) {
        state.projection.tasks.asSequence().filterNot { it.done }
            .flatMap { it.tagIds.asSequence().distinct() }.groupingBy { it }.eachCount()
    }
    val owner = state.tagRole == "owner"
    val canEdit = owner || state.tagRole == "editor"
    var managing by remember { mutableStateOf(false) }
    var create by remember { mutableStateOf(false) }
    var editingId by remember { mutableStateOf<String?>(null) }
    var deletingId by remember { mutableStateOf<String?>(null) }
    var choosingColor by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val coroutineScope = rememberCoroutineScope()

    fun runWrite(write: suspend () -> Unit, onSuccess: () -> Unit = {}) {
        if (busy) return
        busy = true
        error = null
        coroutineScope.launch {
            try {
                write()
                onSuccess()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "标签操作失败，请重试"
            } finally {
                busy = false
            }
        }
    }

    val body: @Composable () -> Unit = {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(if (managing) "管理标签" else "按标签筛选", Modifier.weight(1f), style = Tokens.Type.pageTitle, color = colors.text)
                if (managing && owner) {
                    TextButton(enabled = !busy, onClick = { create = true; error = null }) { Text("＋ 新建") }
                }
                TextButton(enabled = !busy, onClick = { managing = !managing; error = null }) {
                    Text(if (managing) "返回筛选" else "管理标签")
                }
            }
            if (managing) {
                Text(
                    if (canEdit) "隐藏仅影响筛选入口，已有任务及标签选择不受影响。" else "当前角色只能查看标签。",
                    style = Tokens.Type.meta, color = colors.text3,
                )
            }
            if (error != null && !create && editingId == null) {
                Text(error.orEmpty(), style = Tokens.Type.meta, color = colors.danger)
            }
            val items = if (managing) tags else visibleTags
            LazyColumn(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (items.isEmpty()) {
                    item {
                        val message = if (managing || tags.isEmpty()) "当前工作区还没有标签" else "没有显示在筛选入口的标签"
                        Text(message, Modifier.padding(vertical = 16.dp), style = Tokens.Type.body, color = colors.text3)
                    }
                }
                items(items, key = { it.id }) { tag ->
                    val selected = !managing && state.selectedTag?.id == tag.id
                    val click = if (managing) {
                        Modifier.clickable(enabled = canEdit && !busy) { editingId = tag.id; error = null }
                    } else {
                        Modifier.selectable(selected = selected, role = Role.RadioButton, onClick = { onSelected(tag.id) })
                    }
                    Row(
                        Modifier.fillMaxWidth().then(click).padding(vertical = 12.dp, horizontal = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.Start) {
                            TagChip(text = tag.name, bg = tag.bg, fg = tag.fg)
                        }
                        Text(
                            if (managing) {
                                if (tag.showInSidebar == true) "显示在筛选中" else "已隐藏"
                            } else "${pendingByTag[tag.id] ?: 0} 项待办",
                            style = Tokens.Type.meta, color = colors.text3,
                        )
                        if (!managing) RadioButton(selected = selected, onClick = null)
                        if (managing && canEdit) Text("编辑 ›", style = Tokens.Type.meta, color = colors.primary)
                    }
                }
            }
        }
    }
    if (embedded) {
        body()
    } else {
        ModalBottomSheet(
            onDismissRequest = { if (!busy) onDismiss() },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = colors.card,
        ) { body() }
    }

    val editing = tags.firstOrNull { it.id == editingId }
    val deleting = tags.firstOrNull { it.id == deletingId }
    val paletteTag = editing?.takeIf { choosingColor }
    when {
        create && owner -> TagNameDialog(
            title = "新建标签", initial = "", busy = busy, error = error,
            onDismiss = { create = false; error = null },
            onSave = { name -> runWrite({ viewModel.createTag(workspaceId, name) }, { create = false }) },
        )
        deleting != null && owner -> AlertDialog(
            onDismissRequest = { if (!busy) { deletingId = null; error = null } },
            containerColor = colors.card,
            title = { Text("删除标签？", color = colors.text) },
            text = { Text(error ?: "将删除「${deleting.name}」，不会删除任何任务。", color = if (error == null) colors.text2 else colors.danger) },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    runWrite({ viewModel.deleteTag(workspaceId, deleting.id) }) {
                        deletingId = null
                        editingId = null
                    }
                }) { Text("删除", color = colors.danger) }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { deletingId = null; error = null }) { Text("取消") } },
        )
        paletteTag != null && canEdit -> AlertDialog(
            onDismissRequest = { if (!busy) { choosingColor = false; error = null } },
            containerColor = colors.card,
            title = { Text("标签颜色", color = colors.text) },
            text = {
                LazyColumn {
                    error?.let { message -> item { Text(message, color = colors.danger) } }
                    items(tagPalettes) { palette ->
                        val selected = palette.bg.equals(paletteTag.bg, true) && palette.fg.equals(paletteTag.fg, true)
                        Row(
                            Modifier.fillMaxWidth().selectable(selected, enabled = !busy, role = Role.RadioButton) {
                                runWrite({ viewModel.setTagColors(workspaceId, paletteTag.id, palette.bg, palette.fg) }) {
                                    choosingColor = false
                                    editingId = null
                                }
                            }.padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TagChip(palette.name, bg = palette.bg, fg = palette.fg)
                            RadioButton(selected, onClick = null)
                        }
                    }
                }
            },
            confirmButton = { TextButton(enabled = !busy, onClick = { choosingColor = false; error = null }) { Text("返回") } },
        )
        editing != null && canEdit -> TagNameDialog(
            title = "编辑标签", initial = editing.name, busy = busy, error = error,
            onDismiss = { editingId = null; error = null },
            onSave = { name ->
                if (name.trim() == editing.name) editingId = null
                else runWrite({ viewModel.renameTag(workspaceId, editing.id, name) }, { editingId = null })
            },
            actions = {
                TextButton(enabled = !busy, onClick = { choosingColor = true; error = null }) { Text("更改颜色") }
                TextButton(enabled = !busy, onClick = {
                    runWrite({ viewModel.setTagSidebarVisible(workspaceId, editing.id, editing.showInSidebar != true) }) {
                        editingId = null
                    }
                }) { Text(if (editing.showInSidebar == true) "从筛选入口隐藏" else "显示在筛选入口") }
                if (owner) TextButton(enabled = !busy, onClick = { deletingId = editing.id; error = null }) {
                    Text("删除标签", color = colors.danger)
                }
            },
        )
    }
}

@Composable
private fun TagNameDialog(
    title: String,
    initial: String,
    busy: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
    actions: @Composable () -> Unit = {},
) {
    val colors = TodoTheme.colors
    var name by remember(initial) { mutableStateOf(initial) }
    val trimmed = name.trim()
    val valid = trimmed.codePointCount(0, trimmed.length) in 1..60
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = colors.card,
        title = { Text(title, color = colors.text) },
        text = {
            Column {
                OutlinedTextField(
                    value = name, onValueChange = { name = it }, enabled = !busy,
                    label = { Text("标签名称") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    supportingText = { Text(error ?: "1–60 个字符", maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    isError = error != null || (name.isNotEmpty() && !valid),
                )
                actions()
            }
        },
        confirmButton = { TextButton(enabled = valid && !busy, onClick = { onSave(trimmed) }) { Text("保存") } },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("取消") } },
    )
}
