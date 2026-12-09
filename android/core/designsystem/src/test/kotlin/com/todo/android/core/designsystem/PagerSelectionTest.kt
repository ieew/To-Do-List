package com.todo.android.core.designsystem

import org.junit.Assert.assertEquals
import org.junit.Test

class PagerSelectionTest {

    // 日历按天翻页：页号是「距今天多少天」，周条只有 7 格。
    // 第 179 页是本周周一，滑到 181.5 页应当是周内第 2.5 格（0 起算）。
    @Test
    fun 连续页码换算成周内格位() {
        assertEquals(2.5f, positionInGroup(181.5f, 179f, 7), 0.0001f)
        assertEquals(0f, positionInGroup(179f, 179f, 7), 0.0001f)
        assertEquals(6f, positionInGroup(185f, 179f, 7), 0.0001f)
    }

    // 跨周拖动时组首还是旧周：位置顶到最后一格，不能溢出到 7 之后。
    @Test
    fun 跨组拖动时格位夹在两端() {
        assertEquals(6f, positionInGroup(186.9f, 179f, 7), 0.0001f)
        assertEquals(0f, positionInGroup(178.4f, 179f, 7), 0.0001f)
    }

    @Test
    fun 空组不会除零或越界() {
        assertEquals(0f, positionInGroup(12f, 3f, 0), 0.0001f)
    }

    // 强调度决定高亮：正落在格上是 1，跨格移动的中间值是连续过渡，隔一格就该是 0。
    @Test
    fun 强调度随位置连续变化() {
        assertEquals(1f, selectionEmphasis(3, 3f), 0.0001f)
        assertEquals(0.5f, selectionEmphasis(3, 3.5f), 0.0001f)
        assertEquals(0.5f, selectionEmphasis(4, 3.5f), 0.0001f)
        assertEquals(0f, selectionEmphasis(3, 4f), 0.0001f)
        assertEquals(0f, selectionEmphasis(0, 5f), 0.0001f)
    }

    // 极端位置（吸附动画过冲、初始页在组外）也不能给出负数或超过 1 的强调，
    // 否则颜色插值会算出越界色值。
    @Test
    fun 强调度始终落在零到一之间() {
        assertEquals(0f, selectionEmphasis(2, -3f), 0.0001f)
        assertEquals(0f, selectionEmphasis(2, 9f), 0.0001f)
    }
}
