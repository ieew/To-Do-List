package com.todo.android.core.designsystem

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.todo.android.core.domain.ClosedBranchVisibility

/**
 * 「显示已关闭分支」入口（列表、日历、统计共用同一视觉与文案）。
 *
 * 关闭的分支保留数据与历史，但默认不进常规视图；这个开关只控制可见性/统计口径，
 * 不改任何数据。判据与文案来自 [ClosedBranchVisibility]，三处界面说法一致。
 *
 * 没有已关闭分支时不占位置：否则用户点半天也看不出变化。
 */
@Composable
fun ClosedBranchesToggle(
    showClosed: Boolean,
    closedCount: Int,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (closedCount == 0) return
    val colors = TodoTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Tokens.Radius.sm))
            .clickable(onClick = onToggle)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = ClosedBranchVisibility.toggleLabel(showClosed, closedCount),
            style = Tokens.Type.chip,
            color = colors.text3,
        )
        Spacer(Modifier.weight(1f))
        Text(
            text = ClosedBranchVisibility.stateLabel(showClosed),
            style = Tokens.Type.chip,
            color = colors.text3,
        )
    }
}
