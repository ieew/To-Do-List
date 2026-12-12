//! 重演计划的设备执行：本机 Ed25519 设备身份、持有证明缓存与计划管理命令。
//!
//! 计划状态、额度、执行方与轮次都来自服务端 HTTP 接口（`/v1/recurrence/*`），
//! 不是 op 投影——执行权与额度只能由服务端裁决，客户端不缓存权威状态。
//!
//! `device_key`、`api` 与 `flow` 都不依赖 tauri，可在 `--no-default-features` 下
//! 直接编译与测试；只有 `commands`（Tauri 命令注册）需要 desktop feature。

pub mod api;
pub mod candidates;
pub mod device_key;
pub mod flow;
pub mod scheduler;
#[cfg(feature = "desktop")]
pub mod commands;

use std::collections::HashSet;
use std::sync::Mutex;

/// 持有证明的提前失效余量：避免请求在途中刚好过期被服务端拒绝。
pub const PROOF_SKEW_MS: i64 = 30_000;

/// 内存中的设备持有证明。只在进程内缓存，不落盘、不进同步数据。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct CachedProof {
    pub device_id: String,
    pub token: String,
    pub expires_at_ms: i64,
}

#[derive(Default)]
pub struct RecurrenceState {
    proof: Mutex<Option<CachedProof>>,
    /// 调度器运行状态：是否运行、上次检查与上次提交结果（界面直接读）。
    scheduler: Mutex<scheduler::SchedulerStatus>,
    /// 正在提交的计划标识：同一计划不允许并发提交（进程内集合，重启不保留）。
    inflight: Mutex<HashSet<String>>,
}

impl RecurrenceState {
    pub fn new() -> Self {
        Self::default()
    }

    /* ---------------- 本机调度 ---------------- */

    pub fn mark_scheduler_running(&self, running: bool) {
        if let Ok(mut status) = self.scheduler.lock() {
            status.running = running;
        }
    }

    /// 调度状态快照；锁不可用时返回默认值，界面显示「未运行」而不是崩掉。
    pub fn scheduler_status(&self) -> scheduler::SchedulerStatus {
        match self.scheduler.lock() {
            Ok(status) => status.clone(),
            Err(_) => scheduler::SchedulerStatus::default(),
        }
    }

    pub fn set_next_check(&self, next_check_ms: i64) {
        if let Ok(mut status) = self.scheduler.lock() {
            status.next_check_ms = Some(next_check_ms);
        }
    }

    /// 记录一轮调度结果，返回累计的连续失败次数（供退避使用）。
    pub fn record_pass(&self, report: &scheduler::PassReport, checked_at_ms: i64) -> u32 {
        let Ok(mut status) = self.scheduler.lock() else {
            return 0;
        };
        status.last_check_ms = Some(checked_at_ms);
        status.last_result_code = Some(report.code.clone());
        status.last_result_message = Some(report.message.clone());
        status.pending_due = report.pending_due;
        status.consecutive_failures = if report.retryable {
            status.consecutive_failures.saturating_add(1)
        } else {
            0
        };
        if report.last_plan_id.is_some() {
            status.last_plan_id = report.last_plan_id.clone();
        }
        if report.last_trigger_key.is_some() {
            status.last_trigger_key = report.last_trigger_key.clone();
        }
        if report.last_submit_ms.is_some() {
            status.last_submit_ms = report.last_submit_ms;
        }
        if report.note.is_some() {
            status.last_note = report.note.clone();
        }
        status.consecutive_failures
    }

    /// 取计划提交租约：同一计划在进程内只允许一个提交者。
    ///
    /// 返回 `None` 表示已有提交在进行中（自动调度或手动提交），调用方本轮跳过。
    pub fn lease_plan(&self, plan_id: &str) -> Option<PlanLease<'_>> {
        {
            let mut guard = self.inflight.lock().ok()?;
            if !guard.insert(plan_id.to_string()) {
                return None;
            }
        }
        Some(PlanLease {
            state: self,
            plan_id: plan_id.to_string(),
        })
    }

    /// 取仍然有效的证明；设备标识不匹配（换账号/换设备）时视为没有缓存。
    pub fn cached_proof(&self, device_id: &str, now_ms: i64) -> Option<String> {
        self.cached_proof_expiry(device_id, now_ms)?;
        let guard = self.proof.lock().ok()?;
        let cached = guard.as_ref()?;
        Some(cached.token.clone())
    }

    /// 证明的绝对过期时刻（毫秒）。界面用它显示「证明有效到几点」。
    pub fn cached_proof_expiry(&self, device_id: &str, now_ms: i64) -> Option<i64> {
        let guard = self.proof.lock().ok()?;
        let cached = guard.as_ref()?;
        if cached.device_id != device_id {
            return None;
        }
        if cached.expires_at_ms - PROOF_SKEW_MS <= now_ms {
            return None;
        }
        Some(cached.expires_at_ms)
    }

    pub fn store_proof(&self, device_id: &str, token: &str, expires_at_ms: i64) {
        if let Ok(mut guard) = self.proof.lock() {
            *guard = Some(CachedProof {
                device_id: device_id.to_string(),
                token: token.to_string(),
                expires_at_ms,
            });
        }
    }

    /// 退出登录 / 切换账号：旧账号的持有证明必须作废。
    pub fn clear(&self) {
        if let Ok(mut guard) = self.proof.lock() {
            *guard = None;
        }
    }
}

/// 计划提交租约：析构时自动释放进程内占位，避免提交中途返回把计划永久锁住。
pub struct PlanLease<'a> {
    state: &'a RecurrenceState,
    plan_id: String,
}

impl Drop for PlanLease<'_> {
    fn drop(&mut self) {
        if let Ok(mut guard) = self.state.inflight.lock() {
            guard.remove(&self.plan_id);
        }
    }
}

/// 计划状态的中文标签。未知状态原样返回，避免服务端新增状态时界面出现空白。
pub fn status_label(status: &str) -> &str {
    match status {
        "active" => "进行中",
        "pause_requested" => "暂停等待确认",
        "paused" => "已暂停",
        "exhausted" => "额度已用完",
        "blocked" => "已阻塞",
        "transferring" => "执行方交接中",
        other => other,
    }
}

/// 手动请求状态的中文标签。`pending` 是真正的等待态，非执行方设备看到的都是它。
pub fn request_status_label(status: &str) -> &str {
    match status {
        "pending" => "等待执行设备处理",
        "cancelled" => "已取消",
        "handled" => "执行设备已处理",
        other => other,
    }
}

/// 手动运行提交结果的一句话：`queued=true` 表示只排了队，任务还没生成。
pub fn manual_run_hint(queued: bool) -> &'static str {
    if queued {
        "已排队，等待执行设备处理"
    } else {
        "已请求执行一轮"
    }
}

/// 服务端错误码的中文说明。前端用它把 `plan_exhausted` 之类的码翻成人话。
/// 未知码返回 None，由调用方回落到服务端自带的 message。
pub fn error_hint(code: &str) -> Option<&'static str> {
    let hint = match code {
        "plan_exhausted" => "计划额度已用完，追加次数或延长截止时间后再运行",
        "plan_paused" => "计划已暂停，恢复后才能生成",
        "plan_pause_pending" => "暂停等待执行方确认，尚未生效",
        "plan_blocked" => "挂载的分支已关闭或已被删除，计划暂时无法生成",
        "plan_executor_unavailable" => "当前执行方不可用（执行方为设备时服务端不会生成）",
        "plan_not_runnable" => "触发点与服务端不一致，请刷新计划后再提交",
        "plan_expired" => "计划已过截止时间",
        "plan_not_found" => "计划不存在或已被删除",
        "plan_source_missing" => "计划引用的模板或任务已不存在",
        "plan_invalid_request" | "invalid_request" => "请求参数不合法",
        "transfer_in_progress" => "已有执行方交接在进行中，请先确认或放弃",
        "transfer_not_pending" => "当前没有等待确认的交接",
        "device_key_missing" => "本机尚未登记设备公钥，请先登记",
        "invalid_public_key" => "设备公钥格式不正确",
        "invalid_signature" => "设备签名校验失败，请重新登记密钥",
        "challenge_expired" => "挑战已过期，请重试",
        "challenge_used" => "挑战已被使用，请重试",
        "challenge_not_found" => "挑战不存在，请重试",
        "device_not_found" => "设备未在当前账号下注册",
        "revision_conflict" => "计划已被其他设备修改，请刷新后重试",
        "invalid_cron" => "Cron 表达式不合法",
        "forbidden" => "当前账号没有该操作的权限",
        _ => return None,
    };
    Some(hint)
}

/// 执行方展示文案：`server` → 服务器；`device` 带设备标识。
pub fn executor_label(
    kind: &str,
    executor_id: Option<&str>,
    local_device_id: Option<&str>,
) -> String {
    match kind {
        "server" => "服务器".to_string(),
        "device" => {
            let id = executor_id.unwrap_or("未知设备");
            if local_device_id == Some(id) {
                format!("本机（{id}）")
            } else {
                format!("设备 {id}")
            }
        }
        other => other.to_string(),
    }
}

/// 额度展示：`count_limit < 0` 表示不限额。
pub fn quota_label(count_used: i64, count_limit: i64) -> String {
    if count_limit < 0 {
        format!("{count_used} / 不限")
    } else {
        format!("{count_used} / {count_limit}")
    }
}

/// 剩余额度（不限额返回 None）。
pub fn remaining_quota(count_used: i64, count_limit: i64) -> Option<i64> {
    if count_limit < 0 {
        None
    } else {
        Some((count_limit - count_used).max(0))
    }
}

/// 触发方式展示。
pub fn trigger_label(trigger: &str, cron: Option<&str>, timezone: Option<&str>) -> String {
    match trigger {
        "cron" => match (cron, timezone) {
            (Some(cron), Some(tz)) => format!("Cron {cron}（{tz}）"),
            (Some(cron), None) => format!("Cron {cron}"),
            _ => "Cron（未配置）".to_string(),
        },
        _ => "手动触发".to_string(),
    }
}

/// 设备提交轮次用的幂等键：手动提交按「本机 + 时间戳」生成。
/// 同一键重试返回原轮次，不会重复生成任务。
pub fn manual_trigger_key(device_id: &str, now_ms: i64) -> String {
    format!("device:{device_id}:{now_ms}")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn proof_cache_expires_with_skew() {
        let state = RecurrenceState::new();
        state.store_proof("dev-1", "token-a", 1_000_000);
        // 距过期还有 1 分钟：可用。
        assert_eq!(state.cached_proof("dev-1", 940_000).as_deref(), Some("token-a"));
        // 落在 30 秒余量内：视为过期，必须重新 prove。
        assert_eq!(state.cached_proof("dev-1", 980_000), None);
        // 别的设备不能用这条证明。
        assert_eq!(state.cached_proof("dev-2", 0), None);
        // 过期后彻底失效。
        assert_eq!(state.cached_proof("dev-1", 1_000_001), None);
    }

    #[test]
    fn clearing_proof_drops_old_account() {
        let state = RecurrenceState::new();
        state.store_proof("dev-1", "token-a", 10_000_000);
        assert!(state.cached_proof("dev-1", 0).is_some());
        state.clear();
        assert!(state.cached_proof("dev-1", 0).is_none());
    }

    #[test]
    fn status_labels_cover_protocol_states() {
        assert_eq!(status_label("active"), "进行中");
        assert_eq!(status_label("pause_requested"), "暂停等待确认");
        assert_eq!(status_label("exhausted"), "额度已用完");
        assert_eq!(status_label("transferring"), "执行方交接中");
        // 未知状态不能显示成空白。
        assert_eq!(status_label("future_state"), "future_state");
    }

    #[test]
    fn error_hints_are_chinese_and_cover_key_codes() {
        for code in [
            "plan_exhausted",
            "plan_paused",
            "plan_executor_unavailable",
            "transfer_in_progress",
            "transfer_not_pending",
            "device_key_missing",
            "invalid_signature",
        ] {
            let hint = error_hint(code).unwrap_or_else(|| panic!("{code} 应有中文说明"));
            assert!(hint.chars().any(|ch| ch as u32 > 0x2e80), "{code} 应是中文");
        }
        assert_eq!(error_hint("unknown_code_xyz"), None);
    }

    #[test]
    fn executor_and_quota_labels() {
        assert_eq!(executor_label("server", None, None), "服务器");
        assert_eq!(
            executor_label("device", Some("win-1"), Some("win-1")),
            "本机（win-1）"
        );
        assert_eq!(
            executor_label("device", Some("win-2"), Some("win-1")),
            "设备 win-2"
        );
        assert_eq!(quota_label(3, 5), "3 / 5");
        assert_eq!(quota_label(3, -1), "3 / 不限");
        assert_eq!(remaining_quota(3, 5), Some(2));
        assert_eq!(remaining_quota(9, 5), Some(0));
        assert_eq!(remaining_quota(9, -1), None);
    }

    #[test]
    fn trigger_labels_show_cron_with_timezone() {
        assert_eq!(trigger_label("manual", None, None), "手动触发");
        assert_eq!(
            trigger_label("cron", Some("0 9 * * 1"), Some("Asia/Shanghai")),
            "Cron 0 9 * * 1（Asia/Shanghai）"
        );
        assert_eq!(trigger_label("cron", None, None), "Cron（未配置）");
    }

    #[test]
    fn manual_trigger_key_is_stable_per_call() {
        assert_eq!(manual_trigger_key("win-1", 42), "device:win-1:42");
        assert_ne!(manual_trigger_key("win-1", 42), manual_trigger_key("win-1", 43));
    }
    #[test]
    fn request_labels_cover_queue_states() {
        assert_eq!(request_status_label("pending"), "等待执行设备处理");
        assert_eq!(request_status_label("cancelled"), "已取消");
        assert_eq!(request_status_label("handled"), "执行设备已处理");
        // 未知状态原样返回，不显示空白。
        assert_eq!(request_status_label("future"), "future");
        assert_eq!(manual_run_hint(true), "已排队，等待执行设备处理");
        assert_eq!(manual_run_hint(false), "已请求执行一轮");
    }
}
