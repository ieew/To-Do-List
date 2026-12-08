package com.todo.android.feature.tasks

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.todo.android.core.designsystem.TagChip
import com.todo.android.core.designsystem.TodoTheme
import com.todo.android.core.designsystem.Tokens
import com.todo.android.core.domain.TagItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * 分类（系统级、由清单派生）的筛选与管理弹层。
 *
 * 与 [TaskTagsSheet] 分开：分类可改名/改色/删除，标签只能引用，
 * 两者权限与后果不同，混在一起容易误操作。删除分类会把任务转入「全部」。
 */
private data class CategoryColor(val name: String, val color: String)

private val categoryColors = listOf(
    CategoryColor("蓝色", "#2563EB"),
    CategoryColor("绿色", "#16A34A"),
    CategoryColor("橙色", "#EA580C"),
    CategoryColor("红色", "#DC2626"),
    CategoryColor("紫色", "#7C3AED"),
    CategoryColor("灰色", "#64748B"),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TaskCategoriesSheet(
    state: TasksUiState,
    viewModel: TasksViewModel,
    onDismiss: () -> Unit,
    onSelected: (String) -> Unit,
    /**
     * `true` 时只输出内容、不套 ModalBottomSheet：
     * 由「管理」弹层用页签把分类与标签并到一个入口里。
     */
    embedded: Boolean = false,
) {
    val colors = TodoTheme.colors
    val workspaceId = state.projection.activeWorkspaceId
    val categories = state.categories
    val role = state.tagRole
    val owner = role == "owner"
    val canEdit = owner || role == "editor"

    // 每个分类下的待办数量：分类是多选关联，同一任务可能计入多个分类。
    val pendingByCategory = remember(state.projection.tasks) {
        state.projection.tasks.asSequence().filterNot { it.done }
            .flatMap { it.categoryIds.asSequence().distinct() }
            .groupingBy { it }.eachCount()
    }

    var managing by remember { mutableStateOf(false) }
    var create by remember { mutableStateOf(false) }
    var editingId by remember { mutableStateOf<String?>(null) }
    var deletingId by remember { mutableStateOf<String?>(null) }
    var choosingColor by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var movedHint by remember { mutableStateOf<String?>(null) }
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
                error = e.message ?: "分类操作失败，请重试"
            } finally {
                busy = false
            }
        }
    }

    val body: @Composable () -> Unit = {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (managing) "管理分类" else "按分类筛选",
                    Modifier.weight(1f),
                    style = Tokens.Type.pageTitle,
                    color = colors.text,
                )
                if (managing && owner) {
                    TextButton(enabled = !busy, onClick = { create = true; error = null }) { Text("＋ 新建") }
                }
                TextButton(enabled = !busy, onClick = { managing = !managing; error = null }) {
                    Text(if (managing) "返回筛选" else "管理分类")
                }
            }
            Text(
                if (managing) {
                    if (canEdit) "分类由清单派生，任务至少需要一个分类；删除分类会把任务转入「全部」。" else "当前角色只能查看分类。"
                } else {
                    "按分类筛选任务；一个任务可以属于多个分类。"
                },
                style = Tokens.Type.meta,
                color = colors.text3,
            )
            movedHint?.let {
                Text(it, style = Tokens.Type.meta, color = colors.success, modifier = Modifier.padding(top = 6.dp))
            }
            if (error != null && !create && editingId == null) {
                Text(error.orEmpty(), style = Tokens.Type.meta, color = colors.danger)
            }

            LazyColumn(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (categories.isEmpty()) {
                    item {
                        Text(
                            "当前工作区还没有分类",
                            Modifier.padding(vertical = 16.dp),
                            style = Tokens.Type.body,
                            color = colors.text3,
                        )
                    }
                }
                items(categories, key = { it.id }) { category ->
                    val selected = !managing && state.selectedCategory?.id == category.id
                    val click = if (managing) {
                        Modifier.clickable(enabled = canEdit && !busy) { editingId = category.id; error = null }
                    } else {
                        Modifier.selectable(selected = selected, role = Role.RadioButton, onClick = { onSelected(category.id) })
                    }
                    Row(
                        Modifier.fillMaxWidth().then(click).padding(vertical = 12.dp, horizontal = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(parseColor(category.color ?: category.fg, colors.primary)),
                        )
                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.Start) {
                            TagChip(text = category.name, bg = category.bg, fg = category.fg)
                        }
                        Text(
                            if (managing) {
                                "${pendingByCategory[category.id] ?: 0} 项待办"
                            } else {
                                "${pendingByCategory[category.id] ?: 0} 项待办"
                            },
                            style = Tokens.Type.meta,
                            color = colors.text3,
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

    val editing = categories.firstOrNull { it.id == editingId }
    val deleting = categories.firstOrNull { it.id == deletingId }
    when {
        create && owner -> CategoryNameDialog(
            title = "新建分类",
            initial = "",
            busy = busy,
            error = error,
            onDismiss = { create = false; error = null },
            onSave = { name -> runWrite({ viewModel.createCategory(workspaceId, name) }, { create = false }) },
        )
        deleting != null && owner -> AlertDialog(
            onDismissRequest = { if (!busy) { deletingId = null; error = null } },
            containerColor = colors.card,
            title = { Text("删除分类？", color = colors.text) },
            text = {
                Text(
                    error ?: "该分类下 ${pendingByCategory[deleting.id] ?: 0} 项待办会转入「全部」分类，" +
                        "任务本身不会删除。只有仅属于该分类的任务会失去分类。",
                    color = if (error == null) colors.text2 else colors.danger,
                )
            },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    busy = true
                    error = null
                    coroutineScope.launch {
                        try {
                            val moved = viewModel.deleteCategory(workspaceId, deleting.id)
                            movedHint = if (moved > 0) "$moved 项任务已转入「全部」分类" else "分类已删除"
                            deletingId = null
                            editingId = null
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: "删除分类失败"
                        } finally {
                            busy = false
                        }
                    }
                }) { Text("删除", color = colors.danger) }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { deletingId = null; error = null }) { Text("取消") }
            },
        )
        editing != null && canEdit -> CategoryNameDialog(
            title = "编辑分类",
            initial = editing.name,
            busy = busy,
            error = error,
            onDismiss = { editingId = null; error = null },
            onSave = { name ->
                if (name.trim() == editing.name) editingId = null
                else runWrite({ viewModel.renameCategory(workspaceId, editing.id, name) }, { editingId = null })
            },
            actions = {
                TextButton(enabled = !busy, onClick = { choosingColor = true; error = null }) { Text("更改颜色") }
                TextButton(enabled = !busy, onClick = { deletingId = editing.id; error = null }) {
                    Text("删除分类", color = colors.danger)
                }
            },
        )
    }

    if (choosingColor && editing != null) {
        AlertDialog(
            onDismissRequest = { choosingColor = false },
            containerColor = colors.card,
            title = { Text("分类颜色", color = colors.text) },
            text = {
                LazyColumn {
                    items(categoryColors) { option ->
                        val active = (editing.color ?: editing.fg).equals(option.color, ignoreCase = true)
                        Row(
                            Modifier.fillMaxWidth()
                                .selectable(active, enabled = !busy, role = Role.RadioButton) {
                                    runWrite({ viewModel.setCategoryColor(workspaceId, editing.id, option.color) }) {
                                        choosingColor = false
                                        editingId = null
                                    }
                                }
                                .padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(14.dp)
                                        .clip(CircleShape)
                                        .background(parseColor(option.color, colors.primary)),
                                )
                                Text(option.name, style = Tokens.Type.body, color = colors.text)
                            }
                            RadioButton(active, onClick = null)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = !busy, onClick = { choosingColor = false }) { Text("返回") }
            },
        )
    }
}

/** 把 `#RRGGBB` 解析成颜色；非法值回落到兜底色，避免运行时崩溃。 */
private fun parseColor(hex: String, fallback: Color): Color = runCatching {
    val clean = hex.trim().removePrefix("#")
    require(clean.length == 6)
    Color(android.graphics.Color.parseColor("#$clean"))
}.getOrDefault(fallback)

@Composable
private fun CategoryNameDialog(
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
                    value = name,
                    onValueChange = { name = it },
                    enabled = !busy,
                    label = { Text("分类名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    supportingText = {
                        Text(error ?: "1–60 个字符", maxLines = 2, overflow = TextOverflow.Ellipsis)
                    },
                    isError = error != null || (name.isNotEmpty() && !valid),
                )
                actions()
            }
        },
        confirmButton = {
            TextButton(enabled = valid && !busy, onClick = { onSave(trimmed) }) { Text("保存") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("取消") } },
    )
}
