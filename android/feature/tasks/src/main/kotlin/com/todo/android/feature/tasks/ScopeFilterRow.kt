package com.todo.android.feature.tasks

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.todo.android.core.designsystem.TodoTheme
import com.todo.android.core.designsystem.Tokens
import com.todo.android.core.domain.TaskScopeType
import com.todo.android.core.domain.TaskScopeType.LIST

/** 筛选行里的一个可选范围：今天 / 全部 / 某个分类。 */
data class ScopeOption(
    val scopeType: TaskScopeType,
    val listId: String? = null,
    val label: String,
)

/**
 * 待办筛选行：`今天 · 全部 · 分类A · 分类B … │ 管理`。
 *
 * 布局约定（产品要求）：
 * - 今天、全部与各分类**平铺**在同一行，不再是「分类 ▾」弹层入口；
 * - 一行放不下时只有分类部分左右滑动；
 * - 最右侧「管理」与紧邻的标签选择器**固定**，不随分类滚动；
 * - 管理按钮里同时管理分类与标签。
 */
@Composable
internal fun ScopeFilterRow(
    options: List<ScopeOption>,
    activeType: TaskScopeType,
    activeListId: String?,
    tagLabel: String?,
    tagsEnabled: Boolean,
    onSelect: (ScopeOption) -> Unit,
    onTags: () -> Unit,
    onManage: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TodoTheme.colors
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // 可滚动区：只包今天/全部/分类，保证窄屏下也不挤压固定区。
        Row(
            modifier = Modifier
                .weight(1f, fill = false)
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            options.forEach { option ->
                val active = option.scopeType == activeType &&
                    (option.scopeType != LIST || option.listId == activeListId)
                FilterChip(
                    label = option.label,
                    active = active,
                    onClick = { onSelect(option) },
                )
            }
        }

        // 固定区：标签选择器 + 管理。分类滚动时它们始终可见。
        FilterChip(
            label = tagLabel ?: "标签",
            active = activeType == TaskScopeType.TAG,
            enabled = tagsEnabled,
            onClick = onTags,
        )
        IconChip(
            icon = Icons.Rounded.Tune,
            description = "管理分类与标签",
            enabled = tagsEnabled,
            onClick = onManage,
        )
    }
}

@Composable
private fun FilterChip(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    val colors = TodoTheme.colors
    Text(
        text = label,
        style = Tokens.Type.chip,
        color = if (active) colors.onPrimary else if (enabled) colors.text2 else colors.text3,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .clip(RoundedCornerShape(Tokens.Radius.full))
            .background(if (active) colors.primary else colors.card)
            .border(1.dp, if (active) colors.primary else colors.border, RoundedCornerShape(Tokens.Radius.full))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    )
}

@Composable
private fun IconChip(icon: ImageVector, description: String, onClick: () -> Unit, enabled: Boolean = true) {
    val colors = TodoTheme.colors
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(RoundedCornerShape(Tokens.Radius.full))
            .background(colors.card)
            .border(1.dp, colors.border, RoundedCornerShape(Tokens.Radius.full))
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = if (enabled) colors.text2 else colors.text3, modifier = Modifier.size(18.dp))
    }
}
