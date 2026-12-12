//! 提醒子系统：本地调度逻辑 + 桌面计时循环 + 系统通知。

pub mod activation;
pub mod scheduler;

#[cfg(feature = "desktop")]
pub(crate) mod notifier;
#[cfg(feature = "desktop")]
mod runner;

#[cfg(feature = "desktop")]
pub use runner::{start, wake};
#[cfg(feature = "desktop")]
pub(crate) use runner::reminder_still_visible;
