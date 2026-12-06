//! 本地附件：图片与 PDF 交给内置查看器，其他文件交给默认关联程序；
//! 资源管理器定位与另存为同样走 Win32 API，不经过命令解释器。

/// 可以在内置查看器中渲染的扩展名（位图与 PDF）。
#[cfg(any(all(windows, feature = "desktop"), test))]
const VIEWER_EXTENSIONS: &[&str] = &[
    "pdf", "png", "jpg", "jpeg", "gif", "bmp", "webp", "tif", "tiff", "ico", "avif",
];

/// 允许生成系统缩略图的常见文档与图片；其他类型只显示通用图标。
#[cfg(all(windows, feature = "desktop"))]
const DOCUMENT_EXTENSIONS: &[&str] = &[
    "pdf", "txt", "md", "csv", "docx", "xlsx", "pptx", "odt", "ods", "odp", "png", "jpg", "jpeg",
    "gif", "bmp", "webp", "tif", "tiff", "ico", "avif",
];

/// 校验路径并把它加入 asset 协议白名单，返回规范化后的真实路径。
/// 前端用 `convertFileSrc` 把该路径变成查看器可加载的 URL。
#[cfg(feature = "desktop")]
#[tauri::command]
#[specta::specta]
pub async fn prepare_task_local_file(app: tauri::AppHandle, path: String) -> Result<String, String> {
    #[cfg(windows)]
    {
        use tauri::Manager as _;

        tauri::async_runtime::spawn_blocking(move || {
            let actual = native::viewable_path(&path)?;
            app.asset_protocol_scope()
                .allow_file(&actual)
                .map_err(|err| format!("无法准备文件查看：{err}"))?;
            Ok(actual)
        })
        .await
        .map_err(|_| "准备文件查看失败：后台任务异常。".to_string())?
    }
    #[cfg(not(windows))]
    {
        let _ = (app, path);
        Err("仅支持在 Windows 上查看本地附件。".into())
    }
}

/// 用 Windows 默认关联程序打开本地文件。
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
        Err("仅支持在 Windows 上打开本地文件。".into())
    }
}

/// 把本地附件复制到用户选择的位置。目标文件名由保存对话框提供，
/// 从而保留附件存入待办时的原始名称。
#[cfg(feature = "desktop")]
#[tauri::command]
#[specta::specta]
pub async fn save_task_local_file_as(path: String, target: String) -> Result<(), String> {
    #[cfg(windows)]
    {
        tauri::async_runtime::spawn_blocking(move || native::copy_as(&path, &target))
            .await
            .map_err(|_| "另存附件失败：后台任务异常。".to_string())?
    }
    #[cfg(not(windows))]
    {
        let _ = (path, target);
        Err("仅支持在 Windows 上另存本地附件。".into())
    }
}

/// 把内存中的图片附件写入用户选择的位置，文件名同样由保存对话框提供。
#[cfg(feature = "desktop")]
#[tauri::command]
#[specta::specta]
pub async fn save_task_image_as(bytes: Vec<u8>, target: String) -> Result<(), String> {
    #[cfg(windows)]
    {
        tauri::async_runtime::spawn_blocking(move || native::write_as(&bytes, &target))
            .await
            .map_err(|_| "另存图片失败：后台任务异常。".to_string())?
    }
    #[cfg(not(windows))]
    {
        let _ = (bytes, target);
        Err("仅支持在 Windows 上另存图片附件。".into())
    }
}

/// 在资源管理器中打开文件所在文件夹并选中该文件。
#[cfg(feature = "desktop")]
#[tauri::command]
#[specta::specta]
pub async fn reveal_task_local_file(path: String) -> Result<(), String> {
    #[cfg(windows)]
    {
        tauri::async_runtime::spawn_blocking(move || native::reveal(&path))
            .await
            .map_err(|_| "定位本地文件失败：后台任务异常。".to_string())?
    }
    #[cfg(not(windows))]
    {
        let _ = path;
        Err("仅支持在 Windows 上定位本地文件。".into())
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

#[cfg(any(all(windows, feature = "desktop"), test))]
fn extension_of(path: &str) -> Option<String> {
    path[3..]
        .rsplit('\\')
        .next()
        .and_then(|name| name.rsplit_once('.'))
        .filter(|(stem, _)| !stem.is_empty())
        .map(|(_, extension)| extension.to_ascii_lowercase())
}

#[cfg(any(all(windows, feature = "desktop"), test))]
fn checked_extension(
    path: &str,
    allowed: &[&str],
    message: &'static str,
) -> Result<(), String> {
    match extension_of(path) {
        Some(extension) if allowed.contains(&extension.as_str()) => Ok(()),
        _ => Err(message.into()),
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
        ILCreateFromPathW, ILFree, IShellItemImageFactory, SHCreateItemFromParsingName,
        SHOpenFolderAndSelectItems, ShellExecuteW, SIIGBF_ICONONLY, SIIGBF_THUMBNAILONLY,
    };
    use windows::Win32::UI::WindowsAndMessaging::SW_SHOWNORMAL;
    use std::os::windows::fs::{MetadataExt, OpenOptionsExt};
    use std::os::windows::io::AsRawHandle;
    use std::path::PathBuf;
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

    fn lock_path(
        path: &str,
        directory: bool,
        allowed: Option<&[&str]>,
    ) -> Result<(String, Vec<File>), String> {
        if directory && matches!(path.as_bytes(), [drive, b':', b'\\'] if drive.is_ascii_alphabetic()) {
            check_local_drive(path)?;
            return Ok((path.to_string(), Vec::new()));
        }
        let path = super::checked_path(path)?;
        if !directory {
            if let Some(allowed) = allowed {
                super::checked_extension(&path, allowed, "此文件类型不能在内置查看器中打开。")?;
            }
        }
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
        // 规范化后的真实路径可能来自 8.3 短名，必须再校验一次扩展名。
        if !directory {
            if let Some(allowed) = allowed {
                super::checked_extension(&actual, allowed, "此文件类型不能在内置查看器中打开。")?;
            }
        }
        Ok((actual, handles))
    }

    fn lock_file(path: &str, allowed: &[&str]) -> Result<(String, Vec<File>), String> {
        lock_path(path, false, Some(allowed))
    }

    fn lock_any_file(path: &str) -> Result<(String, Vec<File>), String> {
        lock_path(path, false, None)
    }

    /// 校验路径后返回真实路径；句柄随函数结束释放。
    pub(super) fn viewable_path(path: &str) -> Result<String, String> {
        lock_file(path, super::VIEWER_EXTENSIONS).map(|(actual, _handles)| actual)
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
                    if let Ok(path) = super::checked_path(&path) {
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
        let Ok((actual, _handles)) = lock_file(path, super::DOCUMENT_EXTENSIONS) else {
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

    pub(super) fn open(path: &str) -> Result<(), String> {
        let (actual, _handles) = lock_any_file(path)?;
        shell_open(&actual)
    }

    pub(super) fn copy_as(source: &str, target: &str) -> Result<(), String> {
        let (actual, _handles) = lock_any_file(source)?;
        let target = super::checked_path(target)?;
        check_local_drive(&target[..3])?;
        if actual.eq_ignore_ascii_case(&target) {
            return Ok(());
        }
        std::fs::copy(&actual, &target).map_err(|err| format!("无法另存附件：{err}"))?;
        Ok(())
    }

    pub(super) fn write_as(bytes: &[u8], target: &str) -> Result<(), String> {
        if bytes.is_empty() || bytes.len() > 10 * 1024 * 1024 {
            return Err("图片不可为空，且不得超过 10 MiB。".into());
        }
        let target = super::checked_path(target)?;
        check_local_drive(&target[..3])?;
        let mut file = OpenOptions::new()
            .write(true)
            .create(true)
            .truncate(true)
            .open(&target)
            .map_err(|err| format!("无法创建要保存的图片文件：{err}"))?;
        file.write_all(bytes)
            .and_then(|_| file.flush())
            .map_err(|err| format!("无法写入图片文件：{err}"))
    }

    fn shell_open(actual: &str) -> Result<(), String> {
        let file = wide(actual);
        let verb = wide("open");
        let _com = ComGuard::init()?;
        // SAFETY: 只传 NUL 结尾的文件名和固定 verb，不传命令行参数。
        let status = unsafe {
            ShellExecuteW(
                None,
                PCWSTR(verb.as_ptr()),
                PCWSTR(file.as_ptr()),
                PCWSTR::null(),
                PCWSTR::null(),
                SW_SHOWNORMAL,
            )
        };
        let code = status.0 as isize;
        if code > 32 {
            Ok(())
        } else {
            Err(match code {
                2 | 3 => "文件或目录不存在。".into(),
                5 => "Windows 拒绝访问此文件。".into(),
                27 | 31 => "Windows 没有为此文件设置可用的默认应用。".into(),
                code => format!("Windows 无法打开文件（错误码 {code}）。"),
            })
        }
    }

    pub(super) fn reveal(path: &str) -> Result<(), String> {
        let (actual, _handles) = lock_any_file(path)?;
        let _com = ComGuard::init()?;
        let actual = wide(&actual);
        // SAFETY: actual 是存活的 NUL 结尾 UTF-16 字符串；PIDL 由 Shell 分配。
        let pidl = unsafe { ILCreateFromPathW(PCWSTR(actual.as_ptr())) };
        if pidl.is_null() {
            return Err("无法在资源管理器中定位文件。".into());
        }
        // cidl 必须为 0：第一个参数在这里是文件 PIDL，Shell 会打开父文件夹并选中它。
        // 之前传 cidl=1 会把文件 PIDL 同时当成文件夹和子项，调用失败。
        // SAFETY: pidl 是有效的文件 PIDL，调用期间保持存活。
        let result = unsafe { SHOpenFolderAndSelectItems(pidl, None, 0) };
        // SAFETY: pidl 由 ILCreateFromPathW 分配，只释放一次。
        unsafe { ILFree(Some(pidl as *const _)) };
        result.map_err(|err| format!("无法在资源管理器中定位文件：{err}"))
    }
}

#[cfg(test)]
mod tests {
    use super::{checked_extension, checked_path, extension_of, VIEWER_EXTENSIONS};

    #[test]
    fn allows_local_document_and_image_names() {
        assert_eq!(checked_path("d:/任务目录/我的 照片.JPG").unwrap(), r"d:\任务目录\我的 照片.JPG");
        assert!(checked_path(r"C:\报告.docx").is_ok());
        assert!(checked_path(r"C:\files\example.zip").is_ok());
        assert!(checked_path(r"C:\files\example.lnk").is_ok());
    }

    #[test]
    fn viewer_only_accepts_images_and_pdf() {
        for path in [r"C:\a\photo.PNG", r"C:\a\photo.jpeg", r"C:\a\scan.pdf", r"C:\a\icon.ico"] {
            assert!(checked_extension(path, VIEWER_EXTENSIONS, "no").is_ok(), "{path}");
        }
        for path in [
            r"C:\a\report.docx", r"C:\a\archive.zip", r"C:\a\report.pdf.exe", r"C:\a\report",
        ] {
            assert!(checked_extension(path, VIEWER_EXTENSIONS, "no").is_err(), "{path}");
        }
        assert_eq!(extension_of(r"C:\a\report.PDF"), Some("pdf".into()));
        assert_eq!(extension_of(r"C:\a\report"), None);
    }

    #[test]
    fn rejects_ambiguous_and_disallowed_paths() {
        for path in [
            r"C:报告.pdf", r"\报告.pdf", r"\\host\share\报告.pdf", r"\\?\C:\报告.pdf",
            r"\\.\C:\报告.pdf", r"C:\报告.pdf:alt.txt", r"C:\A\..\报告.pdf",
            r"C:\A.\报告.pdf", r"C:\A \\报告.pdf", r"C:\NUL.pdf", r"C:\LPT².pdf",
            r"C:\CON .pdf", r"C:\报告.pdf ", r"C:\报告.pdf.",
            "C:\\NUL\0.pdf",
        ] {
            assert!(checked_path(path).is_err(), "unexpectedly accepted {path:?}");
        }
    }
}
