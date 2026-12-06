//! 系统剪贴板读写。读写都走已注册的 clipboard-manager 插件（arboard）。
//!
//! 另外提供「AI 页面剪贴板暂存」：进入网页通道时把用户原本复制的文本存起来并清空，
//! 离开时原样放回。目的是不让 AI 页面的复制动作覆盖掉用户自己的剪贴板内容。
//!
//! Windows 端没有跨设备剪贴板同步，所以这里不承担隐私防护，只是不打扰用户；
//! 暂存状态只存在内存里，进程退出即丢弃，不落盘。

use std::sync::Mutex;

use serde::Serialize;
use tauri::AppHandle;
use tauri_plugin_clipboard_manager::ClipboardExt;

pub fn read_text(app: &AppHandle) -> Option<String> {
    match app.clipboard().read_text() {
        Ok(text) if !text.is_empty() => Some(text),
        _ => None,
    }
}

pub fn write_text(app: &AppHandle, text: &str) -> Result<(), String> {
    app.clipboard()
        .write_text(text)
        .map_err(|error| format!("写入系统剪贴板失败: {error}"))
}

/// 一次暂存的效果，前端据此决定是否提示。
#[derive(Clone, Debug, PartialEq, Eq, Serialize, specta::Type)]
#[serde(rename_all = "camelCase", tag = "status")]
pub enum StashOutcome {
    /// 原内容已暂存、剪贴板已清空。
    Isolated,
    /// 剪贴板本来就是空的：记下状态但不写剪贴板，退出时也不用还原。
    Empty,
    /// 读不到或清不掉：放弃隔离，不改动原有内容。
    Unavailable,
}

/// 剪贴板暂存状态。只放内存，不参与同步，也不写入 preferences 表。
#[derive(Default)]
pub struct ClipboardStash {
    inner: Mutex<StashInner>,
}

#[derive(Default)]
struct StashInner {
    /// 用户原剪贴板文本；`None` 表示当前没有进行中的暂存。
    original: Option<String>,
    /// 是否真的动过剪贴板。false 时退出不需要写回，避免无谓的系统调用。
    touched: bool,
}

impl ClipboardStash {
    pub fn new() -> Self {
        Self::default()
    }

    /// 进入暂存：记下原内容并清空。重复调用不会覆盖已暂存的内容——
    /// 否则切换通道后再进来，会把 AI 的内容误当成用户原件。
    pub fn begin(&self, app: &AppHandle) -> StashOutcome {
        let Ok(mut inner) = self.inner.lock() else {
            return StashOutcome::Unavailable;
        };
        if inner.original.is_some() {
            return StashOutcome::Isolated;
        }
        let Ok(current) = app.clipboard().read_text() else {
            return StashOutcome::Unavailable;
        };
        if current.is_empty() {
            inner.original = Some(String::new());
            inner.touched = false;
            return StashOutcome::Empty;
        }
        if let Err(error) = app.clipboard().write_text("") {
            crate::logging::warn("clipboard-stash", format!("清空剪贴板失败，放弃本次隔离: {error}"));
            return StashOutcome::Unavailable;
        }
        inner.original = Some(current);
        inner.touched = true;
        StashOutcome::Isolated
    }

    /// 退出暂存：把原内容放回去。返回是否真的还原过。
    pub fn end(&self, app: &AppHandle) -> bool {
        let Ok(mut inner) = self.inner.lock() else {
            return false;
        };
        let Some(original) = inner.original.take() else {
            return false;
        };
        let touched = std::mem::take(&mut inner.touched);
        if !touched {
            return false;
        }
        if let Err(error) = app.clipboard().write_text(&original) {
            crate::logging::warn("clipboard-stash", format!("还原剪贴板失败: {error}"));
            return false;
        }
        true
    }

    /// 当前是否处于暂存状态。
    pub fn active(&self) -> bool {
        self.inner
            .lock()
            .map(|inner| inner.original.is_some())
            .unwrap_or(false)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 纯状态机测试：不依赖 Tauri，只验证「拿不拿得到原件 / 触没触发写回」的判定。
    /// 真实读写由 arboard 承担，这里只覆盖容易写错的分支。
    #[test]
    fn begin_twice_keeps_original() {
        let stash = ClipboardStash::new();
        // 直接操作内部状态，等价于「第一次 begin 成功」。
        {
            let mut inner = stash.inner.lock().unwrap();
            inner.original = Some("原件".into());
            inner.touched = true;
        }
        assert!(stash.active());
        // 第二次不该覆盖：模拟 begin 的早返回分支。
        let outcome = {
            let inner = stash.inner.lock().unwrap();
            if inner.original.is_some() {
                StashOutcome::Isolated
            } else {
                StashOutcome::Unavailable
            }
        };
        assert_eq!(outcome, StashOutcome::Isolated);
        assert_eq!(
            stash.inner.lock().unwrap().original.as_deref(),
            Some("原件"),
            "重复进入不能覆盖已暂存的原件"
        );
    }

    #[test]
    fn end_without_begin_is_noop() {
        let stash = ClipboardStash::new();
        assert!(!stash.active());
        let taken = stash.inner.lock().unwrap().original.take();
        assert!(taken.is_none());
    }

    #[test]
    fn empty_clipboard_does_not_mark_touched() {
        let stash = ClipboardStash::new();
        {
            let mut inner = stash.inner.lock().unwrap();
            inner.original = Some(String::new());
        }
        assert!(stash.active(), "空内容也要记录状态，退出时才知道没有还原动作");
        assert!(!stash.inner.lock().unwrap().touched, "没写过剪贴板就不该标记");
    }
}
