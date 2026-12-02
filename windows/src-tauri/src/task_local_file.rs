//! 本地附件只能交给 Windows 的默认关联程序，不能交给命令解释器。

#[cfg(feature = "desktop")]
#[tauri::command]
#[specta::specta]
pub async fn open_task_local_file(path: String) -> Result<(), String> {
    #[cfg(windows)]
    {
        tauri::async_runtime::spawn_blocking(move || native::open(&path))
            .await
            .map_err(|_| "打开本地文件失败：后台任务异常。".to_string())?
    }
    #[cfg(not(windows))]
    {
        let _ = path;
        Err("仅支持在 Windows 上打开本地任务文件。".into())
    }
}

#[cfg(any(all(windows, feature = "desktop"), test))]
fn checked_path(path: &str) -> Result<String, String> {
    let path = path.replace('/', "\\");
    let bytes = path.as_bytes();
    if !matches!(bytes, [drive, b':', b'\\', ..] if drive.is_ascii_alphabetic()) {
        return Err("仅支持带有本地盘符的绝对文件路径。".into());
    }
    for part in path[3..].split('\\') {
        if part.is_empty()
            || part.ends_with(['.', ' '])
            || part.chars().any(|c| c.is_control() || ":<>\"|?*".contains(c))
        {
            return Err("文件路径包含无效或不安全的名称。".into());
        }
        // DOS 设备名即使带扩展名也不是普通文件；Windows 也识别上标 1、2、3。
        let stem = part.split('.').next().unwrap_or_default().trim_end_matches(' ');
        let stem = stem.to_ascii_uppercase();
        if matches!(stem.as_str(), "CON" | "PRN" | "AUX" | "NUL" | "CONIN$" | "CONOUT$")
            || ["COM", "LPT"].iter().any(|prefix| {
                stem.strip_prefix(*prefix).is_some_and(|n| {
                    matches!(n, "0" | "1" | "2" | "3" | "4" | "5" | "6" | "7" | "8" | "9" | "¹" | "²" | "³")
                })
            })
        {
            return Err("不能打开 Windows 设备路径。".into());
        }
    }
    let extension = path[3..]
        .rsplit('\\')
        .next()
        .and_then(|name| name.rsplit_once('.'))
        .filter(|(stem, _)| !stem.is_empty())
        .map(|(_, ext)| ext.to_ascii_lowercase());
    if !matches!(extension.as_deref(), Some(
        "pdf" | "txt" | "md" | "csv" | "docx" | "xlsx" | "pptx" | "odt" | "ods"
        | "odp" | "png" | "jpg" | "jpeg" | "gif" | "bmp" | "webp" | "tif" | "tiff" | "ico"
    )) {
        return Err("只允许打开白名单中的文档、纯文本和图片文件。".into());
    }
    Ok(path)
}

#[cfg(all(windows, feature = "desktop"))]
mod native {
    use std::ffi::c_void;
    use std::fs::{File, OpenOptions};
    use std::os::windows::fs::{MetadataExt, OpenOptionsExt};
    use std::os::windows::io::AsRawHandle;
    use std::path::PathBuf;
    use std::ptr::null;
    use windows::Win32::System::Com::{CoInitializeEx, CoUninitialize, COINIT_APARTMENTTHREADED};

    // 使用窄范围的 Win32 FFI；不启动 cmd.exe、PowerShell 或 Explorer 命令行。
    #[link(name = "kernel32")]
    extern "system" {
        fn GetDriveTypeW(root_path: *const u16) -> u32;
        fn GetFinalPathNameByHandleW(handle: *mut c_void, path: *mut u16, size: u32, flags: u32) -> u32;
        fn GetFileInformationByHandle(handle: *mut c_void, info: *mut FileInformation) -> i32;
    }
    #[link(name = "shell32")]
    extern "system" {
        fn ShellExecuteW(window: *mut c_void, operation: *const u16, file: *const u16,
            parameters: *const u16, directory: *const u16, show: i32) -> isize;
    }

    // BY_HANDLE_FILE_INFORMATION，FILETIME 由两个相邻 DWORD 组成。
    #[repr(C)]
    #[derive(Default)]
    struct FileInformation {
        attributes: u32,
        times: [u32; 6],
        volume_serial: u32,
        size_high: u32,
        size_low: u32,
        number_of_links: u32,
        index_high: u32,
        index_low: u32,
    }

    const FILE_SHARE_READ: u32 = 0x1;
    const FILE_SHARE_WRITE: u32 = 0x2;
    const FILE_ATTRIBUTE_REPARSE_POINT: u32 = 0x400;
    const FILE_FLAG_OPEN_REPARSE_POINT: u32 = 0x0020_0000;
    const FILE_FLAG_BACKUP_SEMANTICS: u32 = 0x0200_0000;
    const DRIVE_REMOVABLE: u32 = 2;
    const DRIVE_FIXED: u32 = 3;
    const SW_SHOWNORMAL: i32 = 1;

    fn wide(s: &str) -> Vec<u16> {
        s.encode_utf16().chain(std::iter::once(0)).collect()
    }

    fn check_local_drive(root: &str) -> Result<(), String> {
        let root = wide(root);
        // SAFETY: root 是存活的 NUL 结尾 UTF-16 字符串。
        if !matches!(unsafe { GetDriveTypeW(root.as_ptr()) }, DRIVE_REMOVABLE | DRIVE_FIXED) {
            return Err("文件必须位于本地固定磁盘或可移动磁盘，不能位于网络盘。".into());
        }
        Ok(())
    }

    fn canonical_file(file: &File) -> Result<String, String> {
        let mut info = FileInformation::default();
        // SAFETY: 句柄在调用期间有效，info 与 Windows 输出结构布局一致。
        if unsafe { GetFileInformationByHandle(file.as_raw_handle(), &mut info) } == 0 {
            return Err("无法确认文件是否为普通文件。".into());
        }
        if info.number_of_links != 1 {
            return Err("不能打开硬链接或无法确认链接数的文件。".into());
        }
        // NT 路径上限约为 32K UTF-16 单元；flags=0 取得规范化后的 DOS 盘符路径。
        let mut buffer = vec![0u16; 32768];
        // SAFETY: file 有效，buffer 可写，传入的长度是 UTF-16 单元数。
        let len = unsafe {
            GetFinalPathNameByHandleW(file.as_raw_handle(), buffer.as_mut_ptr(), buffer.len() as u32, 0)
        } as usize;
        if len == 0 || len >= buffer.len() {
            return Err("无法确认文件的实际路径。".into());
        }
        let actual = String::from_utf16(&buffer[..len]).map_err(|_| "文件实际路径编码无效。")?;
        let actual = actual.strip_prefix(r"\\?\").ok_or("文件实际路径不是本地盘符路径。")?;
        // 校验真实名称，不能借 8.3 短文件名绕过扩展名白名单。
        let actual = super::checked_path(actual)?;
        check_local_drive(&actual[..3])?;
        Ok(actual)
    }

    pub(super) fn open(path: &str) -> Result<(), String> {
        let path = super::checked_path(path)?;
        check_local_drive(&path[..3])?;

        // 每级路径都不跟随重解析点；不共享删除，并持有句柄直到打开完成，
        // 避免已验证的父目录或文件被改名或替换后再交给 Windows。
        let mut current = PathBuf::from(&path[..3]);
        let mut handles = Vec::new();
        let mut parts = path[3..].split('\\').peekable();
        while let Some(part) = parts.next() {
            current.push(part);
            let handle = OpenOptions::new()
                .read(true)
                .share_mode(FILE_SHARE_READ | FILE_SHARE_WRITE)
                .custom_flags(FILE_FLAG_OPEN_REPARSE_POINT | FILE_FLAG_BACKUP_SEMANTICS)
                .open(&current)
                .map_err(|err| format!("无法访问文件或其所在目录：{err}"))?;
            let metadata = handle.metadata().map_err(|err| format!("读取文件属性失败：{err}"))?;
            if metadata.file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT != 0 {
                return Err("不能打开符号链接、重解析点或位于其中的文件。".into());
            }
            if (parts.peek().is_some() && !metadata.is_dir())
                || (parts.peek().is_none() && !metadata.is_file())
            {
                return Err("只能打开存在的普通文件，不能打开目录。".into());
            }
            handles.push(handle);
        }
        let actual = canonical_file(handles.last().ok_or("文件路径为空。")?)?;
        let file = wide(&actual);
        let verb = wide("open");
        // SAFETY: 在同一个后台线程初始化/释放 COM，供默认关联程序的 Shell 扩展使用。
        let status = unsafe {
            CoInitializeEx(None, COINIT_APARTMENTTHREADED)
                .ok()
                .map_err(|err| format!("初始化 Windows 文件关联服务失败：{err}"))?;
            // 只传 NUL 结尾的文件名和固定 verb，不传命令行参数。
            let status = ShellExecuteW(
                std::ptr::null_mut(), verb.as_ptr(), file.as_ptr(), null(), null(), SW_SHOWNORMAL,
            );
            CoUninitialize();
            status
        };
        if status > 32 {
            Ok(())
        } else {
            Err(match status {
                2 | 3 => "文件或目录不存在。".into(),
                5 => "Windows 拒绝访问此文件。".into(),
                27 | 31 => "Windows 没有为此文件设置可用的默认应用。".into(),
                _ => format!("Windows 无法打开文件（错误码 {status}）。"),
            })
        }
    }
}

#[cfg(test)]
mod tests {
    use super::checked_path;

    #[test]
    fn allows_local_document_and_image_names() {
        assert_eq!(checked_path("d:/任务目录/我的 照片.JPG").unwrap(), r"d:\任务目录\我的 照片.JPG");
        assert!(checked_path(r"C:\报告.docx").is_ok());
    }

    #[test]
    fn rejects_ambiguous_and_disallowed_paths() {
        for path in [
            r"C:报告.pdf", r"\报告.pdf", r"\\host\share\报告.pdf", r"\\?\C:\报告.pdf",
            r"\\.\C:\报告.pdf", r"C:\报告.pdf:alt.txt", r"C:\A\..\报告.pdf",
            r"C:\A.\报告.pdf", r"C:\A \\报告.pdf", r"C:\NUL.pdf", r"C:\LPT².pdf",
            r"C:\CON .pdf", r"C:\报告.pdf.exe", r"C:\报告.ps1", r"C:\报告.lnk",
            r"C:\报告.url", r"C:\报告.docm", r"C:\报告.html", r"C:\报告.pdf ",
            "C:\\NUL\0.pdf",
        ] {
            assert!(checked_path(path).is_err(), "unexpectedly accepted {path:?}");
        }
    }
}
