//! 与前端框架无关的业务服务层。
//!
//! 这里只依赖 SQLite（rusqlite）、`core_domain` 与 `storage`，不依赖 Tauri，
//! 因此 Tauri 命令层与 GPUI 桌面端可以共用同一套写入与读取逻辑。
//! 事件广播（`projection-updated` 等）由调用方负责。

pub mod common;
pub mod history;
pub mod lists;
pub mod reminders;
pub mod settings;
pub mod tags;
pub mod tasks;
pub mod workspaces;

pub use tasks::CreateTaskInput;
