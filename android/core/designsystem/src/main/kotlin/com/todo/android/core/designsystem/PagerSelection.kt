package com.todo.android.core.designsystem

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.tween
import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.unit.IntOffset
import kotlin.math.abs

/** 页面切换的统一节奏：内容滑动、高亮插值、标题过渡都用同一个时长与曲线。 */
val PagerMotion: FiniteAnimationSpec<Float> =
    tween(Tokens.Motion.PAGER, easing = FastOutSlowInEasing)

/** 同上，给 slideIn/slideOut 这种以像素位移为目标的动画用。 */
val PagerSlideMotion: FiniteAnimationSpec<IntOffset> =
    tween(Tokens.Motion.PAGER, easing = FastOutSlowInEasing)

/**
 * 分页的连续选中位置，单位是页：2.5 表示 2 号页正滑到一半。
 *
 * 为什么需要它：分页的选中态有两个来源，混用就只能在「跟手」和「不闪」之间二选一。
 * - 手指拖动 / 吸附动画进行中：高亮必须跟着 pager 的连续偏移走，否则松手前高亮不动，手感发死；
 * - 松手之后：高亮要平滑落到目标页，否则跨页跳转会整块瞬切。
 *
 * 用法约定：**业务状态只认稳定页**（用 `settledPage` 回写 ViewModel），视觉一律读这里的连续值。
 *
 * 实现上有两个坑，都是「切一下又跳回去」这种一闪：
 *
 * 1. **不要用 `settledPage` 当锚**。它在吸附结束的那一帧可能还是旧页，而 `currentPage` 那一刻
 *    已经是目标页。松手瞬间换成 settledPage 会先跳回旧页、下一帧再跳回新页 —— 看起来就是「闪一下」。
 *    这里全程用 `currentPage + currentPageOffsetFraction`，它在整段手势里都是连续的。
 * 2. **不要用 `animateFloatAsState` 做跟随**。它每次 target 变化都重启一段动画，拖动时值一路滞后，
 *    而滚动中我们又直接把原值展示出去 —— 松手切回插值结果时，滞后量会一次性暴露，又是一闪。
 *    改用 `Animatable`：滚动中每帧 `snapTo` 原值（零滞后，且内部状态与展示值始终一致），
 *    非滚动时才 `animateTo` 目标页（跨页瞬移因此平滑滑过去）。
 *
 * 时长用 [Tokens.Motion.PAGER]，与相邻页滑动的 `animateScrollToPage` 同一个值：
 * 跨页时内容是瞬移的，高亮若比内容慢一截，用户就会觉得「点了之后高亮才追上来」。
 */
@Composable
fun pagerSelection(pagerState: PagerState): Float {
    val selection = remember(pagerState) { Animatable(pagerState.currentPage.toFloat()) }
    LaunchedEffect(pagerState) {
        snapshotFlow {
            pagerState.isScrollInProgress to
                (pagerState.currentPage + pagerState.currentPageOffsetFraction)
        }.collect { (scrolling, position) ->
            if (scrolling) {
                // 拖动与吸附：贴着 pager 走，不加任何动画延迟。
                selection.snapTo(position)
            } else {
                // 非滚动：目标页。起点就是刚才 snapTo 的位置，所以不会回退。
                // 程序化 scrollToPage 的 isScrollInProgress 在同一帧内 true→false，观察不到，
                // 于是这里把位置从旧页插值到新页 —— 跨页跳转看起来是「滑过去」。
                selection.animateTo(position, PagerMotion)
            }
        }
    }
    return selection.value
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
