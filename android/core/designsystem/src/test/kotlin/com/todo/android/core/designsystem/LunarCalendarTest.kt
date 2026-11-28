package com.todo.android.core.designsystem

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 农历/节气/节日对照 `shared/testvectors/lunar.json`（与 Windows 端共用同一向量）。
 * 向量不是手抄：任何算法改动都要先改向量源文件，再由两端测试校验。
 */
class LunarCalendarTest {

    private fun vectorFile(): File {
        var dir = File("").absoluteFile
        repeat(8) {
            val candidate = File(dir, "shared/testvectors/lunar.json")
            if (candidate.exists()) return candidate
            dir = dir.parentFile ?: dir
        }
        error("找不到 shared/testvectors/lunar.json（从 ${File("").absolutePath} 向上未找到）")
    }

    private data class Case(
        val y: Int,
        val m: Int,
        val d: Int,
        val lunar: List<Int?>?,
        val cell: String?,
        val tone: String?,
    )

    private fun cases(): List<Case> {
        val root = Json.parseToJsonElement(vectorFile().readText()).jsonObject
        return root["cases"]!!.jsonArray.map { element ->
            val obj = element.jsonObject
            val lunar = obj["lunar"]?.jsonArray?.map { it.jsonPrimitive.content.toIntOrNull() }
            Case(
                y = obj["y"]!!.jsonPrimitive.content.toInt(),
                m = obj["m"]!!.jsonPrimitive.content.toInt(),
                d = obj["d"]!!.jsonPrimitive.content.toInt(),
                lunar = lunar,
                cell = obj["cell"]?.jsonPrimitive?.content,
                tone = obj["tone"]?.jsonPrimitive?.content,
            )
        }
    }

    private fun toneName(tone: LunarCalendar.Tone): String = when (tone) {
        LunarCalendar.Tone.TERM -> "term"
        LunarCalendar.Tone.FESTIVAL -> "festival"
        LunarCalendar.Tone.MONTH -> "month"
        LunarCalendar.Tone.DAY -> "day"
    }

    @Test
    fun vectors_cover_both_platforms() {
        val list = cases()
        assertEquals("测试向量数量", 25, list.size)
        list.forEach { case ->
            val lunar = LunarCalendar.solarToLunar(case.y, case.m, case.d)
            if (case.lunar == null) {
                assertNull("${case.y}-${case.m}-${case.d} 应无农历", lunar)
            } else {
                assertEquals("${case.y}-${case.m}-${case.d} 农历年", case.lunar[0], lunar?.year)
                assertEquals("${case.y}-${case.m}-${case.d} 农历月", case.lunar[1], lunar?.month)
                assertEquals("${case.y}-${case.m}-${case.d} 农历日", case.lunar[2], lunar?.day)
                assertEquals("${case.y}-${case.m}-${case.d} 闰月", case.lunar[3] == 1, lunar?.isLeap)
            }
            val cell = LunarCalendar.cellLabel(case.y, case.m, case.d)
            assertEquals("${case.y}-${case.m}-${case.d} 副标题", case.cell, cell?.text)
            assertEquals("${case.y}-${case.m}-${case.d} 副标题类型", case.tone, cell?.tone?.let(::toneName))
        }
    }

    @Test
    fun lunarLabel_matches_cell_convention() {
        // 初一用月名，其余用日名；与日历单元格口径一致
        assertEquals("十月", LunarCalendar.lunarLabel(2026, 11, 9))
        assertEquals("十四", LunarCalendar.lunarLabel(2026, 11, 22))
        assertEquals("三十", LunarCalendar.lunarLabel(2026, 11, 8))
        assertNull(LunarCalendar.lunarLabel(1900, 1, 30))
    }

    @Test
    fun solarTerms_2024_match_public_almanac() {
        val expected = listOf(
            Triple("小寒", 1, 6), Triple("大寒", 1, 20), Triple("立春", 2, 4), Triple("雨水", 2, 19),
            Triple("惊蛰", 3, 5), Triple("春分", 3, 20), Triple("清明", 4, 4), Triple("谷雨", 4, 19),
            Triple("立夏", 5, 5), Triple("小满", 5, 20), Triple("芒种", 6, 5), Triple("夏至", 6, 21),
            Triple("小暑", 7, 6), Triple("大暑", 7, 22), Triple("立秋", 8, 7), Triple("处暑", 8, 22),
            Triple("白露", 9, 7), Triple("秋分", 9, 22), Triple("寒露", 10, 8), Triple("霜降", 10, 23),
            Triple("立冬", 11, 7), Triple("小雪", 11, 22), Triple("大雪", 12, 6), Triple("冬至", 12, 21),
        )
        expected.forEach { (name, month, day) ->
            assertEquals("2024-$month-$day", name, LunarCalendar.termOf(2024, month, day))
        }
    }
}
