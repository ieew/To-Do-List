package com.todo.android.core.designsystem

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.math.sin

/**
 * 农历 / 节气 / 节日展示工具。
 *
 * 纯函数、不读时钟：日期由调用方给出本地年月日；农历数据表覆盖 1900-2100。
 * 与 Windows 端 `windows/src/lib/lunar.ts` 使用同一张数据表与同一套节气公式，
 * 任何修改必须两端同步，并用 `shared/testvectors/lunar.json` 校验。
 */
object LunarCalendar {

    /** 农历 1900-2100 年闰月/大小月信息表（一年一个整数）。 */
    private val LUNAR_INFO = intArrayOf(
        0x04bd8, 0x04ae0, 0x0a570, 0x054d5, 0x0d260, 0x0d950, 0x16554, 0x056a0, 0x09ad0, 0x055d2, // 1900-1909
        0x04ae0, 0x0a5b6, 0x0a4d0, 0x0d250, 0x1d255, 0x0b540, 0x0d6a0, 0x0ada2, 0x095b0, 0x14977, // 1910-1919
        0x04970, 0x0a4b0, 0x0b4b5, 0x06a50, 0x06d40, 0x1ab54, 0x02b60, 0x09570, 0x052f2, 0x04970, // 1920-1929
        0x06566, 0x0d4a0, 0x0ea50, 0x06e95, 0x05ad0, 0x02b60, 0x186e3, 0x092e0, 0x1c8d7, 0x0c950, // 1930-1939
        0x0d4a0, 0x1d8a6, 0x0b550, 0x056a0, 0x1a5b4, 0x025d0, 0x092d0, 0x0d2b2, 0x0a950, 0x0b557, // 1940-1949
        0x06ca0, 0x0b550, 0x15355, 0x04da0, 0x0a5b0, 0x14573, 0x052b0, 0x0a9a8, 0x0e950, 0x06aa0, // 1950-1959
        0x0aea6, 0x0ab50, 0x04b60, 0x0aae4, 0x0a570, 0x05260, 0x0f263, 0x0d950, 0x05b57, 0x056a0, // 1960-1969
        0x096d0, 0x04dd5, 0x04ad0, 0x0a4d0, 0x0d4d4, 0x0d250, 0x0d558, 0x0b540, 0x0b6a0, 0x195a6, // 1970-1979
        0x095b0, 0x049b0, 0x0a974, 0x0a4b0, 0x0b27a, 0x06a50, 0x06d40, 0x0af46, 0x0ab60, 0x09570, // 1980-1989
        0x04af5, 0x04970, 0x064b0, 0x074a3, 0x0ea50, 0x06b58, 0x055c0, 0x0ab60, 0x096d5, 0x092e0, // 1990-1999
        0x0c960, 0x0d954, 0x0d4a0, 0x0da50, 0x07552, 0x056a0, 0x0abb7, 0x025d0, 0x092d0, 0x0cab5, // 2000-2009
        0x0a950, 0x0b4a0, 0x0baa4, 0x0ad50, 0x055d9, 0x04ba0, 0x0a5b0, 0x15176, 0x052b0, 0x0a930, // 2010-2019
        0x07954, 0x06aa0, 0x0ad50, 0x05b52, 0x04b60, 0x0a6e6, 0x0a4e0, 0x0d260, 0x0ea65, 0x0d530, // 2020-2029
        0x05aa0, 0x076a3, 0x096d0, 0x04afb, 0x04ad0, 0x0a4d0, 0x1d0b6, 0x0d250, 0x0d520, 0x0dd45, // 2030-2039
        0x0b5a0, 0x056d0, 0x055b2, 0x049b0, 0x0a577, 0x0a4b0, 0x0aa50, 0x1b255, 0x06d20, 0x0ada0, // 2040-2049
        0x14b63, 0x09370, 0x049f8, 0x04970, 0x064b0, 0x168a6, 0x0ea50, 0x06b20, 0x1a6c4, 0x0aae0, // 2050-2059
        0x0a2e0, 0x0d2e3, 0x0c960, 0x0d557, 0x0d4a0, 0x0da50, 0x05d55, 0x056a0, 0x0a6d0, 0x055d4, // 2060-2069
        0x052d0, 0x0a9b8, 0x0a950, 0x0b4a0, 0x0b6a6, 0x0ad50, 0x055a0, 0x0aba4, 0x0a5b0, 0x052b0, // 2070-2079
        0x0b273, 0x06930, 0x07337, 0x06aa0, 0x0ad50, 0x14b55, 0x04b60, 0x0a570, 0x054e4, 0x0d160, // 2080-2089
        0x0e968, 0x0d520, 0x0daa0, 0x16aa6, 0x056d0, 0x04ae0, 0x0a9d4, 0x0a2d0, 0x0d150, 0x0f252, // 2090-2099
        0x0d520, // 2100
    )

    private val MONTH_NAMES = arrayOf("正", "二", "三", "四", "五", "六", "七", "八", "九", "十", "冬", "腊")
    private val DAY_TENS = arrayOf("初", "十", "廿", "卅")
    private val DAY_DIGITS = arrayOf("十", "一", "二", "三", "四", "五", "六", "七", "八", "九")

    private val SOLAR_FESTIVALS = mapOf(
        "1-1" to "元旦", "2-14" to "情人节", "3-8" to "妇女节", "3-12" to "植树节",
        "4-1" to "愚人节", "5-1" to "劳动节", "5-4" to "青年节", "6-1" to "儿童节",
        "7-1" to "建党节", "8-1" to "建军节", "9-10" to "教师节", "10-1" to "国庆节",
        "12-24" to "平安夜", "12-25" to "圣诞节",
    )

    private val BASE_EPOCH_DAY = LocalDate.of(1900, 1, 31).toEpochDay()

    enum class Tone { TERM, FESTIVAL, MONTH, DAY }

    data class LunarDate(val year: Int, val month: Int, val day: Int, val isLeap: Boolean)

    data class CellLabel(val text: String, val tone: Tone)

    private fun infoAt(year: Int): Int = LUNAR_INFO.getOrElse(year - 1900) { 0 }

    fun leapMonth(year: Int): Int = infoAt(year) and 0xf

    private fun leapDays(year: Int): Int =
        if (leapMonth(year) == 0) 0 else if ((infoAt(year) and 0x10000) != 0) 30 else 29

    fun lunarMonthDays(year: Int, month: Int): Int =
        if ((infoAt(year) and (0x10000 shr month)) != 0) 30 else 29

    private fun lunarYearDays(year: Int): Int {
        var sum = 348
        var bit = 0x8000
        while (bit > 0x8) {
            if ((infoAt(year) and bit) != 0) sum += 1
            bit = bit shr 1
        }
        return sum + leapDays(year)
    }

    /** 公历日期转农历；超出 1900-01-31 ~ 2100-12-31 返回 null。 */
    fun solarToLunar(year: Int, month: Int, day: Int): LunarDate? {
        val epochDay = runCatching { LocalDate.of(year, month, day).toEpochDay() }.getOrNull() ?: return null
        if (epochDay < BASE_EPOCH_DAY) return null
        if (epochDay > LocalDate.of(2100, 12, 31).toEpochDay()) return null

        var offset = (epochDay - BASE_EPOCH_DAY).toInt()
        var index = 1900
        var days = 0
        while (index < 2101 && offset > 0) {
            days = lunarYearDays(index)
            offset -= days
            index += 1
        }
        if (offset < 0) {
            offset += days
            index -= 1
        }
        val lYear = minOf(index, 2100)
        if (offset < 0) offset = 0

        val leap = leapMonth(lYear)
        var isLeap = false
        var lastDays = 0
        var i = 1
        while (i < 13 && offset > 0) {
            if (leap > 0 && i == leap + 1 && !isLeap) {
                i -= 1
                isLeap = true
                lastDays = leapDays(lYear)
            } else {
                lastDays = lunarMonthDays(lYear, i)
            }
            if (isLeap && i == leap + 1) isLeap = false
            offset -= lastDays
            i += 1
        }
        if (offset == 0 && leap > 0 && i == leap + 1) {
            if (isLeap) {
                isLeap = false
            } else {
                isLeap = true
                i -= 1
            }
        }
        if (offset < 0) {
            offset += lastDays
            i -= 1
        }
        return LunarDate(lYear, i, offset + 1, isLeap)
    }

    fun monthName(lunar: LunarDate): String =
        (if (lunar.isLeap) "闰" else "") + MONTH_NAMES[lunar.month - 1] + "月"

    fun dayName(day: Int): String = when (day) {
        10 -> "初十"
        20 -> "二十"
        30 -> "三十"
        else -> DAY_TENS[day / 10] + DAY_DIGITS[day % 10]
    }

    /** 完整农历文案，如「十月十四」；农历初一显示「十月」。 */
    fun lunarLabel(year: Int, month: Int, day: Int): String? {
        val lunar = solarToLunar(year, month, day) ?: return null
        return if (lunar.day == 1) monthName(lunar) else dayName(lunar.day)
    }

    // ---------------- 节气 ----------------

    private val RAD = Math.PI / 180.0

    private fun sunApparentLongitude(jd: Double): Double {
        val t = (jd - 2451545.0) / 36525.0
        val l0 = 280.46646 + 36000.76983 * t + 0.0003032 * t * t
        val m = (357.52911 + 35999.05029 * t - 0.0001537 * t * t) * RAD
        val c = (1.914602 - 0.004817 * t - 0.000014 * t * t) * sin(m) +
            (0.019993 - 0.000101 * t) * sin(2 * m) +
            0.000289 * sin(3 * m)
        val omega = (125.04 - 1934.136 * t) * RAD
        return normalize360(l0 + c - 0.00569 - 0.00478 * sin(omega))
    }

    private fun normalize360(value: Double): Double = ((value % 360) + 360) % 360

    private val TERM_NAMES = arrayOf(
        "小寒", "大寒", "立春", "雨水", "惊蛰", "春分", "清明", "谷雨",
        "立夏", "小满", "芒种", "夏至", "小暑", "大暑", "立秋", "处暑",
        "白露", "秋分", "寒露", "霜降", "立冬", "小雪", "大雪", "冬至",
    )

    private fun solarTermDate(year: Int, index: Int): Pair<Int, Int> {
        val target = normalize360(285.0 + index * 15.0)
        var jd = 2451545.0 + 365.2422 * (year - 2000) + 0.5 + index * 15.2184
        for (iter in 0 until 40) {
            val actual = sunApparentLongitude(jd)
            var diff = normalize360(target - actual)
            if (diff > 180) diff -= 360
            if (abs(diff) < 1e-7) break
            jd += diff / 0.985647
        }
        // UT 儒略日 → UTC 时间戳 → 北京时间日期（只用日期部分，不做时区换算的二次叠加）
        val utcMs = ((jd - 2440587.5) * 86400000.0).toLong()
        val date = Instant.ofEpochMilli(utcMs).atOffset(ZoneOffset.ofHours(8)).toLocalDate()
        return date.monthValue to date.dayOfMonth
    }

    private val termCache = HashMap<Int, Map<Int, String>>()

    private fun solarTermsOfYear(year: Int): Map<Int, String> = termCache.getOrPut(year) {
        buildMap {
            for (index in 0 until 24) {
                val (month, day) = solarTermDate(year, index)
                put(month * 100 + day, TERM_NAMES[index])
            }
        }
    }

    /** 该日是否节气，返回节气名；不是则返回 null。 */
    fun termOf(year: Int, month: Int, day: Int): String? {
        if (year < 1900 || year > 2100) return null
        return solarTermsOfYear(year)[month * 100 + day]
    }

    // ---------------- 节日 ----------------

    private fun weekdayOf(year: Int, month: Int, day: Int): Int =
        LocalDate.of(year, month, day).dayOfWeek.value % 7

    /** 某月第 n 个星期 dayOfWeek（0=周日）的日期；不存在时返回 0。 */
    private fun nthWeekday(year: Int, month: Int, nth: Int, dayOfWeek: Int): Int {
        val first = weekdayOf(year, month, 1)
        val day = 1 + ((dayOfWeek - first + 7) % 7) + (nth - 1) * 7
        val monthDays = LocalDate.of(year, month, 1).lengthOfMonth()
        return if (day <= monthDays) day else 0
    }

    private fun solarFestivalOf(year: Int, month: Int, day: Int): String? {
        SOLAR_FESTIVALS["$month-$day"]?.let { return it }
        if (month == 5 && nthWeekday(year, month, 2, 0) == day) return "母亲节"
        if (month == 6 && nthWeekday(year, month, 3, 0) == day) return "父亲节"
        if (month == 11 && nthWeekday(year, month, 4, 4) == day) return "感恩节"
        return null
    }

    private fun lunarFestivalOf(lunar: LunarDate): String? {
        if (lunar.isLeap) return null
        when ("${lunar.month}-${lunar.day}") {
            "1-1" -> return "春节"
            "1-15" -> return "元宵"
            "2-2" -> return "龙抬头"
            "5-5" -> return "端午"
            "7-7" -> return "七夕"
            "7-15" -> return "中元"
            "8-15" -> return "中秋"
            "9-9" -> return "重阳"
            "12-8" -> return "腊八"
            "12-23" -> return "小年"
        }
        if (lunar.month == 12 && lunar.day == lunarMonthDays(lunar.year, 12)) return "除夕"
        return null
    }

    /**
     * 日历单元格副标题：节气 > 公历节日 > 农历节日 > 农历初一（月名）> 农历日。
     * 超出农历数据范围返回 null（调用方隐藏副标题）。
     */
    fun cellLabel(year: Int, month: Int, day: Int): CellLabel? {
        termOf(year, month, day)?.let { return CellLabel(it, Tone.TERM) }
        solarFestivalOf(year, month, day)?.let { return CellLabel(it, Tone.FESTIVAL) }
        val lunar = solarToLunar(year, month, day) ?: return null
        lunarFestivalOf(lunar)?.let { return CellLabel(it, Tone.FESTIVAL) }
        return if (lunar.day == 1) {
            CellLabel(monthName(lunar), Tone.MONTH)
        } else {
            CellLabel(dayName(lunar.day), Tone.DAY)
        }
    }
}
