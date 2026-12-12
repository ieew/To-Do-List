package com.todo.android.feature.tasks

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.todo.android.core.designsystem.TodoTheme
import com.todo.android.core.designsystem.Tokens
import com.todo.android.core.domain.MemberItem
import com.todo.android.core.domain.TagItem
import com.todo.android.core.domain.TaskPriority
import com.todo.android.core.domain.TemplateDefinitionParser
import com.todo.android.core.domain.TemplateNode
import com.todo.android.core.domain.TodoList
import com.todo.android.core.sync.TemplateSummary
import kotlinx.serialization.json.JsonObject

/**
 * 「从模板新建」底部弹层（协议 19.4）。
 *
 * 两步走：先选模板（名称 / 修订 / 节点摘要），再在同一个弹层里填覆盖项
 * （标题、优先级、清单、跳过哪些节点），最后提交实例化。
 *
 * 所有判定都在 [TemplateInstantiateViewModel] 与领域层里，这里只负责渲染。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TemplateInstantiateSheet(
    state: TemplateInstantiateViewModel.UiState,
    lists: List<TodoList>,
    canEdit: Boolean,
    members: List<MemberItem>,
    tags: List<TagItem>,
    onOpenEditor: (TemplateSummary?, Boolean) -> Unit,
    onCloseEditor: () -> Unit,
    onSaveEditor: (String, JsonObject, String) -> Unit,
    onCopyTemplate: () -> Unit,
    onSelect: (TemplateSummary?) -> Unit,
    onTitle: (String) -> Unit,
    onPriority: (String?) -> Unit,
    onList: (String) -> Unit,
    onToggleSkip: (String) -> Unit,
    onToggleActivation: (String) -> Unit,
    onSubmit: () -> Unit,
    onReload: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = TodoTheme.colors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = { if (!state.busy && state.editor == null) onDismiss() },
        sheetState = sheetState,
        containerColor = colors.card,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 620.dp)
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
        ) {
            val editor = state.editor
            if (editor != null) {
                TemplateTreeEditor(
                    editor, state.busy, state.error, members, tags, onCloseEditor, onSaveEditor,
                )
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("从模板新建", style = Tokens.Type.pageTitle, color = colors.text)
                    Spacer(Modifier.weight(1f))
                    if (state.selected != null && !state.busy) {
                        Text(
                            text = "返回模板列表",
                            style = Tokens.Type.chip,
                            color = colors.primary,
                            modifier = Modifier
                                .clip(RoundedCornerShape(Tokens.Radius.sm))
                                .clickable { onSelect(null) }
                                .padding(horizontal = 2.dp, vertical = 4.dp),
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = if (state.selected == null) {
                        "选择一个模板，服务端会在一个事务里生成整棵树。"
                    } else {
                        "模板内容固定，这里只调整这一次生成的标题、优先级、清单与节点取舍。"
                    },
                    style = Tokens.Type.meta,
                    color = colors.text3,
                )
                Spacer(Modifier.height(12.dp))

                if (canEdit && !state.loading && !state.busy) {
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        TextButton(onClick = { onOpenEditor(null, false) }) { Text("新建模板") }
                        state.selected?.let { template ->
                            TextButton(onClick = { onOpenEditor(template, false) }) { Text("编辑") }
                            // 一键复制走服务端 copy 端点：定义不落客户端，副本直接出现在列表里。
                            TextButton(onClick = onCopyTemplate) { Text("复制") }
                            // 带改动的复制：把模板内容取进编辑器，保存时按「新建」提交。
                            TextButton(onClick = { onOpenEditor(template, true) }) { Text("复制并编辑") }
                        }
                    }
                }

                when {
                    state.loading -> {
                        Text("正在加载模板…", style = Tokens.Type.body, color = colors.text3)
                    }

                    state.selected == null && state.templates.isEmpty() -> {
                        Text(
                            text = state.error ?: "这个工作区还没有模板",
                            style = Tokens.Type.body,
                            color = colors.text3,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "重新加载",
                            style = Tokens.Type.chip,
                            color = colors.primary,
                            modifier = Modifier
                                .clip(RoundedCornerShape(Tokens.Radius.sm))
                                .clickable(onClick = onReload)
                                .padding(horizontal = 2.dp, vertical = 4.dp),
                        )
                    }

                    state.selected == null -> {
                        state.templates.forEach { template ->
                            TemplateRow(template = template, onClick = { onSelect(template) })
                            Spacer(Modifier.height(8.dp))
                        }
                    }

                    else -> {
                        OverrideForm(
                            state = state,
                            lists = lists,
                            onTitle = onTitle,
                            onPriority = onPriority,
                            onList = onList,
                            onToggleSkip = onToggleSkip,
                            onToggleActivation = onToggleActivation,
                            onSubmit = onSubmit,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TemplateRow(template: TemplateSummary, onClick: () -> Unit) {
    val colors = TodoTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Tokens.Radius.md))
            .background(colors.bg)
            .border(1.dp, colors.border2, RoundedCornerShape(Tokens.Radius.md))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = template.name,
                style = Tokens.Type.section,
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Spacer(Modifier.width(8.dp))
            Text("修订 ${template.revision}", style = Tokens.Type.meta, color = colors.text3)
        }
        Spacer(Modifier.height(2.dp))
        Text(
            text = if (template.nodes.isEmpty()) {
                "定义无法在本地解析，仍可直接实例化"
            } else {
                TemplateDefinitionParser.nodeSummary(template.nodes)
            },
            style = Tokens.Type.meta,
            color = colors.text3,
        )
    }
}

@Composable
private fun OverrideForm(
    state: TemplateInstantiateViewModel.UiState,
    lists: List<TodoList>,
    onTitle: (String) -> Unit,
    onPriority: (String?) -> Unit,
    onList: (String) -> Unit,
    onToggleSkip: (String) -> Unit,
    onToggleActivation: (String) -> Unit,
    onSubmit: () -> Unit,
) {
    val colors = TodoTheme.colors
    val template = state.selected ?: return
    Text(
        text = template.name,
        style = Tokens.Type.section,
        color = colors.text,
    )
    Spacer(Modifier.height(8.dp))
    OutlinedTextField(
        value = state.title,
        onValueChange = onTitle,
        label = { Text("标题") },
        placeholder = { Text(state.rootTitle) },
        enabled = !state.busy,
        singleLine = true,
        textStyle = Tokens.Type.body.copy(color = colors.text),
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(12.dp))

    Text("优先级", style = Tokens.Type.section, color = colors.text)
    Spacer(Modifier.height(6.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val priorities = listOf(null to "沿用模板") + TaskPriority.entries.map { it.code to it.label }
        priorities.forEach { (code, label) ->
            val selected = state.priority == code
            Text(
                text = label,
                style = Tokens.Type.chip,
                color = if (selected) colors.onPrimary else colors.text2,
                modifier = Modifier
                    .clip(RoundedCornerShape(Tokens.Radius.sm))
                    .background(if (selected) colors.primary else colors.bg)
                    .border(
                        width = 1.dp,
                        color = if (selected) colors.primary else colors.border2,
                        shape = RoundedCornerShape(Tokens.Radius.sm),
                    )
                    .clickable(enabled = !state.busy) { onPriority(code) }
                    .padding(horizontal = 14.dp, vertical = 6.dp),
            )
        }
    }
    Spacer(Modifier.height(12.dp))

    Text("清单", style = Tokens.Type.section, color = colors.text)
    Spacer(Modifier.height(6.dp))
    if (lists.isEmpty()) {
        Text("没有可用清单，请先在待办页创建", style = Tokens.Type.meta, color = colors.danger)
    } else {
        lists.forEach { todoList ->
            val selected = todoList.id == state.listId
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = !state.busy) { onList(todoList.id) }
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(16.dp)
                        .clip(RoundedCornerShape(Tokens.Radius.sm))
                        .background(if (selected) colors.primary else colors.bg)
                        .border(
                            1.dp,
                            if (selected) colors.primary else colors.border2,
                            RoundedCornerShape(Tokens.Radius.sm),
                        ),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = todoList.name,
                    style = Tokens.Type.body,
                    color = if (selected) colors.primary else colors.text,
                )
            }
        }
    }
    Spacer(Modifier.height(12.dp))

    Text("任务树预览", style = Tokens.Type.section, color = colors.text)
    Spacer(Modifier.height(2.dp))
    Text(
        "省略上级会同时省略其子项。关闭的分支仍会生成。",
        style = Tokens.Type.meta,
        color = colors.text3,
    )
    Spacer(Modifier.height(4.dp))
    val expanded = state.expandedSkip
    val children = state.nodes.groupBy { it.parentNodeId }
    fun branch(parentId: String?): List<TemplateNode> =
        children[parentId].orEmpty().flatMap { listOf(it) + branch(it.nodeId) }

    branch(null).forEach { node ->
        val omitted = node.nodeId in expanded
        val parentOmitted = node.parentNodeId?.let { it in expanded } == true
        NodeRow(
            node = node,
            title = if (node.isRoot) state.title.ifBlank { state.rootTitle } else TemplateDefinitionParser.labelOf(node),
            omitted = omitted,
            disabled = state.busy || parentOmitted,
            defaultDisabled = !node.branchEnabled,
            activationChanged = node.nodeId in state.changedActivation,
            onToggle = { onToggleSkip(node.nodeId) },
            onToggleActivation = { onToggleActivation(node.nodeId) },
        )
    }
    Spacer(Modifier.height(12.dp))

    Text(
        text = "将生成 ${state.remainingCount} 个节点（模板共 ${state.nodes.size} 个）",
        style = Tokens.Type.meta,
        color = colors.text3,
    )
    Spacer(Modifier.height(10.dp))
    val canSubmit = !state.busy && state.listId != null && state.remainingCount > 0
    Text(
        text = if (state.busy) "正在创建…" else "创建任务",
        style = Tokens.Type.section,
        color = if (canSubmit) colors.onPrimary else colors.text3,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Tokens.Radius.md))
            .background(if (canSubmit) colors.primary else colors.bg)
            .clickable(enabled = canSubmit, onClick = onSubmit)
            .padding(vertical = 12.dp),
    )
}

@Composable
private fun NodeRow(
    node: TemplateNode,
    title: String,
    omitted: Boolean,
    disabled: Boolean,
    defaultDisabled: Boolean,
    activationChanged: Boolean,
    onToggle: () -> Unit,
    onToggleActivation: () -> Unit,
) {
    val colors = TodoTheme.colors
    Column(
        modifier = Modifier.fillMaxWidth()
            .padding(start = (node.depth.coerceIn(0, 4) * 12).dp, top = 6.dp, bottom = 6.dp),
    ) {
        Text(title, style = Tokens.Type.body, color = if (omitted) colors.text3 else colors.text)
        if (!node.isRoot) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(
                    modifier = Modifier.clickable(enabled = !disabled, onClick = onToggle),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = !omitted, onCheckedChange = null, enabled = !disabled)
                    Spacer(Modifier.width(4.dp))
                    Text("生成", style = Tokens.Type.meta, color = colors.text2)
                }
                if (node.isTask && !omitted) {
                    Spacer(Modifier.width(12.dp))
                    Row(
                        modifier = Modifier.clickable(enabled = !disabled, onClick = onToggleActivation),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = activationChanged, onCheckedChange = null, enabled = !disabled)
                        Spacer(Modifier.width(4.dp))
                        Text(if (defaultDisabled) "启用" else "先关闭", style = Tokens.Type.meta, color = colors.text2)
                    }
                }
            }
        }
    }
}
