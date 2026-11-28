//! 通知的「进程退出后仍能唤起应用」路径：URI 协议激活（protocol activation）。
//!
//! 进程存活时点击通知走 WinRT 的 `on_activated`（见 `notifier.rs`）；进程退出后点击，
//! Windows 会按通知里的 `launch` 参数启动已注册的 URI 协议，新进程（或经单实例插件
//! 转发到已运行进程）由 `lib.rs` 解析 argv，再派发 `open-task`。
//!
//! 纯解析部分不依赖 Windows API，可以在 `cargo test --lib --no-default-features` 下测试。

use std::collections::HashMap;

/// URI 协议名。与 `notifier.rs` 生成的 `launch` 前缀必须一致。
pub const PROTOCOL: &str = "todo-ieew";

/// 一次激活携带的定位信息；两个字段都可缺失（缺 task 时只把应用拉到前台）。
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Activation {
    pub task_id: Option<String>,
    pub workspace_id: Option<String>,
}

/// 从命令行参数里找协议 URL。协议激活把 URL 作为单个 argv 传入。
pub fn activation_from_args<I, S>(args: I) -> Option<Activation>
where
    I: IntoIterator<Item = S>,
    S: AsRef<str>,
{
    args.into_iter()
        .map(|argument| argument.as_ref().to_string())
        .find(|argument| argument.starts_with(&format!("{PROTOCOL}://")))
        .and_then(|url| parse_activation_url(&url))
}

/// 解析 `todo-ieew://open?taskId=t1&workspaceId=ws-1`。
///
/// 只认识 `open` 路径；未知参数忽略，空值视为缺失。
pub fn parse_activation_url(url: &str) -> Option<Activation> {
    let rest = url.strip_prefix(&format!("{PROTOCOL}://"))?;
    let (path, query) = rest.split_once('?').unwrap_or((rest, ""));
    // Windows 经 ShellExecute 启动协议时会把 `todo-ieew://open?...` 规范成
    // `todo-ieew://open/?...`，因此末尾斜杠要容忍。
    if path.trim_end_matches('/') != "open" {
        return None;
    }
    let params: HashMap<String, String> = query
        .split('&')
        .filter(|pair| !pair.is_empty())
        .filter_map(|pair| pair.split_once('='))
        .map(|(key, value)| (key.to_string(), percent_decode(value)))
        .collect();
    let pick = |key: &str| {
        params
            .get(key)
            .filter(|value| !value.is_empty())
            .cloned()
    };
    Some(Activation {
        task_id: pick("taskId"),
        workspace_id: pick("workspaceId"),
    })
}

/// 生成通知里的 `launch` 地址。只保留 RFC 3986 unreserved 字符，其余按 UTF-8 字节转义。
pub fn launch_url(task_id: Option<&str>, workspace_id: Option<&str>) -> String {
    let mut url = format!("{PROTOCOL}://open");
    let mut params: Vec<String> = Vec::new();
    if let Some(task) = task_id.filter(|value| !value.is_empty()) {
        params.push(format!("taskId={}", percent_encode(task)));
    }
    if let Some(workspace) = workspace_id.filter(|value| !value.is_empty()) {
        params.push(format!("workspaceId={}", percent_encode(workspace)));
    }
    if !params.is_empty() {
        url.push('?');
        url.push_str(&params.join("&"));
    }
    url
}

pub fn percent_encode(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for byte in input.as_bytes() {
        match byte {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(*byte as char);
            }
            other => out.push_str(&format!("%{other:02X}")),
        }
    }
    out
}

pub fn percent_decode(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out: Vec<u8> = Vec::with_capacity(bytes.len());
    let mut index = 0;
    while index < bytes.len() {
        match bytes[index] {
            b'%' if index + 2 < bytes.len() => {
                let high = (bytes[index + 1] as char).to_digit(16);
                let low = (bytes[index + 2] as char).to_digit(16);
                match (high, low) {
                    (Some(high), Some(low)) => {
                        out.push((high * 16 + low) as u8);
                        index += 3;
                        continue;
                    }
                    _ => out.push(b'%'),
                }
            }
            b'+' => out.push(b' '),
            other => out.push(other),
        }
        index += 1;
    }
    String::from_utf8_lossy(&out).to_string()
}

/// 登记 `HKCU\Software\Classes\todo-ieew`，让 Toast 的 protocol 激活能启动本程序。
///
/// 与 AUMID 一样只写当前用户，不需要管理员权限；失败不阻塞启动，只记录日志。
#[cfg(windows)]
pub fn ensure_protocol_handler() -> Result<(), String> {
    use winreg::enums::HKEY_CURRENT_USER;

    let exe = std::env::current_exe().map_err(|error| format!("获取 exe 路径失败: {error}"))?;
    let command = format!("\"{}\" \"%1\"", exe.display());
    let hkcu = winreg::RegKey::predef(HKEY_CURRENT_USER);
    let (key, _) = hkcu
        .create_subkey(format!(r"Software\Classes\{PROTOCOL}"))
        .map_err(|error| format!("创建协议注册表项失败: {error}"))?;
    key.set_value("", &"URL:待办清单任务通知")
        .map_err(|error| format!("写入协议显示名失败: {error}"))?;
    key.set_value("URL Protocol", &"")
        .map_err(|error| format!("写入 URL Protocol 标记失败: {error}"))?;
    let (shell, _) = key
        .create_subkey(r"shell\open\command")
        .map_err(|error| format!("创建协议命令注册表项失败: {error}"))?;
    shell
        .set_value("", &command)
        .map_err(|error| format!("写入协议启动命令失败: {error}"))?;
    Ok(())
}

#[cfg(not(windows))]
pub fn ensure_protocol_handler() -> Result<(), String> {
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_open_url_with_both_ids() {
        let activation = parse_activation_url("todo-ieew://open?taskId=t1&workspaceId=ws-1")
            .expect("应解析成功");
        assert_eq!(
            activation,
            Activation {
                task_id: Some("t1".into()),
                workspace_id: Some("ws-1".into()),
            }
        );
    }

    #[test]
    fn parses_windows_normalized_open_path() {
        // Windows 经 ShellExecute 启动协议 URL 时会补成 `todo-ieew://open/?...`。
        let activation =
            parse_activation_url("todo-ieew://open/?taskId=demo-task&workspaceId=ws-t")
                .expect("应解析成功");
        assert_eq!(activation.task_id.as_deref(), Some("demo-task"));
        assert_eq!(activation.workspace_id.as_deref(), Some("ws-t"));
    }

    #[test]
    fn open_without_query_still_activates_app() {
        assert_eq!(
            parse_activation_url("todo-ieew://open"),
            Some(Activation::default())
        );
    }

    #[test]
    fn rejects_unknown_path_and_foreign_protocol() {
        assert_eq!(parse_activation_url("todo-ieew://task/t1"), None);
        assert_eq!(parse_activation_url("https://example.com/open?taskId=t1"), None);
    }

    #[test]
    fn decodes_percent_escaped_ids() {
        let activation =
            parse_activation_url("todo-ieew://open?taskId=%E4%BB%BB%E5%8A%A1-1").expect("应解析成功");
        assert_eq!(activation.task_id.as_deref(), Some("任务-1"));
    }

    #[test]
    fn launch_url_round_trips_non_ascii_ids() {
        let url = launch_url(Some("任务 1"), Some("ws-1"));
        assert!(url.starts_with("todo-ieew://open?taskId="));
        assert_eq!(
            parse_activation_url(&url).expect("应解析成功").task_id.as_deref(),
            Some("任务 1")
        );
    }

    #[test]
    fn activation_from_args_picks_protocol_argument() {
        let args = vec![
            r"C:\apps\TodoWindows.exe".to_string(),
            "--flag".to_string(),
            "todo-ieew://open?taskId=t9".to_string(),
        ];
        let activation = activation_from_args(args).expect("应找到协议参数");
        assert_eq!(activation.task_id.as_deref(), Some("t9"));
        assert!(activation_from_args(vec!["--flag"]).is_none());
    }
}
