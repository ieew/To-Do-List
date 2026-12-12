package com.todo.android.core.domain

/**
 * 重演计划 / 设备身份的错误码 → 领域错误。
 *
 * 约定（docs/conventions.md）：
 * - 只按服务端 `code` 分支，**不解析 `message` 做业务判断**；
 * - 未知 code 一律按「不可重试的业务拒绝」处理，不吞掉异常；
 * - 展示给用户的中文文案留在本文件，界面层不再自己拼。
 */
object RecurrenceErrorCodes {
    const val PLAN_NOT_FOUND = "plan_not_found"
    const val PLAN_SOURCE_MISSING = "plan_source_missing"
    const val PLAN_PAUSED = "plan_paused"
    const val PLAN_PAUSE_PENDING = "plan_pause_pending"
    const val PLAN_EXHAUSTED = "plan_exhausted"
    const val PLAN_EXPIRED = "plan_expired"
    const val PLAN_BLOCKED = "plan_blocked"
    const val PLAN_NOT_RUNNABLE = "plan_not_runnable"
    const val PLAN_TARGET_UNAVAILABLE = "plan_target_unavailable"
    const val PLAN_EXECUTOR_UNAVAILABLE = "plan_executor_unavailable"
    const val TRANSFER_IN_PROGRESS = "transfer_in_progress"
    const val TRANSFER_NOT_PENDING = "transfer_not_pending"
    const val INVALID_CRON = "invalid_cron"

    /** 模板来源的修订已过期：设备候选基于旧模板生成，必须重新取模板再展开。 */
    const val REVISION_CONFLICT = "revision_conflict"

    /** 离线候选的 ID 冲突或已被占用：同一份候选自动重试不会成功。 */
    const val CANDIDATE_CONFLICT = "candidate_conflict"

    /** 模板来源引用的模板已被删除或移出工作区（设备本地展开前就会遇到）。 */
    const val TEMPLATE_NOT_FOUND = "template_not_found"
    const val RESERVED_FIELD = "reserved_field"

    const val INVALID_PUBLIC_KEY = "invalid_public_key"
    const val DEVICE_KEY_MISSING = "device_key_missing"
    const val DEVICE_NOT_FOUND = "device_not_found"
    const val DEVICE_REVOKED = "device_revoked"
    const val CHALLENGE_NOT_FOUND = "challenge_not_found"
    const val CHALLENGE_USED = "challenge_used"
    const val CHALLENGE_EXPIRED = "challenge_expired"
    const val INVALID_SIGNATURE = "invalid_signature"

    /** 客户端本地发现的「本机自动提交前置条件缺失」（不是服务端码）。 */
    const val DEVICE_EXECUTION_UNAVAILABLE = "device_execution_unavailable"
}

/**
 * 计划命令的业务拒绝。
 *
 * 继承 [DomainError.Terminal]：这些是「服务端明确拒绝」，重试同样的请求不会成功，
 * 必须由用户改操作（恢复、追加额度、修复挂载位置…）。
 */
class RecurrenceRejected(
    val serverCode: String,
    message: String,
) : DomainError.Terminal(serverCode, message)

/** 计划相关错误码的中文文案；未收录的返回 null。 */
fun recurrenceMessage(code: String): String? = when (code) {
    RecurrenceErrorCodes.PLAN_NOT_FOUND -> "重演计划不存在或已被删除"
    RecurrenceErrorCodes.PLAN_SOURCE_MISSING -> "计划来源（模板或任务）已不可用"
    RecurrenceErrorCodes.PLAN_PAUSED -> "计划已暂停，恢复后才能运行"
    RecurrenceErrorCodes.PLAN_PAUSE_PENDING -> "暂停尚未生效，请等待执行方确认"
    RecurrenceErrorCodes.PLAN_EXHAUSTED -> "计划额度已用尽或已到截止时间，请追加次数"
    RecurrenceErrorCodes.PLAN_EXPIRED -> "计划已到截止时间"
    RecurrenceErrorCodes.PLAN_BLOCKED -> "计划已阻塞：挂载分支关闭或目标已删除"
    RecurrenceErrorCodes.PLAN_NOT_RUNNABLE -> "计划当前不可执行"
    RecurrenceErrorCodes.PLAN_TARGET_UNAVAILABLE -> "挂载的分支已关闭或已删除"
    RecurrenceErrorCodes.PLAN_EXECUTOR_UNAVAILABLE -> "该计划由设备执行，当前客户端不能生成轮次"
    RecurrenceErrorCodes.TRANSFER_IN_PROGRESS -> "已有进行中的执行方交接，请先确认或放弃"
    RecurrenceErrorCodes.TRANSFER_NOT_PENDING -> "没有等待确认的执行方交接"
    RecurrenceErrorCodes.INVALID_CRON -> "Cron 规则或时区不合法"
    RecurrenceErrorCodes.REVISION_CONFLICT -> "模板已被其他设备修改，请重新生成候选后再提交"
    RecurrenceErrorCodes.CANDIDATE_CONFLICT -> "离线候选的任务 ID 冲突或已被占用，已保存为草稿"
    RecurrenceErrorCodes.TEMPLATE_NOT_FOUND -> "计划引用的模板已不存在，请检查计划来源"
    RecurrenceErrorCodes.RESERVED_FIELD -> "该字段由系统维护，不能被普通编辑写入"

    RecurrenceErrorCodes.INVALID_PUBLIC_KEY -> "设备公钥格式不正确"
    RecurrenceErrorCodes.DEVICE_KEY_MISSING -> "设备尚未登记公钥，请先完成设备登记"
    RecurrenceErrorCodes.DEVICE_NOT_FOUND -> "设备不存在或不属于当前账号"
    RecurrenceErrorCodes.DEVICE_REVOKED -> "设备已被吊销，请重新注册"
    RecurrenceErrorCodes.CHALLENGE_NOT_FOUND -> "设备挑战不存在，请重试"
    RecurrenceErrorCodes.CHALLENGE_USED -> "设备挑战已使用，请重试"
    RecurrenceErrorCodes.CHALLENGE_EXPIRED -> "设备挑战已过期，请重试"
    RecurrenceErrorCodes.INVALID_SIGNATURE -> "设备签名校验失败，请重新登记设备密钥"
    RecurrenceErrorCodes.DEVICE_EXECUTION_UNAVAILABLE -> "本机不能作为执行设备，只能管理计划或手动请求"

    else -> null
}

/**
 * 把服务端错误映射成领域错误。
 *
 * 计划与设备身份的错误码优先用本表的中文；其余交给 [DomainError.fromCode]
 * （网络、429、5xx、鉴权、权限、未知码的默认归类）。
 */
fun recurrenceErrorFor(code: String, fallbackMessage: String? = null): DomainError {
    val mapped = recurrenceMessage(code)
    if (mapped != null) {
        // 交接状态与挂载失效属于「结构已变」，让界面提示刷新而不是指责输入。
        return RecurrenceRejected(code, mapped)
    }
    return DomainError.fromCode(code, fallbackMessage?.takeIf { it.isNotBlank() } ?: "请求失败（$code）")
}
