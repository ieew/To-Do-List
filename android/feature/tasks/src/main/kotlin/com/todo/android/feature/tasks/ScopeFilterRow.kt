package com.todo.android.feature.tasks

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.pager.PagerState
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
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.todo.android.core.designsystem.TodoTheme
import com.todo.android.core.designsystem.Tokens
import com.todo.android.core.designsystem.pagerSelection
import com.todo.android.core.designsystem.selectionEmphasis
import com.todo.android.core.domain.TaskScopeType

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
 *
 * 高亮位置是**连续**的（1.5 表示 1 号正滑到 2 号），由 [pagerState] 的连续偏移给出：
 * 拖动翻页时高亮在两片之间连续移动（跟手），点选或跳转时平滑滑过去。
 * 原先按 activeType/listId 逐个比对布尔值 —— 布尔值只在吸附完成后才变，
 * 于是拖动途中高亮完全不动，落定后又整块瞬切，看着就是「不跟手 + 闪一下」。
 *
 * 连续页码在这里读、不往上提：它拖动时每帧都变，提到屏幕顶层会把整页拖进每帧重组。
 * [pagerState] 为空表示当前是单页模式（搜索），高亮退回 [staticActiveIndex]。
 */
@Composable
internal fun ScopeFilterRow(
    options: List<ScopeOption>,
    pagerState: PagerState?,
    staticActiveIndex: Float,
    tagActive: Boolean,
    tagLabel: String?,
    tagsEnabled: Boolean,
    onSelect: (ScopeOption) -> Unit,
    onTags: () -> Unit,
    onManage: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeIndex = pagerState?.let { pagerSelection(it) } ?: staticActiveIndex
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
            options.forEachIndexed { index, option ->
                FilterChip(
                    label = option.label,
                    emphasis = selectionEmphasis(index, activeIndex),
                    onClick = { onSelect(option) },
                )
            }
        }

        // 固定区：标签选择器 + 管理。分类滚动时它们始终可见。
        FilterChip(
            label = tagLabel ?: "标签",
            emphasis = if (tagActive) 1f else 0f,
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

/**
 * 一枚筛选 chip。[emphasis] 是 0..1 的选中程度：底色、描边、文字都按它插值，
 * 于是「选中」不是一个布尔开关，而是一个可以连续移动的位置。
 */
@Composable
private fun FilterChip(
    label: String,
    emphasis: Float,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    val colors = TodoTheme.colors
    val shape = RoundedCornerShape(Tokens.Radius.full)
    val base = if (enabled) colors.text2 else colors.text3
    Text(
        text = label,
        style = Tokens.Type.chip,
        color = lerp(base, colors.onPrimary, emphasis),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .clip(shape)
            .background(lerp(colors.card, colors.primary, emphasis))
            .border(1.dp, lerp(colors.border, colors.primary, emphasis), shape)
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
