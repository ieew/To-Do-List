//! 设置用例：保存本地设置（外观、提醒、同步间隔、推送开关等）。
//!
//! 设置只落本地库，不进 op_log；保存后由调用方触发提醒调度与 dsh 通道重算。

use crate::core_domain::Settings;
use crate::storage;
use anyhow::Result as AnyResult;
use rusqlite::Connection;

pub fn save_settings(conn: &Connection, settings: &Settings) -> AnyResult<()> {
    storage::save_settings(conn, settings)
}
