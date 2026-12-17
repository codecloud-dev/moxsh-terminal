//! moxsh 终端内核（Rust 全包，clean-room）。
//!
//! 本 crate 是 C-ABI 边界：对外暴露 `moxsh_*` 函数供 C++ JNI 桥接层与
//! 其他 Rust 模块调用。所有内存安全敏感逻辑均在此用 Rust 实现，热点路径
//! 调用 NEON 汇编（见 [`arch`]）。C/C++ 只保留最小 JNI 桥接。

#![allow(clippy::missing_safety_doc)]
// unsafe 审计强化：unsafe fn 内的每一个 unsafe 操作必须显式包裹 unsafe 块，
// 使"哪些行在做不安全操作"一目了然（FFI 边界可读性/可审计性）。
#![deny(unsafe_op_in_unsafe_fn)]

pub mod aesgcm;
pub mod arch;
/// 会话录制 / 回放：asciinema v2 `.cast` 兼容（零依赖手写 JSONL）。
pub mod cast;
pub mod compat;
pub mod crypto;
/// Ed25519 非对称签名（包验签 / SSH 密钥派生共用）。
pub mod ed25519;
/// MFP v1 插件织物运行时：语言无关的「一切皆插件」子进程插件框架。
pub mod fabric;
pub mod ipc;
/// 内核身份与能力清单（自研 clean-room 声明，JNI 侧可核对）。
pub mod kernel;
pub mod moxpkg;
pub mod parser;
/// 括号粘贴 Writer 装饰器（C-ABI 与 Kotlin 共用同一套包裹规则）。
pub mod paste;
pub mod pkgmgr;
/// 产品功能核心逻辑（P0/P1/P2，无 UI、无外部服务）。
pub mod product;
pub mod pty;
pub mod renderer;
pub mod ring;
pub mod screen;
pub mod session;
/// SSH 远程主机核心逻辑（主机/转发/known_hosts/Ed25519 密钥管理）。
pub mod ssh;

// Android 构建时由 build.rs 生成，显式持有 C++ JNI 桥的入口符号，
// 防止 release strip / --gc-sections 把未被 Rust 直接引用的 Java_* 函数回收。
include!(concat!(env!("OUT_DIR"), "/jni_keep.rs"));

use std::os::raw::{c_char, c_int};

use session::TerminalSession;

/// FFI panic 屏障（P3）：`extern "C"` 里 unwind 属未定义行为（Rust 1.81+ 会 abort，
/// 表现为 Android 端整个 App 进程闪退）。所有重逻辑入口统一经 [ffi_guard] 执行：
/// 内部 panic 被捕获并折叠为约定错误码 `-99`（MOXSH_ERR_PANIC），App 存活、
/// Kotlin 侧可提示重试。只吞 panic 不吞错误：正常错误仍走各函数原有错误码。
///
/// 错误码约定补遗：`-99 = 内核内部 panic（不应出现，
/// 出现请附 logcat 上报）`。
pub const MOXSH_ERR_PANIC: c_int = -99;

/// FFI panic 屏障（通用版）：捕获闭包 unwind 并折叠为 `on_panic` 兜底值。
/// 兜底值语义由各入口自行约定（错误码/空指针/-1/单元）。
fn ffi_guard_ex<T, F>(f: F, on_panic: T) -> T
where
    F: FnOnce() -> T + std::panic::UnwindSafe,
{
    match std::panic::catch_unwind(f) {
        Ok(v) => v,
        Err(_) => on_panic,
    }
}

/// 返回 `c_int` 错误码的入口统一用本包装：异常折叠为 -99。
fn ffi_guard<F: FnOnce() -> c_int + std::panic::UnwindSafe>(f: F) -> c_int {
    ffi_guard_ex(f, MOXSH_ERR_PANIC)
}

/// C-ABI 尺寸钳制边界：来自 Kotlin/JNI 的 cols/rows 属外部不可信输入，
/// 0 / 负数 / 天文数字都必须在入口收敛到 Screen 可安全处理的范围。
const MIN_COLS: c_int = 2;
const MAX_COLS: c_int = 500;
const MIN_ROWS: c_int = 1;
const MAX_ROWS: c_int = 200;

/// 把 FFI 传入的 cols/rows 钳制到安全范围。所有接收尺寸的 C-ABI 入口
/// （`moxsh_open_pty` / `moxsh_resize`）必须经此函数，否则：
/// - rows=0 → `Screen::resize` 的 `rows - 1` usize 下溢（debug panic / release wrap）；
/// - 负数 `as u32` → 数十亿，`vec![Cell; cols*rows]` OOM abort（catch_unwind 抓不住，
///   表现为整个 App 闪退，而非错误码）。
fn clamp_dims(cols: c_int, rows: c_int) -> (u32, u32) {
    (
        cols.clamp(MIN_COLS, MAX_COLS) as u32,
        rows.clamp(MIN_ROWS, MAX_ROWS) as u32,
    )
}

/// 读取 C 字符串为 Rust &str（非法 UTF-8 / null 返回 None）。
///
/// # Safety
/// `p` 必须指向合法以 NUL 结尾的字符串，或为 null。
unsafe fn read_opt_cstr(p: *const c_char) -> Option<String> {
    // SAFETY：FFI thin wrapper——契约见函数 # Safety 文档；整体即不安全上下文。
    unsafe {
        if p.is_null() {
            return None;
        }
        std::ffi::CStr::from_ptr(p)
            .to_str()
            .ok()
            .map(|s| s.to_string())
    }
}

/// 把字符串写入调用方缓冲（截断防护）。
///
/// # Safety
/// `out` 指向至少 `cap` 字节可写内存（可 null，此时仅探测所需长度）。
unsafe fn write_cstr_buf(out: *mut c_char, cap: usize, s: &str) -> c_int {
    // SAFETY：FFI thin wrapper——契约见函数 # Safety 文档；整体即不安全上下文。
    unsafe {
        let need = s.len() + 1; // 含 NUL
        if out.is_null() || cap < need {
            return 0; // 0 = 缓冲不足，Kotlin 扩容重试
        }
        let slice = std::slice::from_raw_parts_mut(out as *mut u8, cap);
        slice[..s.len()].copy_from_slice(s.as_bytes());
        slice[s.len()] = 0;
        need as c_int
    }
}

/// 打开一个 PTY 会话并执行 `cmd`（UTF-8，以 NUL 结尾）。
///
/// 返回堆分配的 [`TerminalSession`] 裸指针；调用方负责用 [`moxsh_close`] 释放。
/// 失败返回 null。
///
/// # Safety
/// `cmd` 必须指向合法以 NUL 结尾的 UTF-8 字符串。
#[no_mangle]
pub unsafe extern "C" fn moxsh_open_pty(
    cmd: *const c_char,
    cols: c_int,
    rows: c_int,
) -> *mut TerminalSession {
    // P3 panic 屏障：C-ABI 入口禁止 unwind（extern "C" 边界 unwind 是 UB/abort），
    // 异常折叠为 空指针。
    ffi_guard_ex(
        move || unsafe { moxsh_open_pty_impl(cmd, cols, rows) },
        std::ptr::null_mut(),
    )
}

unsafe extern "C" fn moxsh_open_pty_impl(
    cmd: *const c_char,
    cols: c_int,
    rows: c_int,
) -> *mut TerminalSession {
    // SAFETY：FFI thin wrapper——契约见函数 # Safety 文档；整体即不安全上下文。
    unsafe {
        // P1 修复：cmd 判空（null 直接 CStr::from_ptr 是 UB）。
        if cmd.is_null() {
            return std::ptr::null_mut();
        }
        let Ok(cmd) = std::ffi::CStr::from_ptr(cmd).to_str() else {
            return std::ptr::null_mut();
        };
        // P0 修复：尺寸统一经 clamp_dims（0 → rows-1 下溢；负数 as u32 → OOM abort）。
        let (cols, rows) = clamp_dims(cols, rows);
        match TerminalSession::spawn(cmd, cols, rows) {
            Ok(s) => Box::into_raw(Box::new(s)),
            Err(_) => std::ptr::null_mut(),
        }
    }
}

/// 从 PTY 读取至多 `len` 字节到 `buf`，并喂给 VT 解析器更新屏幕状态。
/// 返回读取字节数（0=EOF，-1=错误）。
///
/// # Safety
/// `sess` 必须来自 [`moxsh_open_pty`] 且未被释放；`buf` 指向至少 `len` 字节。
#[no_mangle]
pub unsafe extern "C" fn moxsh_pump(sess: *mut TerminalSession, buf: *mut u8, len: usize) -> isize {
    // P3 panic 屏障：C-ABI 入口禁止 unwind（extern "C" 边界 unwind 是 UB/abort），
    // 异常折叠为 -1。
    ffi_guard_ex(move || unsafe { moxsh_pump_impl(sess, buf, len) }, -1)
}

unsafe extern "C" fn moxsh_pump_impl(
    sess: *mut TerminalSession,
    buf: *mut u8,
    len: usize,
) -> isize {
    // SAFETY：FFI thin wrapper——契约见函数 # Safety 文档；整体即不安全上下文。
    unsafe {
        if sess.is_null() || buf.is_null() {
            return -1;
        }
        let slice = std::slice::from_raw_parts_mut(buf, len);
        match (*sess).pump_into(slice) {
            Ok(n) => n as isize,
            // 新契约：-2 = 暂无数据（master 非阻塞 EAGAIN）。调用方应继续循环，
            // 不得当作 EOF/错误处理。
            Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => -2,
            // 子进程退出后的 EIO 已在 Pty::read 层折叠为干净 EOF（Ok(0)），
            // 这里只剩真实 IO 错误。
            Err(_) => -1,
        }
    }
}

/// 向 PTY 写入 `len` 字节（通常是从键盘/IME 来的输入或控制序列）。
///
/// # Safety
/// `sess` 必须有效；`buf` 指向至少 `len` 字节。
#[no_mangle]
pub unsafe extern "C" fn moxsh_write(
    sess: *mut TerminalSession,
    buf: *const u8,
    len: usize,
) -> isize {
    // P3 panic 屏障：C-ABI 入口禁止 unwind（extern "C" 边界 unwind 是 UB/abort），
    // 异常折叠为 -1。
    ffi_guard_ex(move || unsafe { moxsh_write_impl(sess, buf, len) }, -1)
}

unsafe extern "C" fn moxsh_write_impl(
    sess: *mut TerminalSession,
    buf: *const u8,
    len: usize,
) -> isize {
    // SAFETY：FFI thin wrapper——契约见函数 # Safety 文档；整体即不安全上下文。
    unsafe {
        if sess.is_null() || buf.is_null() {
            return -1;
        }
        let slice = std::slice::from_raw_parts(buf, len);
        match (*sess).write(slice) {
            Ok(n) => n as isize,
            Err(_) => -1,
        }
    }
}

/// 更新窗口尺寸（SIGWINCH 由内部处理）。
///
/// # Safety
/// `sess` 必须有效。
#[no_mangle]
pub unsafe extern "C" fn moxsh_resize(
    sess: *mut TerminalSession,
    cols: c_int,
    rows: c_int,
) -> c_int {
    // P3 panic 屏障：C-ABI 入口禁止 unwind（extern "C" 边界 unwind 是 UB/abort），
    // 异常折叠为 -99（MOXSH_ERR_PANIC）。
    ffi_guard_ex(
        move || unsafe { moxsh_resize_impl(sess, cols, rows) },
        MOXSH_ERR_PANIC,
    )
}

unsafe extern "C" fn moxsh_resize_impl(
    sess: *mut TerminalSession,
    cols: c_int,
    rows: c_int,
) -> c_int {
    // SAFETY：FFI thin wrapper——契约见函数 # Safety 文档；整体即不安全上下文。
    unsafe {
        if sess.is_null() {
            return -1;
        }
        // P0 修复：与 moxsh_open_pty 共用 size 钳制。此前 moxsh_resize 直接
        // `cols as u32 / rows as u32`，rows=0 → Screen::resize 的 rows-1 下溢
        // （实测 SIGABRT）；负数 → 天文数字分配 OOM。统一收敛到安全范围。
        let (cols, rows) = clamp_dims(cols, rows);
        match (*sess).resize(cols, rows) {
            Ok(()) => 0,
            Err(_) => -1,
        }
    }
}

/// 释放会话（关闭 PTY、回收子进程、释放缓冲）。
///
/// # Safety
/// `sess` 必须来自 [`moxsh_open_pty`] 且未被释放；调用后指针失效。
#[no_mangle]
pub unsafe extern "C" fn moxsh_close(sess: *mut TerminalSession) {
    // P3 panic 屏障：C-ABI 入口禁止 unwind（extern "C" 边界 unwind 是 UB/abort），
    // 异常折叠为 静默（资源回收留待进程退出）。
    ffi_guard_ex(move || unsafe { moxsh_close_impl(sess) }, ())
}

unsafe extern "C" fn moxsh_close_impl(sess: *mut TerminalSession) {
    // SAFETY：FFI thin wrapper——契约见函数 # Safety 文档；整体即不安全上下文。
    unsafe {
        if !sess.is_null() {
            drop(Box::from_raw(sess));
        }
    }
}

/// 非阻塞轮询会话子进程的退出状态（WNOHANG 收割，绝不挂起调用方）。
///
/// 返回：`>=0` = 已退出（正常退出码，或信号退出的 `128+sig`）；
/// `-1` = 仍在运行；`-2` = 空指针。幂等：收割后重复调用返回同一退出码。
///
/// # Safety
/// `sess` 必须来自 [`moxsh_open_pty`] 且未被释放。
#[no_mangle]
pub unsafe extern "C" fn moxsh_session_exit_status(sess: *mut TerminalSession) -> c_int {
    // P3 panic 屏障：C-ABI 入口禁止 unwind，异常折叠为 -99（MOXSH_ERR_PANIC）。
    ffi_guard_ex(
        move || unsafe { moxsh_session_exit_status_impl(sess) },
        MOXSH_ERR_PANIC,
    )
}

unsafe extern "C" fn moxsh_session_exit_status_impl(sess: *mut TerminalSession) -> c_int {
    // SAFETY：FFI thin wrapper——契约见函数 # Safety 文档；整体即不安全上下文。
    unsafe {
        if sess.is_null() {
            return -2;
        }
        match (*sess).poll_exit() {
            Some(code) => code as c_int,
            None => -1,
        }
    }
}

/// 返回屏幕可见行数。
///
/// # Safety
/// `sess` 必须有效。
#[no_mangle]
pub unsafe extern "C" fn moxsh_screen_rows(sess: *mut TerminalSession) -> c_int {
    // P3 panic 屏障：C-ABI 入口禁止 unwind（extern "C" 边界 unwind 是 UB/abort），
    // 异常折叠为 -99（MOXSH_ERR_PANIC）。
    ffi_guard_ex(
        move || unsafe { moxsh_screen_rows_impl(sess) },
        MOXSH_ERR_PANIC,
    )
}

unsafe extern "C" fn moxsh_screen_rows_impl(sess: *mut TerminalSession) -> c_int {
    // SAFETY：FFI thin wrapper——契约见函数 # Safety 文档；整体即不安全上下文。
    unsafe {
        if sess.is_null() {
            return 0;
        }
        (*sess).rows() as c_int
    }
}

/// 返回屏幕列数。
///
/// # Safety
/// `sess` 必须有效。
#[no_mangle]
pub unsafe extern "C" fn moxsh_screen_cols(sess: *mut TerminalSession) -> c_int {
    // P3 panic 屏障：C-ABI 入口禁止 unwind（extern "C" 边界 unwind 是 UB/abort），
    // 异常折叠为 -99（MOXSH_ERR_PANIC）。
    ffi_guard_ex(
        move || unsafe { moxsh_screen_cols_impl(sess) },
        MOXSH_ERR_PANIC,
    )
}

unsafe extern "C" fn moxsh_screen_cols_impl(sess: *mut TerminalSession) -> c_int {
    // SAFETY：FFI thin wrapper——契约见函数 # Safety 文档；整体即不安全上下文。
    unsafe {
        if sess.is_null() {
            return 0;
        }
        (*sess).cols() as c_int
    }
}

/// 返回总行数（可见 + 历史回滚）。
///
/// # Safety
/// `sess` 必须有效。
#[no_mangle]
pub unsafe extern "C" fn moxsh_total_rows(sess: *mut TerminalSession) -> c_int {
    // P3 panic 屏障：C-ABI 入口禁止 unwind（extern "C" 边界 unwind 是 UB/abort），
    // 异常折叠为 -99（MOXSH_ERR_PANIC）。
    ffi_guard_ex(
        move || unsafe { moxsh_total_rows_impl(sess) },
        MOXSH_ERR_PANIC,
    )
}

unsafe extern "C" fn moxsh_total_rows_impl(sess: *mut TerminalSession) -> c_int {
    // SAFETY：FFI thin wrapper——契约见函数 # Safety 文档；整体即不安全上下文。
    unsafe {
        if sess.is_null() {
            return 0;
        }
        (*sess).total_rows() as c_int
    }
}

/// 把绝对行 [start_row, start_row+count) 的单元格复制到 `buf`
/// （每行 cols*16 字节，小端 Cell 布局）。返回复制的行数，失败返回 -1。
///
/// # Safety
/// `sess` 必须有效；`buf` 指向至少 `buflen` 字节。
#[no_mangle]
pub unsafe extern "C" fn moxsh_copy_cells(
    sess: *mut TerminalSession,
    start_row: c_int,
    count: c_int,
    buf: *mut u8,
    buflen: usize,
) -> c_int {
    // P3 panic 屏障：C-ABI 入口禁止 unwind（extern "C" 边界 unwind 是 UB/abort），
    // 异常折叠为 -99（MOXSH_ERR_PANIC）。
    ffi_guard_ex(
        move || unsafe { moxsh_copy_cells_impl(sess, start_row, count, buf, buflen) },
        MOXSH_ERR_PANIC,
    )
}

unsafe extern "C" fn moxsh_copy_cells_impl(
    sess: *mut TerminalSession,
    start_row: c_int,
    count: c_int,
    buf: *mut u8,
    buflen: usize,
) -> c_int {
    // SAFETY：FFI thin wrapper——契约见函数 # Safety 文档；整体即不安全上下文。
    unsafe {
        if sess.is_null() || buf.is_null() {
            return -1;
        }
        let slice = std::slice::from_raw_parts_mut(buf, buflen);
        (*sess).copy_cells(start_row as usize, count as usize, slice);
        // 返回实际能覆盖的行数（用于 Kotlin 端边界判断）
        let stride = (*sess).cols() * 16;
        ((buflen / stride) as c_int).min(count)
    }
}

// ============ 输入状态 / OSC 数据 C-ABI（full1:747/750：内核→UI 上报） ============
//
// 这些 getter 把 parser/screen 已解析但一直闷在内核里的状态暴露给 UI 输入层：
// 鼠标模式、OSC 7 CWD、OSC 52 剪贴板。全部经 ffi_guard，空会话返回安全兜底值。

/// 读取会话当前输入模式位掩码（bit0 鼠标 / bit1 SGR / bit2 urxvt / bit3 括号粘贴 / bit4 备用屏）。
/// 空会话返回 -1。
#[no_mangle]
pub unsafe extern "C" fn moxsh_input_modes(sess: *mut TerminalSession) -> c_int {
    ffi_guard(|| unsafe {
        if sess.is_null() {
            return -1;
        }
        (*sess).input_modes()
    })
}

/// 读取 OSC 7 上报的当前工作目录到 `out`（UTF-8 + NUL）。
/// 返回所需字节数（含 NUL）；0 = 缓冲不足或空会话（Kotlin 侧扩容重试）。
///
/// # Safety
/// `out` 指向至少 `cap` 字节可写内存，或为 null（仅探测长度）。
#[no_mangle]
pub unsafe extern "C" fn moxsh_cwd(
    sess: *mut TerminalSession,
    out: *mut c_char,
    cap: usize,
) -> c_int {
    ffi_guard(|| unsafe {
        if sess.is_null() {
            return 0;
        }
        let cwd = (*sess).cwd();
        write_cstr_buf(out, cap, cwd)
    })
}

/// 取走 OSC 52 请求写入的剪贴板内容（消费语义：取后清空）。
/// 返回所需字节数（含 NUL）；0 = 无内容 / 缓冲不足 / 空会话。
///
/// # Safety
/// `out` 指向至少 `cap` 字节可写内存，或为 null（仅探测长度）。
#[no_mangle]
pub unsafe extern "C" fn moxsh_clipboard_take(
    sess: *mut TerminalSession,
    out: *mut c_char,
    cap: usize,
) -> c_int {
    ffi_guard(|| unsafe {
        if sess.is_null() {
            return 0;
        }
        match (*sess).take_clipboard() {
            Some(s) => write_cstr_buf(out, cap, &s),
            None => 0,
        }
    })
}

/// OSC 8 超链接命中测试：`abs_row` 为绝对行号（含 history），`col` 为 0 基列号。
/// 命中时把 URI 写入 `out`（UTF-8 + NUL）并返回所需字节数（含 NUL）；
/// 未命中 / 缓冲不足 / 空会话返回 0（Kotlin 侧扩容重试约定与 cwd 一致）。
///
/// # Safety
/// `out` 指向至少 `cap` 字节可写内存，或为 null（仅探测长度）。
#[no_mangle]
pub unsafe extern "C" fn moxsh_hyperlink_at(
    sess: *mut TerminalSession,
    abs_row: c_int,
    col: c_int,
    out: *mut c_char,
    cap: usize,
) -> c_int {
    ffi_guard(|| unsafe {
        if sess.is_null() || abs_row < 0 || col < 0 {
            return 0;
        }
        match (*sess).hyperlink_at(abs_row as usize, col as usize) {
            Some(uri) => write_cstr_buf(out, cap, uri),
            None => 0,
        }
    })
}

/// 按括号粘贴模式包装文本，供 Kotlin 粘贴入口复用内核唯一实现。
/// 返回所需字节数（含 NUL）；0 = 缓冲不足 / 参数非法。
///
/// # Safety
/// `text` 须指向合法 NUL 结尾的 UTF-8 字符串；`out` 指向至少 `cap` 字节可写内存或 null。
#[no_mangle]
pub unsafe extern "C" fn moxsh_paste_wrap(
    text: *const c_char,
    enabled: c_int,
    out: *mut c_char,
    cap: usize,
) -> c_int {
    ffi_guard(|| unsafe {
        let Some(text) = read_opt_cstr(text) else {
            return 0;
        };
        let wrapped = paste::wrap_paste(&text, enabled != 0);
        let s = match std::str::from_utf8(&wrapped) {
            Ok(s) => s,
            Err(_) => return 0,
        };
        write_cstr_buf(out, cap, s)
    })
}

/// 取走一个 SGR 1006 鼠标事件（消费语义），透传给 App 输入层。
/// 五个 out 指针均须可写；返回 1=取到事件，0=无事件/空会话。
///
/// # Safety
/// 各 out 指针非 null 且指向至少 1 个 i32 的可写内存。
#[no_mangle]
pub unsafe extern "C" fn moxsh_take_mouse_event(
    sess: *mut TerminalSession,
    out_kind: *mut c_int,
    out_button: *mut c_int,
    out_modifiers: *mut c_int,
    out_col: *mut c_int,
    out_row: *mut c_int,
) -> c_int {
    ffi_guard(|| unsafe {
        if sess.is_null()
            || out_kind.is_null()
            || out_button.is_null()
            || out_modifiers.is_null()
            || out_col.is_null()
            || out_row.is_null()
        {
            return 0;
        }
        match (*sess).take_mouse_event() {
            Some(ev) => {
                *out_kind = ev.kind as c_int;
                *out_button = ev.button as c_int;
                *out_modifiers = ev.modifiers as c_int;
                *out_col = ev.col as c_int;
                *out_row = ev.row as c_int;
                1
            }
            None => 0,
        }
    })
}

/// OSC 133 shell 集成标记数量；空会话返回 0。
#[no_mangle]
pub unsafe extern "C" fn moxsh_shell_mark_count(sess: *mut TerminalSession) -> c_int {
    ffi_guard(|| unsafe {
        if sess.is_null() {
            return 0;
        }
        (*sess).shell_mark_count().min(c_int::MAX as usize) as c_int
    })
}

/// 读取第 `index` 条 OSC 133 标记。返回 1=成功，0=越界/空会话。
/// out_exit_code 为 `i32::MIN` 表示无退出码（A/B/C 标记）。
///
/// # Safety
/// 四个 out 指针均须非 null 且指向至少 1 个 i32 的可写内存。
#[no_mangle]
pub unsafe extern "C" fn moxsh_shell_mark_at(
    sess: *mut TerminalSession,
    index: c_int,
    out_kind: *mut c_int,
    out_exit_code: *mut c_int,
    out_row: *mut c_int,
    out_col: *mut c_int,
) -> c_int {
    ffi_guard(|| unsafe {
        if sess.is_null()
            || index < 0
            || out_kind.is_null()
            || out_exit_code.is_null()
            || out_row.is_null()
            || out_col.is_null()
        {
            return 0;
        }
        match (*sess).shell_mark(index as usize) {
            Some(m) => {
                *out_kind = m.kind as c_int;
                *out_exit_code = m.exit_code.unwrap_or(c_int::MIN);
                *out_row = m.row.min(c_int::MAX as usize) as c_int;
                *out_col = m.col.min(c_int::MAX as usize) as c_int;
                1
            }
            None => 0,
        }
    })
}

/// 开始把会话输出/输入/resize 录制为 asciinema v2 `.cast`。返回 0 成功，-1 参数非法。
///
/// # Safety
/// `path` 必须指向合法以 NUL 结尾的 UTF-8 字符串。
#[no_mangle]
pub unsafe extern "C" fn moxsh_cast_start(
    sess: *mut TerminalSession,
    path: *const c_char,
) -> c_int {
    ffi_guard(|| unsafe {
        if sess.is_null() {
            return -1;
        }
        match read_opt_cstr(path) {
            Some(p) if !p.is_empty() => {
                if (*sess).start_cast(&p).is_ok() {
                    0
                } else {
                    -1
                }
            }
            _ => -1,
        }
    })
}

/// 结束录制并落盘；未录制时也是成功（幂等）。返回 0 成功，-1 写盘失败。
#[no_mangle]
pub unsafe extern "C" fn moxsh_cast_stop(sess: *mut TerminalSession) -> c_int {
    ffi_guard(|| unsafe {
        if sess.is_null() {
            return -1;
        }
        if (*sess).stop_cast().is_ok() {
            0
        } else {
            -1
        }
    })
}

/// 会话是否正在录制（1/0，空会话返回 0）。
#[no_mangle]
pub unsafe extern "C" fn moxsh_cast_recording(sess: *mut TerminalSession) -> c_int {
    ffi_guard(|| unsafe {
        if sess.is_null() {
            0
        } else if (*sess).cast_recording() {
            1
        } else {
            0
        }
    })
}

/// 回放：把字节直接喂给屏幕解析器，不写 PTY、不影响子进程。返回 0 成功。
///
/// # Safety
/// `buf` 指向至少 `len` 字节可读内存。
#[no_mangle]
pub unsafe extern "C" fn moxsh_inject_output(
    sess: *mut TerminalSession,
    buf: *const u8,
    len: usize,
) -> c_int {
    ffi_guard(|| unsafe {
        if sess.is_null() || (buf.is_null() && len > 0) {
            return -1;
        }
        let bytes = if len == 0 {
            &[][..]
        } else {
            std::slice::from_raw_parts(buf, len)
        };
        (*sess).inject_output(bytes);
        0
    })
}

// ============ M4：.mox 包 C-ABI（D15，见 moxpkg.rs 模块头规范） ============
//
// 错误码（moxpkg::MoxError::to_code）：
//   0 成功 | -1 参数非法 | -2 包不存在 | -3 manifest 坏 | -4 NotAMox
//   -5 验签失败 | -8 解压失败 | -9 IO 错误
//
// 句柄模式（照 moxsh_open_pty 的 Box::into_raw 约定）：
//   moxsh_mox_open 产出 opaque *mut MoxPackage，后续 verify/extract/list/manifest
//   复用该句柄（open 时已缓存条目表与 manifest 字节，重复调用零重扫），
//   用完必须 moxsh_mox_close 释放，否则泄漏。句柄无效一律返回 -1 / 忽略。

/// 打开 .mox 包并把句柄写入 `out_handle`。成功返回 0，失败返回负错误码。
///
/// # Safety
/// `path` 必须指向合法 NUL 结尾 UTF-8 字符串；`out_handle` 指向可写指针槽位。
#[no_mangle]
pub unsafe extern "C" fn moxsh_mox_open(
    path: *const c_char,
    out_handle: *mut *mut moxpkg::MoxPackage,
) -> c_int {
    // P3 panic 屏障：C-ABI 入口禁止 unwind（extern "C" 边界 unwind 是 UB/abort），
    // 异常折叠为 -99（MOXSH_ERR_PANIC）。
    ffi_guard_ex(
        move || unsafe { moxsh_mox_open_impl(path, out_handle) },
        MOXSH_ERR_PANIC,
    )
}

unsafe extern "C" fn moxsh_mox_open_impl(
    path: *const c_char,
    out_handle: *mut *mut moxpkg::MoxPackage,
) -> c_int {
    // SAFETY：FFI thin wrapper——契约见函数 # Safety 文档；整体即不安全上下文。
    unsafe {
        let Some(path) = read_opt_cstr(path) else {
            return -1;
        };
        if out_handle.is_null() {
            return -1;
        }
        match moxpkg::MoxPackage::open(std::path::Path::new(&path)) {
            Ok(pkg) => {
                *out_handle = Box::into_raw(Box::new(pkg));
                0
            }
            Err(e) => e.to_code(),
        }
    }
}

/// 验签（HMAC-SHA256(secret, manifest 原始字节)，复用 crypto.rs）。
/// 返回 0=通过 / -5=签名不符 / 负错误码（-4 非 .mox 等）。
///
/// # Safety
/// `handle` 必须来自 [`moxsh_mox_open`] 且未释放；`secret` 指向合法字符串。
#[no_mangle]
pub unsafe extern "C" fn moxsh_mox_verify(
    handle: *mut moxpkg::MoxPackage,
    secret: *const c_char,
) -> c_int {
    // P3 panic 屏障：C-ABI 入口禁止 unwind（extern "C" 边界 unwind 是 UB/abort），
    // 异常折叠为 -99（MOXSH_ERR_PANIC）。
    ffi_guard_ex(
        move || unsafe { moxsh_mox_verify_impl(handle, secret) },
        MOXSH_ERR_PANIC,
    )
}

unsafe extern "C" fn moxsh_mox_verify_impl(
    handle: *mut moxpkg::MoxPackage,
    secret: *const c_char,
) -> c_int {
    // SAFETY：FFI thin wrapper——契约见函数 # Safety 文档；整体即不安全上下文。
    unsafe {
        if handle.is_null() {
            return -1;
        }
        let Some(secret) = read_opt_cstr(secret) else {
            return -1;
        };
        match (*handle).verify(secret.as_bytes()) {
            Ok(true) => 0,
            Ok(false) => -5,
            Err(e) => e.to_code(),
        }
    }
}

/// Ed25519 公钥验签（推荐入口）：公钥以 64 位 hex 传入，APK 内不持有私钥/共享密钥。
/// 返回 0=通过 / -5=签名不符 / 负错误码（-4 非 .mox 等）。
///
/// # Safety
/// `handle` 必须来自 [`moxsh_mox_open`] 且未释放；`public_key_hex` 指向合法 NUL 结尾字符串。
#[no_mangle]
pub unsafe extern "C" fn moxsh_mox_verify_ed25519(
    handle: *mut moxpkg::MoxPackage,
    public_key_hex: *const c_char,
) -> c_int {
    ffi_guard_ex(
        move || unsafe { moxsh_mox_verify_ed25519_impl(handle, public_key_hex) },
        MOXSH_ERR_PANIC,
    )
}

unsafe extern "C" fn moxsh_mox_verify_ed25519_impl(
    handle: *mut moxpkg::MoxPackage,
    public_key_hex: *const c_char,
) -> c_int {
    // SAFETY：FFI thin wrapper——契约见函数 # Safety 文档。
    unsafe {
        if handle.is_null() {
            return -1;
        }
        let Some(hex) = read_opt_cstr(public_key_hex) else {
            return -1;
        };
        let Some(pk) = ed25519::public_key_from_hex(&hex) else {
            return -1;
        };
        match (*handle).verify_ed25519(&pk) {
            Ok(true) => 0,
            Ok(false) => -5,
            Err(e) => e.to_code(),
        }
    }
}

/// 解包到 `out_dir`（manifest.json / signature / payload/**，白名单外条目跳过）。
///
/// # Safety
/// `handle` 有效；`out_dir` 指向合法 NUL 结尾 UTF-8 字符串。
#[no_mangle]
pub unsafe extern "C" fn moxsh_mox_extract(
    handle: *mut moxpkg::MoxPackage,
    out_dir: *const c_char,
) -> c_int {
    // SAFETY：FFI thin wrapper——契约见函数 # Safety 文档；整体即不安全上下文。
    unsafe {
        // P3 panic 屏障：解包 = 不可信第三方 tar 解压，异常折叠为 -99。
        if handle.is_null() {
            return -1;
        }
        let handle_ref = &*handle;
        let Some(out_dir) = read_opt_cstr(out_dir) else {
            return -1;
        };
        ffi_guard(move || {
            handle_ref
                .extract_to(std::path::Path::new(&out_dir))
                .map(|_| 0)
                .unwrap_or_else(|e| e.to_code())
        })
    }
}

/// 列出包内条目到 `out_buf`（行分隔协议：每行 `name|size_bytes`）。
/// 返回所需长度（含 NUL）/ 0 缓冲不足 / 负错误码。
///
/// # Safety
/// `handle` 有效；`out_buf` 指向至少 `cap` 字节可写内存（可 null 探测长度）。
#[no_mangle]
pub unsafe extern "C" fn moxsh_mox_list(
    handle: *mut moxpkg::MoxPackage,
    out_buf: *mut c_char,
    cap: usize,
) -> c_int {
    // P3 panic 屏障：C-ABI 入口禁止 unwind（extern "C" 边界 unwind 是 UB/abort），
    // 异常折叠为 -99（MOXSH_ERR_PANIC）。
    ffi_guard_ex(
        move || unsafe { moxsh_mox_list_impl(handle, out_buf, cap) },
        MOXSH_ERR_PANIC,
    )
}

unsafe extern "C" fn moxsh_mox_list_impl(
    handle: *mut moxpkg::MoxPackage,
    out_buf: *mut c_char,
    cap: usize,
) -> c_int {
    // SAFETY：FFI thin wrapper——契约见函数 # Safety 文档；整体即不安全上下文。
    unsafe {
        if handle.is_null() {
            return -1;
        }
        let text: String = (*handle)
            .list_entries()
            .iter()
            .map(|e| format!("{}|{}\n", e.name, e.size))
            .collect();
        write_cstr_buf(out_buf, cap, text.trim_end_matches('\n'))
    }
}

/// 把 manifest.json 原文写入 `out_buf`（Kotlin 侧自行 JSON 解析，平台自带 org.json）。
///
/// # Safety
/// `handle` 有效；`out_buf` 指向至少 `cap` 字节可写内存（可 null 探测长度）。
#[no_mangle]
pub unsafe extern "C" fn moxsh_mox_manifest(
    handle: *mut moxpkg::MoxPackage,
    out_buf: *mut c_char,
    cap: usize,
) -> c_int {
    // P3 panic 屏障：C-ABI 入口禁止 unwind（extern "C" 边界 unwind 是 UB/abort），
    // 异常折叠为 -99（MOXSH_ERR_PANIC）。
    ffi_guard_ex(
        move || unsafe { moxsh_mox_manifest_impl(handle, out_buf, cap) },
        MOXSH_ERR_PANIC,
    )
}

unsafe extern "C" fn moxsh_mox_manifest_impl(
    handle: *mut moxpkg::MoxPackage,
    out_buf: *mut c_char,
    cap: usize,
) -> c_int {
    // SAFETY：FFI thin wrapper——契约见函数 # Safety 文档；整体即不安全上下文。
    unsafe {
        if handle.is_null() {
            return -1;
        }
        // open 时已保证 manifest 存在（缺失在 open 即报 NotAMox），此处 unwrap 安全；
        // 防御起见仍走 map_or 兜底空串。
        let json = (*handle)
            .manifest_json_bytes()
            .map_or_else(String::new, |b| String::from_utf8_lossy(b).into_owned());
        write_cstr_buf(out_buf, cap, &json)
    }
}

/// 释放句柄（照 moxsh_close 模式；调用后指针失效，重复释放为未定义行为）。
///
/// # Safety
/// `handle` 必须来自 [`moxsh_mox_open`] 且未被释放过。
#[no_mangle]
pub unsafe extern "C" fn moxsh_mox_close(handle: *mut moxpkg::MoxPackage) {
    // P3 panic 屏障：C-ABI 入口禁止 unwind（extern "C" 边界 unwind 是 UB/abort），
    // 异常折叠为 静默（资源回收留待进程退出）。
    ffi_guard_ex(move || unsafe { moxsh_mox_close_impl(handle) }, ())
}

unsafe extern "C" fn moxsh_mox_close_impl(handle: *mut moxpkg::MoxPackage) {
    // SAFETY：FFI thin wrapper——契约见函数 # Safety 文档；整体即不安全上下文。
    unsafe {
        if !handle.is_null() {
            drop(Box::from_raw(handle));
        }
    }
}

/// 离线回放一段 asciinema v2 `.cast` 文本，重建出的 Screen 以不透明句柄返回。
/// 句柄可复用 `moxsh_copy_cells` 读取屏幕内容；用毕必须 `moxsh_cast_replay_close`。
/// 返回 0 成功 / -1 参数非法（null / 非法 UTF-8 / 空纹理）。
///
/// # Safety
/// `text` 必须指向合法 NUL 结尾的 UTF-8 字符串；`out_screen` 指向可写指针槽位。
#[no_mangle]
pub unsafe extern "C" fn moxsh_cast_replay(
    text: *const c_char,
    out_screen: *mut *mut crate::screen::Screen,
) -> c_int {
    ffi_guard_ex(
        move || unsafe { moxsh_cast_replay_impl(text, out_screen) },
        MOXSH_ERR_PANIC,
    )
}

unsafe extern "C" fn moxsh_cast_replay_impl(
    text: *const c_char,
    out_screen: *mut *mut crate::screen::Screen,
) -> c_int {
    unsafe {
        let Some(text) = read_opt_cstr(text) else {
            return -1;
        };
        if out_screen.is_null() || text.trim().is_empty() {
            return -1;
        }
        let cast = crate::cast::Cast::parse(&text);
        if cast.events.is_empty() {
            return -1;
        }
        *out_screen = Box::into_raw(Box::new(cast.replay()));
        0
    }
}

/// 释放 `moxsh_cast_replay` 产出的 Screen 句柄。null 为幂等无操作。
///
/// # Safety
/// `screen` 必须是 `moxsh_cast_replay` 产出的有效句柄，且不得重复释放。
#[no_mangle]
pub unsafe extern "C" fn moxsh_cast_replay_close(screen: *mut crate::screen::Screen) {
    // SAFETY：契约见 # Safety；调用方保证句柄有效且只释放一次。
    unsafe {
        if !screen.is_null() {
            drop(Box::from_raw(screen));
        }
    }
}

// ============ 内核身份 C-ABI（自研 clean-room 声明） ============
// Kotlin 侧可用 moxsh_kernel_identity 读取内核身份并在设置/诊断页展示，
// 用 moxsh_kernel_has_capability 核对某能力是否已实现，避免把兼容层误当内核。

/// 把内核身份字符串写入 `out_buf`（NUL 结尾）。返回所需长度（含 NUL）/ 0 缓冲不足 / -1 参数非法。
///
/// # Safety
/// `out_buf` 可为 null 用于探测长度；非 null 时须指向至少 `cap` 字节可写内存。
#[no_mangle]
pub unsafe extern "C" fn moxsh_kernel_identity(out_buf: *mut c_char, cap: usize) -> c_int {
    ffi_guard(|| unsafe {
        let s = kernel::identity();
        let bytes = s.as_bytes();
        let need = bytes.len() + 1;
        if out_buf.is_null() {
            return need as c_int;
        }
        if cap < need {
            return 0;
        }
        std::ptr::copy_nonoverlapping(bytes.as_ptr() as *const c_char, out_buf, bytes.len());
        *out_buf.add(bytes.len()) = 0;
        need as c_int
    })
}

/// 内核是否实现某能力（1/0）。`name` 必须是 NUL 结尾的 C 字符串。
///
/// # Safety
/// `name` 指向有效 NUL 结尾字符串。
#[no_mangle]
pub unsafe extern "C" fn moxsh_kernel_has_capability(name: *const c_char) -> c_int {
    ffi_guard(|| unsafe {
        if name.is_null() {
            return 0;
        }
        let s = match std::ffi::CStr::from_ptr(name).to_str() {
            Ok(v) => v,
            Err(_) => return 0,
        };
        if kernel::has_capability(s) {
            1
        } else {
            0
        }
    })
}

// ============ 插件织物 C-ABI（MFP v1：语言无关子进程插件） ============
// 所有权约定：create 返回堆指针，调用方须用 destroy 释放（销毁时回收全部插件进程）。
// 所有 c_int 入口经 ffi_guard 屏障：内部 panic 折叠为 MOXSH_ERR_PANIC(-99)。
// 错误码：0=OK，-1=RESERVED_SLOT，-2=PERMISSION，-3=TIMEOUT，-4=FAULTED，
//         -5=BAD_MANIFEST，-6=INVALID_ARG，-7=NOT_FOUND。

/// 创建 MFP 运行时；返回堆分配指针，失败返回 null。
#[no_mangle]
pub unsafe extern "C" fn moxsh_fabric_create() -> *mut fabric::FabricRuntime {
    ffi_guard_ex(
        || Box::into_raw(Box::new(fabric::FabricRuntime::with_official_bundle())),
        std::ptr::null_mut(),
    )
}

/// 销毁 MFP 运行时并回收其全部插件进程。`rt` 为 null 时无操作。
///
/// # Safety
/// `rt` 必须是 moxsh_fabric_create 返回且尚未释放的指针，或为 null。
#[no_mangle]
pub unsafe extern "C" fn moxsh_fabric_destroy(rt: *mut fabric::FabricRuntime) {
    ffi_guard_ex(
        || unsafe {
            if !rt.is_null() {
                drop(Box::from_raw(rt));
            }
        },
        (),
    );
}

/// 注册 plugin.json（v1/v2）。仅校验与登记，不启动进程；用 enable 启动。
/// 保留 id 前缀 `market.` / `kernel.` 返回 -1，清单非法返回 -5。
///
/// # Safety
/// `rt` 非 null；`manifest_json` 为 NUL 结尾 UTF-8 字符串或 null。
#[no_mangle]
pub unsafe extern "C" fn moxsh_fabric_register_manifest(
    rt: *mut fabric::FabricRuntime,
    manifest_json: *const c_char,
) -> c_int {
    ffi_guard(|| unsafe {
        if rt.is_null() {
            return fabric::FABRIC_ERR_INVALID_ARG;
        }
        let json = match read_opt_cstr(manifest_json) {
            Some(s) => s,
            None => return fabric::FABRIC_ERR_INVALID_ARG,
        };
        match (*rt).register_manifest_json(&json) {
            Ok(()) => fabric::FABRIC_OK,
            Err(e) => fabric::error_code(&e),
        }
    })
}

/// 启动插件进程、5s 握手、注册全部 contributes（可逆）。
///
/// # Safety
/// `rt` / `plugin_id` 非 null；`plugin_id` 为 NUL 结尾 UTF-8 字符串。
#[no_mangle]
pub unsafe extern "C" fn moxsh_fabric_enable(
    rt: *mut fabric::FabricRuntime,
    plugin_id: *const c_char,
) -> c_int {
    ffi_guard(|| unsafe {
        if rt.is_null() {
            return fabric::FABRIC_ERR_INVALID_ARG;
        }
        let id = match read_opt_cstr(plugin_id) {
            Some(s) => s,
            None => return fabric::FABRIC_ERR_INVALID_ARG,
        };
        match (*rt).enable(&id) {
            Ok(()) => fabric::FABRIC_OK,
            Err(e) => fabric::error_code(&e),
        }
    })
}

/// 禁用插件：逆序撤销其全部贡献、恢复前任、回收进程。保留插槽返回 -1。
///
/// # Safety
/// `rt` / `plugin_id` 非 null；`plugin_id` 为 NUL 结尾 UTF-8 字符串。
#[no_mangle]
pub unsafe extern "C" fn moxsh_fabric_disable(
    rt: *mut fabric::FabricRuntime,
    plugin_id: *const c_char,
) -> c_int {
    ffi_guard(|| unsafe {
        if rt.is_null() {
            return fabric::FABRIC_ERR_INVALID_ARG;
        }
        let id = match read_opt_cstr(plugin_id) {
            Some(s) => s,
            None => return fabric::FABRIC_ERR_INVALID_ARG,
        };
        match (*rt).disable(&id) {
            Ok(_) => fabric::FABRIC_OK,
            Err(e) => fabric::error_code(&e),
        }
    })
}

/// 调用插件注册的方法（如 ping / tool/call）；结果 JSON 写入 out_buf。
/// `params_json` 可为 null（无参数）；out_buf 可为 null 用于探测长度。
///
/// # Safety
/// `rt` / `plugin_id` / `method` 非 null 且为 NUL 结尾 UTF-8 字符串；
/// `out_buf` 可为 null，否则须指向至少 cap 字节可写内存。
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub unsafe extern "C" fn moxsh_fabric_invoke(
    rt: *mut fabric::FabricRuntime,
    plugin_id: *const c_char,
    method: *const c_char,
    params_json: *const c_char,
    out_buf: *mut c_char,
    cap: usize,
) -> c_int {
    ffi_guard(|| unsafe {
        if rt.is_null() {
            return fabric::FABRIC_ERR_INVALID_ARG;
        }
        let id = match read_opt_cstr(plugin_id) {
            Some(s) => s,
            None => return fabric::FABRIC_ERR_INVALID_ARG,
        };
        let method = match read_opt_cstr(method) {
            Some(s) => s,
            None => return fabric::FABRIC_ERR_INVALID_ARG,
        };
        let params = if params_json.is_null() {
            None
        } else {
            match read_opt_cstr(params_json) {
                Some(s) => match fabric::JsonValue::parse(&s) {
                    Ok(v) => Some(v),
                    Err(_) => return fabric::FABRIC_ERR_INVALID_ARG,
                },
                None => return fabric::FABRIC_ERR_INVALID_ARG,
            }
        };
        match (*rt).invoke(&id, &method, params) {
            Ok(v) => write_cstr_buf(out_buf, cap, &v.to_string()),
            Err(e) => fabric::error_code(&e),
        }
    })
}

/// 列出当前所有能力插槽（稳定顺序 JSON 数组）写入 out_buf。
///
/// # Safety
/// `rt` 非 null；`out_buf` 可为 null 用于探测长度，否则须指向至少 cap 字节可写内存。
#[no_mangle]
pub unsafe extern "C" fn moxsh_fabric_list_slots(
    rt: *mut fabric::FabricRuntime,
    out_buf: *mut c_char,
    cap: usize,
) -> c_int {
    ffi_guard(|| unsafe {
        if rt.is_null() {
            return fabric::FABRIC_ERR_INVALID_ARG;
        }
        let json = (*rt).list_slots().to_string();
        let bytes = json.as_bytes();
        let need = bytes.len() + 1;
        if out_buf.is_null() {
            return need as c_int;
        }
        if cap < need {
            return 0;
        }
        std::ptr::copy_nonoverlapping(bytes.as_ptr() as *const c_char, out_buf, bytes.len());
        *out_buf.add(bytes.len()) = 0;
        need as c_int
    })
}

/// 解析插槽当前 owner（"bundle.official" 或第三方插件 id）写入 out_buf；无实现写空串。
///
/// # Safety
/// `rt` / `slot_key` 非 null NUL 结尾 UTF-8；`out_buf` 可 null 探测长度，否则至少 cap 字节。
#[no_mangle]
pub unsafe extern "C" fn moxsh_fabric_resolve_slot(
    rt: *mut fabric::FabricRuntime,
    slot_key: *const c_char,
    out_buf: *mut c_char,
    cap: usize,
) -> c_int {
    ffi_guard(|| unsafe {
        if rt.is_null() {
            return fabric::FABRIC_ERR_INVALID_ARG;
        }
        let key = match read_opt_cstr(slot_key) {
            Some(s) => s,
            None => return fabric::FABRIC_ERR_INVALID_ARG,
        };
        let owner = (*rt).slot_owner(&key).unwrap_or_default();
        let bytes = owner.as_bytes();
        let need = bytes.len() + 1;
        if out_buf.is_null() {
            return need as c_int;
        }
        if cap < need {
            return 0;
        }
        std::ptr::copy_nonoverlapping(bytes.as_ptr() as *const c_char, out_buf, bytes.len());
        *out_buf.add(bytes.len()) = 0;
        need as c_int
    })
}

/// 按插槽调用当前生效 provider（官方默认返回 `{official:true,...}`，第三方转发到进程）。
/// 结果 JSON 写入 out_buf；语义与 moxsh_fabric_invoke 相同（缓冲探测/倍增）。
///
/// # Safety
/// 同 moxsh_fabric_invoke，另 `slot_key` 非 null NUL 结尾 UTF-8。
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub unsafe extern "C" fn moxsh_fabric_invoke_slot(
    rt: *mut fabric::FabricRuntime,
    slot_key: *const c_char,
    method: *const c_char,
    params_json: *const c_char,
    out_buf: *mut c_char,
    cap: usize,
) -> c_int {
    ffi_guard(|| unsafe {
        if rt.is_null() {
            return fabric::FABRIC_ERR_INVALID_ARG;
        }
        let key = match read_opt_cstr(slot_key) {
            Some(s) => s,
            None => return fabric::FABRIC_ERR_INVALID_ARG,
        };
        let method = match read_opt_cstr(method) {
            Some(s) => s,
            None => return fabric::FABRIC_ERR_INVALID_ARG,
        };
        let params = if params_json.is_null() {
            None
        } else {
            match read_opt_cstr(params_json) {
                Some(s) => match fabric::JsonValue::parse(&s) {
                    Ok(v) => Some(v),
                    Err(_) => return fabric::FABRIC_ERR_INVALID_ARG,
                },
                None => return fabric::FABRIC_ERR_INVALID_ARG,
            }
        };
        match (*rt).invoke_slot(&key, &method, params) {
            Ok(v) => write_cstr_buf(out_buf, cap, &v.to_string()),
            Err(e) => fabric::error_code(&e),
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::ffi::{CStr, CString};

    /// P0 回归：moxsh_resize 必须像 moxsh_open_pty 一样钳制尺寸。
    /// rows=0 在 Screen::resize 里触发 `rows - 1` 下溢（debug panic 被 ffi_guard
    /// 吞成 -99），修复后应钳制到 >=1 并返回 0。
    #[test]
    fn resize_zero_rows_is_clamped() {
        let cmd = CString::new("/usr/bin/true").unwrap();
        unsafe {
            let sess = moxsh_open_pty(cmd.as_ptr(), 80, 24);
            assert!(!sess.is_null(), "spawn 应成功");
            assert_eq!(moxsh_resize(sess, 80, 0), 0, "rows=0 必须钳制而非 panic");
            assert!(moxsh_screen_rows(sess) >= 1);
            assert_eq!(moxsh_screen_cols(sess), 80);
            moxsh_close(sess);
        }
    }

    /// 离线 cast 回放 C-ABI：产出的 Screen 句柄可复用 copy_cells 读内容。
    #[test]
    fn cast_replay_ffi_returns_readable_screen() {
        let mut w = crate::cast::CastWriter::new(20, 3);
        w.record_output(b"hi");
        let text = CString::new(w.to_cast()).unwrap();
        unsafe {
            let mut out: *mut crate::screen::Screen = std::ptr::null_mut();
            assert_eq!(moxsh_cast_replay(text.as_ptr(), &mut out), 0);
            assert!(!out.is_null());
            assert_eq!((*out).cols, 20);
            moxsh_cast_replay_close(out);
        }
        // 空文本必须拒绝，不产出句柄。
        let empty = CString::new("").unwrap();
        unsafe {
            let mut out: *mut crate::screen::Screen = std::ptr::null_mut();
            assert_eq!(moxsh_cast_replay(empty.as_ptr(), &mut out), -1);
            assert!(out.is_null());
        }
    }

    /// P0 回归：负尺寸经 `as u32` 变天文数字（OOM abort）。修复后钳制到上限。
    #[test]
    fn resize_negative_dims_are_clamped() {
        let cmd = CString::new("/usr/bin/true").unwrap();
        unsafe {
            let sess = moxsh_open_pty(cmd.as_ptr(), 80, 24);
            assert!(!sess.is_null());
            assert_eq!(moxsh_resize(sess, -1, -1), 0);
            assert!(moxsh_screen_cols(sess) <= 500);
            assert!(moxsh_screen_rows(sess) <= 200);
            moxsh_close(sess);
        }
    }

    /// 内核身份 C-ABI：探测长度 → 分配 → 读出 → 以 NUL 结尾。
    #[test]
    fn kernel_identity_ffi_roundtrip() {
        unsafe {
            let need = moxsh_kernel_identity(std::ptr::null_mut(), 0);
            assert!(need > 1, "探测长度应 > 1，实际 {need}");
            let mut buf = vec![0u8; need as usize];
            let n = moxsh_kernel_identity(buf.as_mut_ptr() as *mut c_char, buf.len());
            assert_eq!(n, need);
            let s = std::ffi::CStr::from_ptr(buf.as_ptr() as *const c_char)
                .to_str()
                .unwrap();
            assert!(s.contains("moxsh-clean-room"), "身份应声明自研: {s}");
            assert!(
                s.contains("no termux terminal-emulator code"),
                "应声明不衍生 Termux 终端内核: {s}"
            );
            // 缓冲不足返回 0，不越界写。
            let mut small = vec![0u8; 4];
            assert_eq!(
                moxsh_kernel_identity(small.as_mut_ptr() as *mut c_char, small.len()),
                0
            );
        }
    }

    /// 能力查询 C-ABI：已实现返回 1、未知返回 0、null 安全。
    #[test]
    fn kernel_capability_ffi() {
        let vt = CString::new("vt100-ansi-xterm").unwrap();
        let bogus = CString::new("not-a-capability").unwrap();
        unsafe {
            assert_eq!(moxsh_kernel_has_capability(vt.as_ptr()), 1);
            assert_eq!(moxsh_kernel_has_capability(bogus.as_ptr()), 0);
            assert_eq!(moxsh_kernel_has_capability(std::ptr::null()), 0);
        }
    }

    /// MFP v1 C-ABI：create / null 安全 / 注册校验 / list_slots 探测 / destroy。
    #[test]
    fn fabric_cabi_lifecycle_and_null_safety() {
        unsafe {
            // 所有 C-ABI 入口都必须吞掉 null 而不 panic。
            assert_eq!(
                moxsh_fabric_register_manifest(std::ptr::null_mut(), std::ptr::null()),
                fabric::FABRIC_ERR_INVALID_ARG
            );
            assert_eq!(
                moxsh_fabric_enable(std::ptr::null_mut(), std::ptr::null()),
                fabric::FABRIC_ERR_INVALID_ARG
            );
            assert_eq!(
                moxsh_fabric_disable(std::ptr::null_mut(), std::ptr::null()),
                fabric::FABRIC_ERR_INVALID_ARG
            );
            assert_eq!(
                moxsh_fabric_invoke(
                    std::ptr::null_mut(),
                    std::ptr::null(),
                    std::ptr::null(),
                    std::ptr::null(),
                    std::ptr::null_mut(),
                    0
                ),
                fabric::FABRIC_ERR_INVALID_ARG
            );
            assert_eq!(
                moxsh_fabric_list_slots(std::ptr::null_mut(), std::ptr::null_mut(), 0),
                fabric::FABRIC_ERR_INVALID_ARG
            );
            moxsh_fabric_destroy(std::ptr::null_mut());

            let rt = moxsh_fabric_create();
            assert!(!rt.is_null());
            let reserved = CString::new(
                r#"{"id":"market.official","name":"x","version":"1","type":"plugin"}"#,
            )
            .unwrap();
            assert_eq!(
                moxsh_fabric_register_manifest(rt, reserved.as_ptr()),
                fabric::FABRIC_ERR_RESERVED_SLOT
            );
            let bad = CString::new("not-json").unwrap();
            assert_eq!(
                moxsh_fabric_register_manifest(rt, bad.as_ptr()),
                fabric::FABRIC_ERR_BAD_MANIFEST
            );
            assert_eq!(
                moxsh_fabric_register_manifest(rt, std::ptr::null()),
                fabric::FABRIC_ERR_INVALID_ARG
            );
            let good = CString::new(
                r#"{"id":"p","name":"x","version":"1","type":"plugin","contributes":[{"type":"theme","name":"glass"}]}"#,
            )
            .unwrap();
            assert_eq!(
                moxsh_fabric_register_manifest(rt, good.as_ptr()),
                fabric::FABRIC_OK
            );

            // 探测长度 → 分配 → 读出 → NUL 结尾校验 → 缓冲不足返回 0。
            let need = moxsh_fabric_list_slots(rt, std::ptr::null_mut(), 0);
            assert!(need > 1);
            let mut buf = vec![0u8; need as usize];
            assert_eq!(
                moxsh_fabric_list_slots(rt, buf.as_mut_ptr() as *mut c_char, buf.len()),
                need
            );
            let text = std::ffi::CStr::from_ptr(buf.as_ptr() as *const c_char)
                .to_str()
                .unwrap();
            assert!(text.starts_with('[') && text.ends_with(']'), "{text}");
            // 生产 create 预装官方默认 bundle；仅 register 未 enable 时不会有第三方 owner。
            assert!(text.contains("bundle.official"), "应含官方默认 bundle");
            assert!(
                !text.contains("\"owner\":\"third\""),
                "未 enable 不应出现第三方 owner"
            );
            // 新增：resolve_slot / invoke_slot 新 C-ABI 的 null 安全与官方默认路由。
            let rk = CString::new("renderer:gpu").unwrap();
            let rbuf = [0u8; 64];
            let rneed = moxsh_fabric_resolve_slot(rt, rk.as_ptr(), std::ptr::null_mut(), 0);
            assert!(rneed > 0, "renderer:gpu 应有官方 owner");
            let mut rbuf = rbuf;
            moxsh_fabric_resolve_slot(
                rt,
                rk.as_ptr(),
                rbuf.as_mut_ptr() as *mut c_char,
                rbuf.len(),
            );
            assert_eq!(
                CStr::from_ptr(rbuf.as_ptr() as *const c_char)
                    .to_str()
                    .unwrap(),
                fabric::OFFICIAL_BUNDLE_OWNER
            );
            let im = CString::new("run").unwrap();
            let ibuf = [0u8; 256];
            let mut ibuf = ibuf;
            let ineed = moxsh_fabric_invoke_slot(
                rt,
                rk.as_ptr(),
                im.as_ptr(),
                std::ptr::null(),
                ibuf.as_mut_ptr() as *mut c_char,
                ibuf.len(),
            );
            assert!(ineed > 0);
            assert!(CStr::from_ptr(ibuf.as_ptr() as *const c_char)
                .to_str()
                .unwrap()
                .contains("\"official\":true"));
            let mut tiny = vec![0u8; 2];
            assert_eq!(
                moxsh_fabric_list_slots(rt, tiny.as_mut_ptr() as *mut c_char, tiny.len()),
                0
            );

            // 未启用的插件 invoke → FAULTED（-4），且不 panic。
            let pid = CString::new("missing").unwrap();
            let method = CString::new("ping").unwrap();
            assert_eq!(
                moxsh_fabric_invoke(
                    rt,
                    pid.as_ptr(),
                    method.as_ptr(),
                    std::ptr::null(),
                    std::ptr::null_mut(),
                    0
                ),
                fabric::FABRIC_ERR_FAULTED
            );
            moxsh_fabric_destroy(rt);
        }
    }
}
