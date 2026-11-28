//! 降级通道的自适应轮询节奏（docs/dsh-push-reliability-design.md §6.4）。
//!
//! 与 Android `DshPollPolicy` 完全同参：主通道在线时只做慢兜底，实时性交给 nudge；
//! 离线时先用短间隔把欠的消息补投，再降频。抽成纯函数是为了能直接测——
//! 节奏错了不会崩，只会悄悄耗流量，最难在真机上发现。

/// 刚收到 nudge 的这段时间内完全不轮询，靠推送。
pub const SIGNAL_WINDOW_MS: i64 = 5 * 60_000;

/// 在线但长时间没信号：慢兜底，防 QoS0 丢 nudge。
pub const ONLINE_FALLBACK_MS: i64 = 15 * 60_000;

/// 进程刚起来的前 15 分钟用短间隔，尽快把欠的消息补上。
pub const COLD_WINDOW_MS: i64 = 15 * 60_000;
pub const COLD_POLL_MS: i64 = 2 * 60_000;

/// 长时间不工作时的间隔。
pub const OFFLINE_POLL_MS: i64 = 15 * 60_000;

/// 下一次轮询的间隔（毫秒），以及这次醒来是否真的 pull。
///
/// - 在线且 5 分钟内有 nudge：只推计时器不 pull；
/// - 在线无新鲜信号：15 分钟慢兜底；
/// - 离线冷启动前 15 分钟：2 分钟快速补投；
/// - 之后：15 分钟。
pub fn poll_delay_ms(now: i64, started_at: i64, connected: bool, last_nudge_at: i64) -> (i64, bool) {
    let signal_fresh = last_nudge_at > 0 && now - last_nudge_at < SIGNAL_WINDOW_MS;
    if connected && signal_fresh {
        (SIGNAL_WINDOW_MS, false)
    } else if connected {
        (ONLINE_FALLBACK_MS, true)
    } else if now - started_at < COLD_WINDOW_MS {
        (COLD_POLL_MS, true)
    } else {
        (OFFLINE_POLL_MS, true)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const START: i64 = 1_000_000;

    #[test]
    fn online_with_fresh_nudge_skips_pull() {
        let now = START + 60_000;
        let (interval, should_pull) = poll_delay_ms(now, START, true, now - 30_000);
        assert_eq!(interval, SIGNAL_WINDOW_MS);
        assert!(!should_pull);
    }

    #[test]
    fn online_without_signal_falls_back_slowly() {
        let now = START + 10 * 60_000;
        // nudge 已超过 5 分钟：信号不新鲜，走 15 分钟兜底。
        let (interval, should_pull) = poll_delay_ms(now, START, true, now - 6 * 60_000);
        assert_eq!(interval, ONLINE_FALLBACK_MS);
        assert!(should_pull);

        // 从未收到 nudge 也按在线兜底处理。
        let (interval, should_pull) = poll_delay_ms(now, START, true, 0);
        assert_eq!(interval, ONLINE_FALLBACK_MS);
        assert!(should_pull);
    }

    #[test]
    fn offline_cold_start_polls_fast() {
        let now = START + 60_000;
        let (interval, should_pull) = poll_delay_ms(now, START, false, 0);
        assert_eq!(interval, COLD_POLL_MS);
        assert!(should_pull);
    }

    #[test]
    fn offline_after_cold_window_polls_slowly() {
        let now = START + COLD_WINDOW_MS + 1;
        let (interval, should_pull) = poll_delay_ms(now, START, false, 0);
        assert_eq!(interval, OFFLINE_POLL_MS);
        assert!(should_pull);
    }
}
