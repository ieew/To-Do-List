package com.todo.android.core.sync

import com.todo.android.core.network.wire.WirePlanRunResponse

/**
 * 「手动运行一轮」的两种结果（协议 19.5）。
 *
 * 服务端按计划执行方分流：
 * - 执行方是**服务器**或**本机**：直接生成一轮，返回轮次信息 → [Submitted]；
 * - 执行方是**另一台设备**：本机没有设备持有证明，只能排队 → [Queued]。
 *
 * 两种结果对界面的含义完全不同：前者已经生成任务，后者只是「请求已发出」，
 * 必须分开表达，不能让用户以为任务已经建好。
 */
sealed interface ManualRunOutcome {
    /** 已生成一轮：`run` 是服务端返回的轮次快照。 */
    data class Submitted(val run: WirePlanRunResponse) : ManualRunOutcome

    /** 已排队：等待执行设备拉取并处理；`requestId` 可用于取消。 */
    data class Queued(
        val requestId: String,
        val status: String,
        /** 服务端附带的说明（不保证存在）。 */
        val message: String? = null,
    ) : ManualRunOutcome

    companion object {
        /**
         * 按响应体判断是「已生成」还是「已排队」。
         *
         * 判据只有 `queued` 字段：服务端排队时明确返回 `queued: true`，
         * 生成轮次时该字段缺省。不解析 `status` 文字做业务判断。
         */
        fun from(response: WirePlanRunResponse, fallbackRequestId: String): ManualRunOutcome =
            if (response.queued) {
                Queued(
                    requestId = response.requestId?.takeIf { it.isNotBlank() } ?: fallbackRequestId,
                    status = response.status.ifBlank { "pending" },
                    message = response.message,
                )
            } else {
                Submitted(response)
            }
    }
}
