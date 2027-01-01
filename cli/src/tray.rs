//! Windows 后台服务的系统托盘图标（`--serve` 全量服务）。
//!
//! 开机自启动 / `--hide-console` 启动后没有终端窗口，用户需要一个安静的入口回到浏览器管理台：
//! 左键单击托盘图标直接用系统默认浏览器打开管理台，右键菜单提供打开管理台 / 退出服务。
//! 图标由管理台 [`favicon.png`](../web/favicon.png) 派生为 32×32 RGBA 的
//! [`tray-icon.png`](../web/tray-icon.png)，运行时解码成 RGBA 像素后用 `Icon::from_rgba` 直接建 HICON：
//! Windows `LoadImageW` 从 PNG 文件加载 `IMAGE_ICON` 会返回 NULL，走像素创建最稳，也无需落盘临时文件。
//!
//! 边界：只有 Windows 编译真实托盘实现，其余平台返回空句柄（无 GUI 依赖负担）；
//! `tray-icon` 在 Windows 上只负责建隐藏窗口和注册 `Shell_NotifyIcon`，**不自带消息循环**，
//! 因此本模块用专用线程创建窗口并 pump Win32 消息，否则点击消息会一直留在队列里没有反应。
//! 托盘初始化失败只告警、不阻断本地 API，符合 `--serve` 各通道失败不互相拖垮的口径。

use anyhow::Result;

/// 托盘图标 PNG：由 favicon 派生为 32×32 RGBA，随二进制一起编译进去。
#[cfg(target_os = "windows")]
const TRAY_ICON_PNG: &[u8] = include_bytes!("../web/tray-icon.png");

/// 托盘 tooltip 前缀；悬停时再拼上管理台地址，方便确认端口。
pub const TRAY_TOOLTIP_PREFIX: &str = "憨包 管理台";

/// 托盘句柄：Drop 时向消息线程投递 `WM_QUIT`，图标在该线程内销毁移除。
pub struct TrayHandle {
    /// Win32 线程 ID（不是 Rust 的 `ThreadId`），用于 `PostThreadMessageW`。
    #[cfg(target_os = "windows")]
    thread_id: u32,
}

/// 服务退出时结束托盘消息线程；窗口与图标由创建线程自己销毁，避免跨线程 `DestroyWindow`。
#[cfg(target_os = "windows")]
impl Drop for TrayHandle {
    fn drop(&mut self) {
        use windows_sys::Win32::UI::WindowsAndMessaging::{PostThreadMessageW, WM_QUIT};
        unsafe {
            PostThreadMessageW(self.thread_id, WM_QUIT, 0, 0);
        }
    }
}

/// 把本地 API 的绑定地址换算成浏览器可访问的管理台 URL。
///
/// 通配地址 `0.0.0.0` / `::` 在浏览器里不能直接连，回环绑定统一折算成 `127.0.0.1` / `[::1]`；
/// 显式绑定的局域网 IP 与主机名保持原样，方便从另一台设备打开管理台。
pub fn admin_url(bind: &str, port: u16) -> String {
    let raw = bind.trim();
    let host = match raw {
        "" | "0.0.0.0" | "127.0.0.1" | "localhost" => "127.0.0.1".to_string(),
        "::" | "[::]" | "::1" | "[::1]" => "[::1]".to_string(),
        other if other.starts_with('[') && other.ends_with(']') => other.to_string(),
        other if other.parse::<std::net::Ipv6Addr>().is_ok() => format!("[{other}]"),
        other => other.to_string(),
    };
    format!("http://{host}:{port}/")
}

/// 用系统默认浏览器打开管理台。
///
/// 走 Shell 的 `ShellExecuteW("open")` 而不是 `cmd /C start`：后台服务隐藏控制台或由 VBS
/// 拉起时没有稳定控制台，cmd 通道容易静默失败；ShellExecuteW 直接交给 Shell 关联程序，
/// 且能拿到返回值用于诊断。返回值 >32 表示成功，否则为 Win32 错误码。
#[cfg(target_os = "windows")]
fn open_in_browser(url: &str) {
    use std::ffi::{c_void, OsStr};
    use std::os::windows::ffi::OsStrExt;
    #[link(name = "shell32")]
    extern "system" {
        fn ShellExecuteW(
            hwnd: *mut c_void,
            lpoperation: *const u16,
            lpfile: *const u16,
            lpparameters: *const u16,
            lpdirectory: *const u16,
            nshowcmd: i32,
        ) -> *mut c_void;
    }
    let wide = |s: &str| -> Vec<u16> { OsStr::new(s).encode_wide().chain(Some(0)).collect() };
    let op = wide("open");
    let file = wide(url);
    let ret = unsafe {
        ShellExecuteW(
            std::ptr::null_mut(),
            op.as_ptr(),
            file.as_ptr(),
            std::ptr::null(),
            std::ptr::null(),
            1, // SW_SHOWNORMAL
        )
    };
    if ret as usize <= 32 {
        eprintln!(
            "[tray] 打开管理台失败（ShellExecuteW 返回 {}）：{url}",
            ret as usize
        );
    } else {
        eprintln!("[tray] 已打开管理台：{url}");
    }
}

// ---- Windows 托盘实现 ----

/// 把内嵌的 32×32 RGBA PNG 解码成像素并创建 Windows 图标。
///
/// 不用 `Icon::from_path`：Windows `LoadImageW` 从 PNG 文件加载 `IMAGE_ICON` 会失败，
/// 直接从 RGBA 像素建 HICON 可避开文件格式与系统 DPI 尺寸差异。
#[cfg(target_os = "windows")]
fn load_tray_icon() -> Result<tray_icon::Icon> {
    let mut reader = png::Decoder::new(std::io::Cursor::new(TRAY_ICON_PNG)).read_info()?;
    let size = reader
        .output_buffer_size()
        .ok_or_else(|| anyhow::anyhow!("读取托盘图标缓冲大小失败"))?;
    let mut buf = vec![0; size];
    let info = reader.next_frame(&mut buf)?;
    let rgba = &buf[..info.buffer_size()];
    if info.color_type != png::ColorType::Rgba || info.bit_depth != png::BitDepth::Eight {
        anyhow::bail!("托盘图标必须是 8 位 RGBA PNG");
    }
    tray_icon::Icon::from_rgba(rgba.to_vec(), info.width, info.height)
        .map_err(|e| anyhow::anyhow!("创建托盘图标失败：{e}"))
}

/// 创建系统托盘图标、绑定点击 / 菜单回调，并启动专属 Win32 消息循环。
///
/// `on_exit` 只在用户点退出服务时触发一次，由调用方发出优雅关闭信号；
/// 图标内嵌在二进制里，不依赖源码目录或运行时文件。窗口与消息循环同线程，
/// 保证任务栏点击与右键菜单能被 `DispatchMessageW` 分发到回调。
#[cfg(target_os = "windows")]
pub fn spawn(url: &str, on_exit: impl FnOnce() + Send + 'static) -> Result<TrayHandle> {
    use std::sync::{mpsc, Arc, Mutex};
    use tray_icon::{
        menu::{Menu, MenuEvent, MenuItem, PredefinedMenuItem},
        MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent,
    };
    use windows_sys::Win32::System::Threading::GetCurrentThreadId;
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        DispatchMessageW, GetMessageW, TranslateMessage, MSG,
    };

    let url = url.to_string();
    let (ready_tx, ready_rx) = mpsc::channel::<(u32, Result<()>)>();
    let worker = std::thread::Builder::new()
        .name("tray-message".into())
        .spawn(move || {
            // ---- 图标与菜单（都必须在本线程创建，消息队列绑定创建线程）----
            let icon = match load_tray_icon() {
                Ok(icon) => icon,
                Err(e) => {
                    let _ = ready_tx.send((0, Err(e)));
                    return;
                }
            };
            let open_item = MenuItem::with_id("tray-open-admin", "打开管理台", true, None);
            let quit_item = MenuItem::with_id("tray-quit", "退出服务", true, None);
            let menu = Menu::new();
            if let Err(e) = menu
                .append(&open_item)
                .and_then(|_| menu.append(&PredefinedMenuItem::separator()))
                .and_then(|_| menu.append(&quit_item))
            {
                let _ = ready_tx.send((0, Err(anyhow::anyhow!("构建托盘菜单失败：{e}"))));
                return;
            }

            // ---- 事件回调 ----
            let click_url = url.clone();
            TrayIconEvent::set_event_handler(Some(Box::new(move |event| {
                // 只认左键抬起 / 左键双击：右键交给系统菜单，避免同一动作打开两次浏览器。
                match event {
                    TrayIconEvent::Click {
                        button: MouseButton::Left,
                        button_state: MouseButtonState::Up,
                        ..
                    }
                    | TrayIconEvent::DoubleClick {
                        button: MouseButton::Left,
                        ..
                    } => {
                        eprintln!("[tray] 收到托盘左键点击");
                        open_in_browser(&click_url);
                    }
                    _ => {}
                }
            })));

            let menu_url = url.clone();
            let on_exit = Arc::new(Mutex::new(Some(on_exit)));
            let exit_for_menu = on_exit.clone();
            MenuEvent::set_event_handler(Some(Arc::new(move |event| {
                eprintln!("[tray] 收到菜单动作：{}", event.id.as_ref());
                match event.id.as_ref() {
                    "tray-open-admin" => open_in_browser(&menu_url),
                    "tray-quit" => {
                        if let Some(cb) = exit_for_menu
                            .lock()
                            .unwrap_or_else(|e| e.into_inner())
                            .take()
                        {
                            cb();
                        }
                    }
                    _ => {}
                }
            })));

            // 关掉左键弹菜单：左键单击直达管理台，右键仍保留菜单。
            // tray-icon 内部监听 TaskbarCreated，资源管理器重启后会自动重挂图标。
            let _icon = match TrayIconBuilder::new()
                .with_icon(icon)
                .with_tooltip(format!("{TRAY_TOOLTIP_PREFIX} · {url}"))
                .with_menu(Box::new(menu))
                .with_menu_on_left_click(false)
                .build()
            {
                Ok(icon) => icon,
                Err(e) => {
                    let _ = ready_tx.send((0, Err(anyhow::anyhow!("创建系统托盘图标失败：{e}"))));
                    return;
                }
            };

            let thread_id = unsafe { GetCurrentThreadId() };
            let _ = ready_tx.send((thread_id, Ok(())));

            // ---- Win32 消息循环：tray-icon 不 pump 消息，缺这一段点击永远无反应 ----
            let mut msg: MSG = unsafe { std::mem::zeroed() };
            loop {
                let ret = unsafe { GetMessageW(&mut msg, std::ptr::null_mut(), 0, 0) };
                if ret <= 0 {
                    break;
                }
                unsafe {
                    TranslateMessage(&msg);
                    DispatchMessageW(&msg);
                }
            }
            // _icon 在本线程 Drop：移除托盘图标并销毁窗口（跨线程销毁会失败）。
        })?;

    let (thread_id, result) = ready_rx
        .recv()
        .map_err(|_| anyhow::anyhow!("托盘消息线程意外退出"))?;
    result?;
    // worker 在消息循环退出后才结束，句柄不 join 以免阻塞服务退出路径。
    drop(worker);
    Ok(TrayHandle { thread_id })
}

/// 非 Windows 平台无系统托盘，返回空句柄保持调用方签名统一。
#[cfg(not(target_os = "windows"))]
pub fn spawn(_url: &str, _on_exit: impl FnOnce() + Send + 'static) -> Result<TrayHandle> {
    Ok(TrayHandle {})
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn admin_url_把通配地址折算成回环() {
        assert_eq!(admin_url("127.0.0.1", 8080), "http://127.0.0.1:8080/");
        assert_eq!(admin_url("0.0.0.0", 3000), "http://127.0.0.1:3000/");
        assert_eq!(admin_url("localhost", 8080), "http://127.0.0.1:8080/");
        assert_eq!(admin_url("", 8080), "http://127.0.0.1:8080/");
        assert_eq!(admin_url("::", 8080), "http://[::1]:8080/");
        assert_eq!(admin_url("::1", 8080), "http://[::1]:8080/");
        assert_eq!(admin_url("2001:db8::1", 8080), "http://[2001:db8::1]:8080/");
        assert_eq!(admin_url("192.168.1.8", 8080), "http://192.168.1.8:8080/");
    }
}
