package com.todo.android.core.designsystem

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import kotlin.math.abs

/**
 * 分页的连续选中位置，单位是页：2.5 表示 2 号页正滑到一半。
 *
 * 为什么需要它：分页的选中态有两个来源，混用就只能在「跟手」和「不闪」之间二选一。
 * - 手指拖动 / 吸附动画进行中：高亮必须跟着 pager 的连续偏移走，否则松手前高亮不动，手感发死；
 * - 松手之后：高亮落在稳定页上，否则吸附途经的每一页都会回写一次状态，来回覆盖就是闪动。
 *
 * 用法约定：**业务状态只认稳定页**（用 `settledPage` 回写 ViewModel），视觉一律读这个连续值。
 * 两者最终必然相等，所以不会互相覆盖 —— 这是修好闪动之后还能跟手的关键。
 *
 * 两种取值的切换点：
 * - 滚动中直接返回 pager 的原始连续值。不走动画通道，才真的贴着手指走；
 * - 非滚动时返回 `animateFloatAsState` 的插值结果，于是跨页跳转（`scrollToPage` 瞬移）
 *   会从旧位置平滑滑到新位置，看起来是「滑过去」而不是闪过去。
 * 松手的一瞬间原值已经到位，插值结果紧贴着它收尾，不会回弹。
 */
@Composable
fun pagerSelection(pagerState: PagerState): Float {
    val raw = if (pagerState.isScrollInProgress) {
        pagerState.currentPage + pagerState.currentPageOffsetFraction
    } else {
        pagerState.settledPage.toFloat()
    }
    // 始终把原值喂给插值器：滚动中它一路跟着走，落定后两者只差最后几个百分点，
    // 所以非滚动时改用插值结果只是补上收尾，不会把位置拉回旧的一页。
    val animated by animateFloatAsState(
        targetValue = raw,
        animationSpec = tween(Tokens.Motion.BASE),
        label = "pagerSelection",
    )
    return if (pagerState.isScrollInProgress) raw else animated
}
/**
 * 连续页码 → 组内格位：减去组首页号，再夹在 `0..count-1`。
 *
 * 必须显式换算的理由：页号是绝对量（日历里就是「距今天多少天」），而组内只有几格。
 * 直接拿页号当格号，强调值会整条落到 0 之外 —— 高亮看起来像凭空消失了。
 * 跨组（跨周）拖动时组首还是旧的，位置会顶到最后一格；落定后组首与页号同步进位，格位连续。
 */
fun positionInGroup(page: Float, groupStartPage: Float, count: Int): Float =
    if (count <= 0) 0f else (page - groupStartPage).coerceIn(0f, (count - 1).toFloat())

/**
 * 某个格子在当前位置下的强调程度：正落在格上是 1，离一整格及更远是 0，跨格移动时是连续的中间值。
 *
 * 两处高亮共用它，才能保证「日历周条」和「待办筛选行」的移动手感一致。
 */
fun selectionEmphasis(index: Int, position: Float): Float =
    (1f - abs(index - position)).coerceIn(0f, 1f)
