package com.todo.android.core.domain

/**
 * 计划手动请求（`recurrence_request`）的领域模型。
 *
 * 协议 19.5：计划由**某台设备**执行时，非执行方客户端只能把「运行一轮」的
 * 请求排进队列（`POST /v1/recurrence/plans/{id}/run` → `queued: true`），
 * 由唯一执行方自己拉取、处理并提交轮次。请求不是 op，也不进投影：
 * 状态只来自 `GET /v1/recurrence/plans/{id}/requests`。
 */
data class PlanRunRequest(
    val requestId: String,
    val planId: String,
    /** 发起请求的用户 ID；取消权限按它判定（发起者或 owner/editor）。 */
    val requestedBy: String,
    val status: String,
    val createdAtMs: Long,
    val handledAtMs: Long? = null,
) {
    val pending: Boolean get() = status == PlanRunRequestStatus.PENDING

    /** 请求状态的中文说明；未知值原样展示，不吞服务端新增状态。 */
    val statusLabel: String
        get() = when (status) {
            PlanRunRequestStatus.PENDING -> "等待执行设备处理"
            PlanRunRequestStatus.CANCELLED -> "已取消"
            PlanRunRequestStatus.DONE -> "已处理"
            PlanRunRequestStatus.FAILED -> "处理失败"
            "" -> "未知"
            else -> status
        }

    companion object {
        /** 服务端按 `created_at_ms` 升序返回；这里再排一次，保证界面顺序稳定。 */
        fun sortByCreated(requests: List<PlanRunRequest>): List<PlanRunRequest> =
            requests.sortedWith(compareBy({ it.createdAtMs }, { it.requestId }))
    }
}

object PlanRunRequestStatus {
    const val PENDING = "pending"
    const val CANCELLED = "cancelled"
    const val DONE = "done"
    const val FAILED = "failed"
}

/**
 * 手动请求的展示判定（纯函数，便于单测）。
 *
 * 文案集中在这里：列表卡、详情页与取消确认都读同一份，避免出现三种说法。
 */
object PlanRunRequestPolicy {
    /** 排队成功后的提示：必须说清「还没开始跑」，否则用户会以为任务已经生成。 */
    const val QUEUED_MESSAGE = "已排队，等待执行设备处理"

    /** 只有等待中的请求可以取消；已处理/已取消再取消服务端会原样返回。 */
    fun cancelable(request: PlanRunRequest): Boolean = request.pending

    /** 等待中的请求条数（列表卡只显示这个数，不展开正文）。 */
    fun pendingCount(requests: List<PlanRunRequest>): Int = requests.count { it.pending }

    /**
     * 列表卡的一行摘要；没有待处理请求时为 null（不占位）。
     *
     * 服务端的 `requested_by` 是**用户 ID**，不是设备 ID，不能拿来判断「是否本机
     * 发起」。界面把本机发起且仍在等待的 request_id 传进来即可区分。
     *
     * @param localRequestIds 本机发起、且仍处于等待态的请求 ID
     */
    fun summaryLine(
        requests: List<PlanRunRequest>,
        localRequestIds: Set<String> = emptySet(),
    ): String? {
        val pending = requests.filter { it.pending }
        if (pending.isEmpty()) return null
        val mine = localRequestIds.any { id -> pending.any { it.requestId == id } }
        // 已排队的请求不区分「谁发起的」都不影响执行方处理，文案保持中性，
        // 只在本机发起的请求上补一句「可在详情页取消」。
        return if (mine) {
            "$QUEUED_MESSAGE（${pending.size} 条，可在详情页取消）"
        } else {
            "${pending.size} 条运行请求等待执行设备处理"
        }
    }

    /** 详情页的请求列表标题。 */
    fun sectionTitle(requests: List<PlanRunRequest>): String {
        val pending = pendingCount(requests)
        return if (pending == 0) "运行请求" else "运行请求（$pending 条待处理）"
    }
}
