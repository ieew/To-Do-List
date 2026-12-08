package com.todo.android.feature.tasks

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.todo.android.core.designsystem.TodoTheme
import com.todo.android.core.designsystem.Tokens

/** 「管理」弹层里的两个页签。 */
internal enum class ManageTab(val label: String) {
    CATEGORY("分类"),
    TAG("标签"),
}

/**
 * 筛选行最右侧「管理」打开的弹层：分类管理与标签管理合一入口。
 *
 * 两个页签各自复用 [TaskCategoriesSheet] 与 [TaskTagsSheet] 的完整能力
 * （新建 / 改名 / 改色 / 删除 / 显隐），这里只负责切换与容器。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TaskManageSheet(
    state: TasksUiState,
    viewModel: TasksViewModel,
    onDismiss: () -> Unit,
    onCategorySelected: (String) -> Unit,
    onTagSelected: (String) -> Unit,
    initialTab: ManageTab = ManageTab.CATEGORY,
) {
    val colors = TodoTheme.colors
    var tab by remember { mutableStateOf(initialTab) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.card,
    ) {
        Column(modifier = Modifier.padding(bottom = 8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("管理", style = Tokens.Type.pageTitle, color = colors.text)
                ManageTab.entries.forEach { item ->
                    val active = tab == item
                    Text(
                        text = item.label,
                        style = Tokens.Type.chip,
                        color = if (active) colors.onPrimary else colors.text2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .clip(RoundedCornerShape(Tokens.Radius.full))
                            .background(if (active) colors.primary else colors.card)
                            .clickable { tab = item }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
            // 页签切换时保留各自的滚动位置与展开态：直接复用各自的内容体。
            when (tab) {
                ManageTab.CATEGORY -> TaskCategoriesSheet(
                    state = state,
                    viewModel = viewModel,
                    onDismiss = onDismiss,
                    onSelected = onCategorySelected,
                    embedded = true,
                )
                ManageTab.TAG -> TaskTagsSheet(
                    state = state,
                    viewModel = viewModel,
                    onDismiss = onDismiss,
                    onSelected = onTagSelected,
                    embedded = true,
                )
            }
        }
    }
}
