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

#[cfg(feature = "desktop")]
#[tauri::command]
#[specta::specta]
pub async fn read_task_clipboard_files() -> Result<Vec<String>, String> {
    #[cfg(windows)]
    {
        tauri::async_runtime::spawn_blocking(native::clipboard_files)
            .await
            .map_err(|_| "读取文件剪贴板失败：后台任务异常。".to_string())?
    }
    #[cfg(not(windows))]
    Ok(Vec::new())
}

#[cfg(feature = "desktop")]
#[tauri::command]
#[specta::specta]
pub async fn get_task_local_file_thumbnail(path: String) -> Result<Option<String>, String> {
    #[cfg(windows)]
    {
        tauri::async_runtime::spawn_blocking(move || native::thumbnail(&path))
            .await
            .map_err(|_| "读取本地文件预览失败：后台任务异常。".to_string())?
    }
    #[cfg(not(windows))]
    {
        let _ = path;
        Ok(None)
    }
}

#[cfg(feature = "desktop")]
#[tauri::command]
#[specta::specta]
pub async fn open_task_image(mime: String, bytes: Vec<u8>) -> Result<(), String> {
    #[cfg(windows)]
    {
        tauri::async_runtime::spawn_blocking(move || native::open_image(&mime, &bytes))
            .await
            .map_err(|_| "打开图片附件失败：后台任务异常。".to_string())?
    }
    #[cfg(not(windows))]
    {
        let _ = (mime, bytes);
        Err("仅支持在 Windows 上打开图片附件。".into())
    }
}

#[cfg(any(all(windows, feature = "desktop"), test))]
fn image_extension(mime: &str, bytes: &[u8]) -> Result<&'static str, String> {
    if bytes.is_empty() || bytes.len() > 10 * 1024 * 1024 {
        return Err("图片不可为空，且不得超过 10 MiB。".into());
    }
    // 只检查固定格式签名，不在主进程解码不受信任的图片。
    let extension = match mime {
        "image/png" if bytes.starts_with(b"\x89PNG\r\n\x1a\n") => "png",
        "image/jpeg" if bytes.starts_with(b"\xff\xd8\xff") => "jpg",
        "image/gif" if bytes.starts_with(b"GIF87a") || bytes.starts_with(b"GIF89a") => "gif",
        "image/webp" if bytes.starts_with(b"RIFF") && bytes.get(8..12) == Some(b"WEBP") => "webp",
        "image/bmp" if bytes.starts_with(b"BM") => "bmp",
        "image/avif" if is_avif(bytes) => "avif",
        _ => return Err("图片格式不受支持，或内容与声明的图片类型不符。".into()),
    };
    Ok(extension)
}

#[cfg(any(all(windows, feature = "desktop"), test))]
fn is_avif(bytes: &[u8]) -> bool {
    let Some(size) = bytes.get(..4).and_then(|b| b.try_into().ok()).map(u32::from_be_bytes) else {
        return false;
    };
    let size = size as usize;
    if size < 16 || size > bytes.len() || bytes.get(4..8) != Some(b"ftyp") {
        return false;
    }
    let is_brand = |brand: &[u8]| brand == b"avif" || brand == b"avis";
    is_brand(&bytes[8..12]) || bytes[16..size].chunks_exact(4).any(is_brand)
}

#[cfg(any(all(windows, feature = "desktop"), test))]
fn checked_path(path: &str, require_openable: bool) -> Result<String, String> {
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
    if !require_openable {
        return Ok(path);
    }
    let extension = path[3..]
        .rsplit('\\')
        .next()
        .and_then(|name| name.rsplit_once('.'))
        .filter(|(stem, _)| !stem.is_empty())
        .map(|(_, ext)| ext.to_ascii_lowercase());
    if !matches!(extension.as_deref(), Some(
        "pdf" | "txt" | "md" | "csv" | "docx" | "xlsx" | "pptx" | "odt" | "ods"
        | "odp" | "png" | "jpg" | "jpeg" | "gif" | "bmp" | "webp" | "tif" | "tiff" | "ico" | "avif"
    )) {
        return Err("只允许打开白名单中的文档、纯文本和图片文件。".into());
    }
    Ok(path)
}

#[cfg(all(windows, feature = "desktop"))]
mod native {
    use std::ffi::c_void;
    use std::fs::{File, OpenOptions};
    use std::io::{Cursor, Write};
    use base64::Engine as _;
    use windows::core::PCWSTR;
    use windows::Win32::Foundation::SIZE;
    use windows::Win32::Graphics::Gdi::{
        CreateCompatibleDC, DeleteDC, DeleteObject, GetDIBits, GetObjectW, BITMAP, BITMAPINFO,
        BI_RGB, DIB_RGB_COLORS, HBITMAP,
    };
    use windows::Win32::UI::Shell::{
        IShellItemImageFactory, SHCreateItemFromParsingName, SIIGBF_ICONONLY, SIIGBF_THUMBNAILONLY,
    };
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
    #[link(name = "user32")]
    extern "system" {
        fn OpenClipboard(window: *mut c_void) -> i32;
        fn CloseClipboard() -> i32;
        fn IsClipboardFormatAvailable(format: u32) -> i32;
        fn GetClipboardData(format: u32) -> *mut c_void;
    }
    #[link(name = "shell32")]
    extern "system" {
        fn DragQueryFileW(drop: *mut c_void, index: u32, file: *mut u16, length: u32) -> u32;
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
        let actual = super::checked_path(actual, true)?;
        check_local_drive(&actual[..3])?;
        Ok(actual)
    }

    fn lock_file(path: &str) -> Result<(String, Vec<File>), String> {
        lock_path(path, false)
    }

    fn lock_path(path: &str, directory: bool) -> Result<(String, Vec<File>), String> {
        if directory && matches!(path.as_bytes(), [drive, b':', b'\\'] if drive.is_ascii_alphabetic()) {
            check_local_drive(path)?;
            return Ok((path.to_string(), Vec::new()));
        }
        let path = super::checked_path(path, !directory)?;
        check_local_drive(&path[..3])?;

        // 每级路径都不跟随重解析点；不共享删除，并持有句柄直到打开完成，
        // 避免已验证的父目录或文件被改名或替换后再交给 Windows。
        let mut current = PathBuf::from(&path[..3]);
        let mut handles = Vec::new();
        let mut parts = path[3..].split('\\').peekable();
        while let Some(part) = parts.next() {
            current.push(part);
            let is_directory = directory || parts.peek().is_some();
            let handle = OpenOptions::new()
                .read(true)
                .share_mode(if is_directory { FILE_SHARE_READ | FILE_SHARE_WRITE } else { FILE_SHARE_READ })
                .custom_flags(FILE_FLAG_OPEN_REPARSE_POINT | FILE_FLAG_BACKUP_SEMANTICS)
                .open(&current)
                .map_err(|err| format!("无法访问文件或其所在目录：{err}"))?;
            let metadata = handle.metadata().map_err(|err| format!("读取文件属性失败：{err}"))?;
            if metadata.file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT != 0 {
                return Err("不能打开符号链接、重解析点或位于其中的文件。".into());
            }
            if (is_directory && !metadata.is_dir()) || (!is_directory && !metadata.is_file())
            {
                return Err("只能打开存在的普通文件，不能打开目录。".into());
            }
            handles.push(handle);
        }
        let actual = if directory {
            path
        } else {
            canonical_file(handles.last().ok_or("文件路径为空。")?)?
        };
        Ok((actual, handles))
    }

    pub(super) fn open(path: &str) -> Result<(), String> {
        let (actual, _handles) = lock_file(path)?;
        shell_open(&actual)
    }

    struct ClipboardGuard;
    impl Drop for ClipboardGuard {
        fn drop(&mut self) {
            // SAFETY: 守卫只在成功打开剪贴板后创建，并在同一线程销毁。
            unsafe { CloseClipboard() };
        }
    }

    pub(super) fn clipboard_files() -> Result<Vec<String>, String> {
        const CF_HDROP: u32 = 15;
        const MAX_FILES: u32 = 256;
        // SAFETY: 读取不要求剪贴板所有者窗口；hdrop 只在剪贴板打开期间借用。
        unsafe {
            if IsClipboardFormatAvailable(CF_HDROP) == 0 {
                return Ok(Vec::new());
            }
            if OpenClipboard(std::ptr::null_mut()) == 0 {
                return Err("暂时无法读取 Windows 剪贴板，请重试。".into());
            }
            let _clipboard = ClipboardGuard;
            if IsClipboardFormatAvailable(CF_HDROP) == 0 {
                return Ok(Vec::new());
            }
            let hdrop = GetClipboardData(CF_HDROP);
            if hdrop.is_null() {
                return Err("无法读取剪贴板中的文件路径。".into());
            }
            let count = DragQueryFileW(hdrop, u32::MAX, std::ptr::null_mut(), 0);
            if count > MAX_FILES {
                return Err(format!("一次最多粘贴 {MAX_FILES} 个本地文件。"));
            }
            let mut paths = Vec::new();
            for index in 0..count {
                let length = DragQueryFileW(hdrop, index, std::ptr::null_mut(), 0);
                if length == 0 || length >= 32768 {
                    continue;
                }
                let mut path = vec![0; length as usize + 1];
                if DragQueryFileW(hdrop, index, path.as_mut_ptr(), length + 1) != length {
                    continue;
                }
                if let Ok(path) = String::from_utf16(&path[..length as usize]) {
                    if let Ok(path) = super::checked_path(&path, false) {
                        paths.push(path);
                    }
                }
            }
            // 不释放 HDROP（由剪贴板拥有），不打开任何文件。
            drop(_clipboard);
            // 排除映射网络盘；只查询磁盘类型，不读取文件内容。
            paths.retain(|path| check_local_drive(&path[..3]).is_ok());
            Ok(paths)
        }
    }

    struct ComGuard;
    impl ComGuard {
        fn init() -> Result<Self, String> {
            // SAFETY: 在调用线程初始化；成功时由本线程上的 Drop 平衡。
            unsafe { CoInitializeEx(None, COINIT_APARTMENTTHREADED) }
                .ok()
                .map_err(|err| format!("初始化 Windows 文件关联服务失败：{err}"))?;
            Ok(Self)
        }
    }
    impl Drop for ComGuard {
        fn drop(&mut self) {
            unsafe { CoUninitialize() };
        }
    }

    pub(super) fn thumbnail(path: &str) -> Result<Option<String>, String> {
        // 不向 Shell 预览提供快捷方式、可执行文件或其他不在白名单内的类型。
        let Ok((actual, _handles)) = lock_file(path) else {
            return Ok(None);
        };
        let _com = ComGuard::init()?;
        let actual = wide(&actual);
        // SAFETY: UTF-16 字符串和 COM 单元在工厂使用期间保持有效。
        let factory: IShellItemImageFactory = match unsafe {
            SHCreateItemFromParsingName(PCWSTR(actual.as_ptr()), None)
        } {
            Ok(factory) => factory,
            Err(_) => return Ok(None),
        };
        for flags in [SIIGBF_THUMBNAILONLY, SIIGBF_ICONONLY] {
            // SAFETY: 在创建工厂的线程调用，位图由调用者释放。
            if let Ok(bitmap) = unsafe { factory.GetImage(SIZE { cx: 96, cy: 96 }, flags) } {
                let result = bitmap_to_png(bitmap);
                // SAFETY: bitmap 由 GetImage 成功分配，且未选入 DC。
                let _ = unsafe { DeleteObject(bitmap.into()) };
                if result.is_some() {
                    return Ok(result);
                }
            }
        }
        Ok(None)
    }

    fn bitmap_to_png(bitmap: HBITMAP) -> Option<String> {
        let mut desc = BITMAP::default();
        // SAFETY: desc 可写，句柄和缓冲区在调用期间有效。
        if unsafe { GetObjectW(bitmap.into(), std::mem::size_of::<BITMAP>() as i32,
                               Some((&mut desc as *mut BITMAP).cast())) } == 0 {
            return None;
        }
        let (width, height) = (desc.bmWidth, desc.bmHeight);
        if !(1..=256).contains(&width) || !(1..=256).contains(&height) {
            return None;
        }
        let mut pixels = vec![0u8; width as usize * height as usize * 4];
        let mut info = BITMAPINFO::default();
        info.bmiHeader.biSize = std::mem::size_of_val(&info.bmiHeader) as u32;
        info.bmiHeader.biWidth = width;
        info.bmiHeader.biHeight = -height; // 从上到下的 BGRA 行。
        info.bmiHeader.biPlanes = 1;
        info.bmiHeader.biBitCount = 32;
        info.bmiHeader.biCompression = BI_RGB.0;
        // SAFETY: DC/位图和 DIB 缓冲区均有效；每行宽度为 width*4。
        let rows = unsafe {
            let dc = CreateCompatibleDC(None);
            if dc.is_invalid() {
                return None;
            }
            let rows = GetDIBits(dc, bitmap, 0, height as u32, Some(pixels.as_mut_ptr().cast()),
                                  &mut info, DIB_RGB_COLORS);
            let _ = DeleteDC(dc);
            rows
        };
        if rows != height {
            return None;
        }
        let has_alpha = pixels.chunks_exact(4).any(|p| p[3] != 0);
        for pixel in pixels.chunks_exact_mut(4) {
            pixel.swap(0, 2);
            if !has_alpha {
                pixel[3] = 255;
            }
        }
        let rgba = image::RgbaImage::from_raw(width as u32, height as u32, pixels)?;
        let mut png = Cursor::new(Vec::new());
        image::DynamicImage::ImageRgba8(rgba)
            .write_to(&mut png, image::ImageFormat::Png)
            .ok()?;
        Some(format!("data:image/png;base64,{}", base64::engine::general_purpose::STANDARD.encode(png.into_inner())))
    }

    pub(super) fn open_image(mime: &str, bytes: &[u8]) -> Result<(), String> {
        let ext = super::image_extension(mime, bytes)?;
        let base = std::env::temp_dir();
        let base_path = base.to_str().ok_or("临时文件夹路径编码无效。")?;
        let base_path = base_path.trim_end_matches(['\\', '/']);
        let base_path = if base_path.len() == 2 { format!("{base_path}\\") } else { base_path.to_string() };
        let (_, _parents) = lock_path(&base_path, true)?;
        let temp = tempfile::Builder::new()
            .prefix("todo-attachment-")
            .tempdir_in(&base)
            .map_err(|err| format!("无法创建图片临时目录：{err}"))?;
        let directory = temp.path().to_str().ok_or("图片临时目录路径编码无效。")?;
        let (_, parents) = lock_path(directory, true)?;
        let image_path = temp.path().join(format!("attachment.{ext}"));
        let mut image = OpenOptions::new().write(true).create_new(true)
            .share_mode(FILE_SHARE_READ).open(&image_path)
            .map_err(|err| format!("无法创建图片临时文件：{err}"))?;
        image.write_all(bytes).and_then(|_| image.flush())
            .map_err(|err| format!("无法保存图片临时文件：{err}"))?;
        // 在释放写句柄前取得不共享删除的只读句柄，避免两次打开间替换文件。
        let same_file = OpenOptions::new().read(true)
            .share_mode(FILE_SHARE_READ | FILE_SHARE_WRITE).open(&image_path)
            .map_err(|err| format!("无法锁定图片临时文件：{err}"))?;
        drop(image); // 不将写句柄留给只共享读的查看器。
        open(image_path.to_str().ok_or("图片临时文件路径编码无效。")?)?;
        drop(same_file);
        drop(parents);
        // ShellExecute 返回并不意味着查看器已读取完成。保留足够时间后再尽力清除。
        tauri::async_runtime::spawn(async move {
            tokio::time::sleep(std::time::Duration::from_secs(60 * 60)).await;
            drop(temp);
        });
        Ok(())
    }

    fn shell_open(actual: &str) -> Result<(), String> {
        let file = wide(actual);
        let verb = wide("open");
        let _com = ComGuard::init()?;
        // SAFETY: 只传 NUL 结尾的文件名和固定 verb，不传命令行参数。
        let status = unsafe {
            ShellExecuteW(std::ptr::null_mut(), verb.as_ptr(), file.as_ptr(), null(), null(), SW_SHOWNORMAL)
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
    use super::{checked_path, image_extension};

    #[test]
    fn allows_local_document_and_image_names() {
        assert_eq!(checked_path("d:/任务目录/我的 照片.JPG", true).unwrap(), r"d:\任务目录\我的 照片.JPG");
        assert!(checked_path(r"C:\报告.docx", true).is_ok());
    }

    #[test]
    fn image_type_controls_extension_without_a_user_filename() {
        let avif = b"\x00\x00\x00\x14ftypmif1\x00\x00\x00\x00avif";
        let cases: [(&str, &[u8], &str); 7] = [
            ("image/png", b"\x89PNG\r\n\x1a\n", "png"),
            ("image/jpeg", b"\xff\xd8\xff", "jpg"),
            ("image/gif", b"GIF87a", "gif"),
            ("image/gif", b"GIF89a", "gif"),
            ("image/webp", b"RIFF\x00\x00\x00\x00WEBP", "webp"),
            ("image/bmp", b"BM", "bmp"),
            ("image/avif", avif, "avif"),
        ];
        for (mime, bytes, extension) in cases {
            assert_eq!(image_extension(mime, bytes).unwrap(), extension);
        }
        assert!(image_extension("image/avif", &avif[..15]).is_err());
        assert!(image_extension("image/avif", b"\x00\x00\x00\x10ftypheic\x00\x00\x00\x00").is_err());
        assert!(image_extension("image/png", b"MZ").is_err());
        assert!(image_extension("image/jpeg", b"").is_err());
        assert!(image_extension("image/svg+xml", b"<svg/>").is_err());
        let mut oversized = vec![0; 10 * 1024 * 1024 + 1];
        oversized[..2].copy_from_slice(b"BM");
        assert!(image_extension("image/bmp", &oversized).is_err());
    }

    #[test]
    fn clipboard_paths_do_not_use_the_open_extension_allowlist() {
        assert!(checked_path(r"C:\files\example.zip", false).is_ok());
        assert!(checked_path(r"C:\files\example.zip", true).is_err());
        assert!(checked_path(r"C:\files\example.zip:alt", false).is_err());
        assert!(checked_path(r"\\server\share\example.zip", false).is_err());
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
            assert!(checked_path(path, true).is_err(), "unexpectedly accepted {path:?}");
        }
    }
}
