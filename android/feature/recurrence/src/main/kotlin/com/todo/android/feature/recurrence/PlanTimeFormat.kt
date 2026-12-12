package com.todo.android.feature.recurrence

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 计划相关的时间文案。
 *
 * 领域层不做时间格式化（也不读时钟），所以这里全部是「输入毫秒 + 当前时间 + 时区」
 * 的纯函数，便于单测：同一个输入在任何机器上得到同一段中文。
 */
object PlanTimeFormat {
    private val HOUR_MINUTE = DateTimeFormatter.ofPattern("HH:mm", Locale.CHINA)
    private val MONTH_DAY_TIME = DateTimeFormatter.ofPattern("M月d日 HH:mm", Locale.CHINA)
    private val YEAR_MONTH_DAY_TIME = DateTimeFormatter.ofPattern("yyyy年M月d日 HH:mm", Locale.CHINA)

    /** 下一次触发：相对今天给出「今天 / 明天 / 昨天」，更远的显示日期。 */
    fun dueLabel(atMs: Long?, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        if (atMs == null || atMs <= 0) return "未安排"
        val target = Instant.ofEpochMilli(atMs).atZone(zone)
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val time = target.format(HOUR_MINUTE)
        return when (target.toLocalDate()) {
            today -> "今天 $time"
            today.plusDays(1) -> "明天 $time"
            today.minusDays(1) -> "昨天 $time"
            else -> if (target.year == today.year) {
                target.format(MONTH_DAY_TIME)
            } else {
                target.format(YEAR_MONTH_DAY_TIME)
            }
        }
    }

    /** 下一次触发的完整说明：没排定就说明为什么。 */
    fun nextDueHint(atMs: Long?, nowMs: Long, isCron: Boolean, zone: ZoneId = ZoneId.systemDefault()): String {
        if (!isCron) return "仅手动触发，不会自动生成"
        if (atMs == null || atMs <= 0) return "未安排下一次触发"
        return dueLabel(atMs, nowMs, zone)
    }

    /** 轮次时间：历史记录用「月-日 时:分」，跨年补年份。 */
    fun runTimeLabel(atMs: Long, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        if (atMs <= 0) return "时间未知"
        val target = Instant.ofEpochMilli(atMs).atZone(zone)
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        return if (target.year == today.year) {
            target.format(MONTH_DAY_TIME)
        } else {
            target.format(YEAR_MONTH_DAY_TIME)
        }
    }

    /** 触发规则说明：`cron` + 时区，没有规则时说明只手动。 */
    fun triggerLabel(isCron: Boolean, cron: String?, timezone: String?): String {
        if (!isCron) return "手动触发"
        val rule = cron?.takeIf { it.isNotBlank() } ?: return "定时触发（规则缺失）"
        val zone = timezone?.takeIf { it.isNotBlank() }
        return if (zone == null) rule else "$rule · $zone"
    }
}
