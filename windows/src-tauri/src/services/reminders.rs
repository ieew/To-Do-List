//! 提醒用例：稍后提醒等写本地提醒状态的操作（调度与弹窗留在 reminder 模块）。

use crate::storage;
use anyhow::{anyhow, Result as AnyResult};
use rusqlite::Connection;

/// 稍后提醒：清掉「已触发」标记，让同一条 remind_at 在目标时刻再次触发。
pub fn snooze(conn: &Connection, task_id: &str, minutes: i64) -> AnyResult<()> {
    if !(1..=24 * 60).contains(&minutes) {
        return Err(anyhow!("稍后提醒需在 1 分钟到 24 小时之间"));
    }
    let until = storage::now_ms() + minutes * 60_000;
    storage::set_reminder_snooze(conn, task_id, until)
}
