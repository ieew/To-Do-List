//! 内核 → UI 的事件总线。
//!
//! Tauri 命令层与 GPUI 前端都只订阅总线，彼此不依赖；
//! 同步 / 提醒 / dsh 引擎只负责 `emit`，不再持有 `AppHandle`。

use crate::core_domain::Settings;
use crate::dsh::DshStatusDto;
use crate::sync::{SyncNoticeDto, SyncStateDto};
use std::sync::{Arc, Mutex, OnceLock};

/// 需要推送给界面的事件。
#[derive(Clone, Debug)]
pub enum KernelEvent {
    /// 某个工作区的投影发生变化；`None` 表示当前工作区。
    ProjectionUpdated { workspace_id: Option<String> },
    /// 工作区列表变化（新建 / 改名 / 删除）。
    WorkspacesChanged,
    /// 设置保存成功。
    SettingsUpdated(Settings),
    /// 同步状态变化。
    SyncStatus(SyncStateDto),
    /// 一次性同步提示（时钟偏差、权限、鉴权等）。
    SyncNotice(SyncNoticeDto),
    /// dsh 通道状态变化。
    DshStatus(DshStatusDto),
    /// 打开某个任务（通知点击、协议激活）。
    OpenTask {
        task_id: Option<String>,
        workspace_id: Option<String>,
    },
    /// 提醒调度需要立即重算。
    ReminderWake,
    /// 托盘菜单命令。
    TrayCommand(String),
}

type Listener = Arc<dyn Fn(&KernelEvent) + Send + Sync>;

fn listeners() -> &'static Mutex<Vec<Listener>> {
    static LISTENERS: OnceLock<Mutex<Vec<Listener>>> = OnceLock::new();
    LISTENERS.get_or_init(|| Mutex::new(Vec::new()))
}

/// 注册监听器，返回下标（便于测试时统计订阅数量）。
pub fn subscribe(listener: Listener) -> usize {
    let mut guard = listeners().lock().unwrap_or_else(|error| error.into_inner());
    guard.push(listener);
    guard.len() - 1
}

/// 广播事件；监听器内不要阻塞（UI 侧自行转成异步刷新）。
pub fn emit(event: KernelEvent) {
    let callbacks = {
        let guard = listeners().lock().unwrap_or_else(|error| error.into_inner());
        guard.clone()
    };
    for callback in callbacks {
        callback(&event);
    }
}
