package com.todo.android.feature.recurrence

import com.todo.android.core.data.schedule.CandidateRecord
import com.todo.android.core.data.schedule.LocalScheduleState
import com.todo.android.core.domain.LocalScheduleAvailability

/**
 * 「本机调度」状态卡片的中文文案。
 *
 * 纯函数：输入判定结果 + 本地状态 + 当前时间，输出固定几行文本，便于单测，
 * 也保证详情页与列表页的说法一致。不读时钟、不碰数据库。
 */
object LocalScheduleText {
    /** 一行摘要，用于列表页顶部。 */
    fun summary(availability: LocalScheduleAvailability, schedule: LocalScheduleState, nowMs: Long): String {
        if (!availability.isEnabled) return "本机调度未启用：${availability.reasonOrEmpty}"
        val lastCheck = schedule.lastCheckAtMs
            ?.let { PlanTimeFormat.runTimeLabel(it, nowMs) }
            ?: "尚未检查"
        val result = schedule.lastResult.ifBlank { "尚无结果" }
        return "本机调度已启用 · 上次检查 $lastCheck · $result"
    }

    /**
     * 计划卡上的「候选状态」行。
     *
     * 只用一个纯函数生成，保证列表卡与详情页说法一致；`null` 表示本机还没生成过候选，
     * 此时界面不显示这一行（避免给每个计划都塞一行空状态）。
     *
     * 草稿提示写在这里而不是拼进 [CandidateRecord.message]：草稿是本地状态，
     * 与服务端给的失败原因分开表达。
     */
    fun candidateLine(record: CandidateRecord?, nowMs: Long): String? {
        val value = record ?: return null
        val parts = ArrayList<String>(5)
        parts += "候选：${value.resultLabel}"
        if (value.nodeCount > 0) parts += "${value.nodeCount} 个节点"
        parts += PlanTimeFormat.runTimeLabel(value.generatedAtMs, nowMs)
        // 成功时的 message 只是「已用本机提交一轮」，节点数与时间已经表达，不重复。
        if (value.result != CandidateRecord.RESULT_SUBMITTED && value.message.isNotBlank()) {
            parts += value.message
        }
        if (value.isDraft) parts += "已保留草稿"
        if (value.retried) parts += "已重新取模板重试"
        return parts.joinToString(" · ")
    }

    /** 详情页卡片：是否启用、上次检查时间、上次结果。 */
    fun rows(
        availability: LocalScheduleAvailability,
        schedule: LocalScheduleState,
        nowMs: Long,
    ): List<Pair<String, String>> {
        val rows = ArrayList<Pair<String, String>>(3)
        rows += "状态" to if (availability.isEnabled) {
            "已启用（前台每分钟检查，后台由系统兜底）"
        } else {
            "未启用：${availability.reasonOrEmpty}"
        }
        rows += "上次检查" to (
            schedule.lastCheckAtMs?.let { PlanTimeFormat.runTimeLabel(it, nowMs) } ?: "尚未检查"
            )
        val result = schedule.lastResult.ifBlank { "尚无结果" }
        val error = schedule.lastError?.takeIf { it.isNotBlank() }
        rows += "上次结果" to if (error == null) result else "$result（$error）"
        return rows
    }

    /**
     * 「查看草稿」弹窗里的元数据行：只有节点数、模板修订、错误码与生成时间。
     *
     * 草稿本体（候选文档 JSON）含任务标题等正文，只留在本地存储；这里给的全是标量字段，
     * 展示或复制都不会泄漏正文。错误码直接用 [CandidateRecord.result]：草稿只在
     * `candidate_conflict` 时保留，因此它同时也是失败原因。
     */
    fun draftRows(record: CandidateRecord, nowMs: Long): List<Pair<String, String>> {
        val rows = ArrayList<Pair<String, String>>(4)
        rows += "节点数" to if (record.nodeCount > 0) "${record.nodeCount} 个" else "未记录"
        rows += "模板修订" to if (record.revision > 0) {
            "修订 ${record.revision}"
        } else {
            "不适用（非模板来源）"
        }
        rows += "错误码" to "${record.result}（${record.resultLabel}）"
        rows += "生成时间" to PlanTimeFormat.runTimeLabel(record.generatedAtMs, nowMs)
        return rows
    }
}
