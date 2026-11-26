package com.todo.android.core.dsh

/**
 * 降级通道的轮询节奏（§6.4）。
 *
 * 固定 60 秒在两种情况下都是错的：主通道正常时它只是在白烧流量与唤醒；
 * 插件挂了时它又太慢（补投要等一分钟才轮到）。
 *
 * 抽成纯函数是为了能直接测——节奏错了不会崩，只会悄悄耗电，最难在真机上发现。
 */
object DshPollPolicy {

    /** 刚收到 nudge 的这段时间内完全不轮询，靠推送。 */
    const val SIGNAL_WINDOW_MS = 5L * 60_000L

    /** 在线但长时间没信号：慢兜底，防 QoS0 丢 nudge。 */
    const val ONLINE_FALLBACK_MS = 15L * 60_000L

    /** 进程刚起来的前 15 分钟用短间隔，尽快把欠的消息补上。 */
    const val COLD_WINDOW_MS = 15L * 60_000L
    const val COLD_POLL_MS = 2L * 60_000L

    /** 长时间不工作时的间隔。 */
    const val OFFLINE_POLL_MS = 15L * 60_000L

    /** 下一次「醒来」等多久。 */
    fun intervalMs(now: Long, startedAt: Long, online: Boolean, lastNudgeAt: Long): Long {
        val signalFresh = lastNudgeAt > 0 && now - lastNudgeAt < SIGNAL_WINDOW_MS
        return when {
            online && signalFresh -> SIGNAL_WINDOW_MS
            online -> ONLINE_FALLBACK_MS
            now - startedAt < COLD_WINDOW_MS -> COLD_POLL_MS
            else -> OFFLINE_POLL_MS
        }
    }

    /** 醒来后要不要真的 pull：新鲜信号期内只把计时器往后推，不请求。 */
    fun shouldPoll(now: Long, online: Boolean, lastNudgeAt: Long): Boolean {
        val signalFresh = lastNudgeAt > 0 && now - lastNudgeAt < SIGNAL_WINDOW_MS
        return !(online && signalFresh)
    }
}
