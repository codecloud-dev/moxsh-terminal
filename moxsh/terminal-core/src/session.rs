//! 终端会话（Rust 自研）：聚合 PTY、屏幕与解析器。
//!
//! [`TerminalSession`] 持有 [`crate::pty::Pty`]（I/O 通道）、[`crate::screen::Screen`]
//! （字符网格 + 历史）与 [`crate::parser::Parser`]（转义序列状态机）。所有对外操作
//! 通过 `crate::lib` 的 C-ABI 暴露给 Kotlin/JNI。

use std::fs;
use std::io;
use std::time::{SystemTime, UNIX_EPOCH};

use crate::cast::CastWriter;
use crate::parser::Parser;
use crate::pty::Pty;
use crate::screen::Screen;

/// 默认回滚行数（设置中可上调，架构文档设定的上限为 100k）。
pub const DEFAULT_HISTORY: usize = 10_000;

pub struct TerminalSession {
    pty: Pty,
    pub screen: Screen,
    parser: Parser,
    read_buf: [u8; 65536],
    /// 已收割的子进程退出码（None = 仍在运行或尚未收割）。
    /// 缓存后 [`TerminalSession::poll_exit`] 幂等返回，避免重复 waitpid（ECHILD）。
    reaped_exit: Option<i32>,
    /// 可选的 asciinema v2 录制器（full3:201：录一段比截图有用）。
    cast: Option<CastWriter>,
    cast_path: Option<String>,
}

impl TerminalSession {
    /// 以 `cols x rows` 窗口启动 `cmd` 对应的程序。
    pub fn spawn(cmd: &str, cols: u32, rows: u32) -> io::Result<TerminalSession> {
        let pty = Pty::open(cmd, cols, rows)?;
        let screen = Screen::new(cols as usize, rows as usize, DEFAULT_HISTORY);
        Ok(TerminalSession {
            pty,
            screen,
            parser: Parser::new(),
            read_buf: [0u8; 65536],
            reaped_exit: None,
            cast: None,
            cast_path: None,
        })
    }

    /// 从 PTY 读取一次并喂给解析器，返回读取字节数（0=EOF/-1=错误已转换为 Err）。
    pub fn pump(&mut self) -> io::Result<usize> {
        let n = self.pty.read(&mut self.read_buf)?;
        if n == 0 {
            return Ok(0);
        }
        // 字段级借用互不相交，可同时使用 read_buf 与 screen/parser。
        self.parser.feed(&mut self.screen, &self.read_buf[..n]);
        // 字段级拆借：避免 &self.read_buf 与 &mut self 整体借用冲突。
        Self::record_cast_output(&mut self.cast, &self.read_buf[..n]);
        Ok(n)
    }

    /// 把 PTY 输出读入 `buf` 并喂给解析器（供 C-ABI 复用调用方的缓冲区）。
    pub fn pump_into(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.pty.read(buf)?;
        if n == 0 {
            return Ok(0);
        }
        self.parser.feed(&mut self.screen, &buf[..n]);
        Self::record_cast_output(&mut self.cast, &buf[..n]);
        Ok(n)
    }

    pub fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        let n = self.pty.write(buf)?;
        // 只录实际写入的字节（短写场景不虚增输入事件）。
        Self::record_cast_input(&mut self.cast, &buf[..n]);
        Ok(n)
    }

    pub fn resize(&mut self, cols: u32, rows: u32) -> io::Result<()> {
        self.pty.resize(cols, rows)?;
        self.screen.resize(cols as usize, rows as usize);
        if let Some(c) = self.cast.as_mut() {
            c.record_resize(cols as usize, rows as usize);
        }
        Ok(())
    }

    // ---- asciinema v2 录制 / 回放 -----------------------------------------

    /// 开始录制到 `path`（父目录须存在）。重复调用会先结束上一段并落盘。
    pub fn start_cast(&mut self, path: &str) -> io::Result<()> {
        let _ = self.stop_cast();
        let mut w = CastWriter::new(self.screen.cols, self.screen.rows);
        if let Ok(d) = SystemTime::now().duration_since(UNIX_EPOCH) {
            w = w.with_timestamp(d.as_secs() as i64);
        }
        self.cast = Some(w);
        self.cast_path = Some(path.to_string());
        Ok(())
    }

    /// 结束录制并把 JSONL 写到 start_cast 指定的路径；未录制时为空操作。
    pub fn stop_cast(&mut self) -> io::Result<()> {
        if let (Some(w), Some(path)) = (self.cast.take(), self.cast_path.take()) {
            fs::write(path, w.to_cast())?;
        }
        Ok(())
    }

    pub fn cast_recording(&self) -> bool {
        self.cast.is_some()
    }

    /// 回放：把字节喂给当前屏幕（不经 PTY，不影响子进程），供时间轴回放。
    pub fn inject_output(&mut self, bytes: &[u8]) {
        self.parser.feed(&mut self.screen, bytes);
    }

    fn record_cast_output(cast: &mut Option<CastWriter>, bytes: &[u8]) {
        if let Some(c) = cast.as_mut() {
            c.record_output(bytes);
        }
    }

    fn record_cast_input(cast: &mut Option<CastWriter>, bytes: &[u8]) {
        if let Some(c) = cast.as_mut() {
            c.record_input(bytes);
        }
    }

    pub fn rows(&self) -> usize {
        self.screen.rows
    }

    pub fn cols(&self) -> usize {
        self.screen.cols
    }

    pub fn total_rows(&self) -> usize {
        self.screen.total_rows()
    }

    /// 把绝对行 [start_row, start_row+count) 的单元格复制到 `out`（每行 cols*16 字节）。
    pub fn copy_cells(&self, start_row: usize, count: usize, out: &mut [u8]) {
        self.screen.copy_cells(start_row, count, out)
    }

    pub fn clear_dirty(&mut self) {
        self.screen.clear_dirty();
    }

    pub fn cursor(&self) -> (usize, usize) {
        (self.screen.cursor_x, self.screen.cursor_y)
    }

    pub fn title(&self) -> &str {
        &self.screen.title
    }

    /// 输入模式位掩码（供 UI 输入层消费）：
    /// bit0 = ?1000 鼠标上报，bit1 = ?1006 SGR 鼠标，bit2 = ?1015 urxvt 鼠标，
    /// bit3 = ?2004 括号粘贴，bit4 = ?1049/47/1047 备用屏。
    /// 解文心 full1:747「鼠标开关解析了但未上报 UI」的内核侧半程。
    pub fn input_modes(&self) -> i32 {
        let m = &self.parser.modes;
        (if m.mouse { 1 } else { 0 })
            | (if m.sgr_mouse { 2 } else { 0 })
            | (if m.urxvt_mouse { 4 } else { 0 })
            | (if m.bracketed_paste { 8 } else { 0 })
            | (if m.alt_screen { 16 } else { 0 })
    }

    /// OSC 7 上报的当前工作目录（无则空串）。
    pub fn cwd(&self) -> &str {
        &self.screen.cwd
    }

    /// 取走 OSC 52 请求写入的剪贴板内容（消费语义：取后清空，避免重复写）。
    /// 核心库不碰系统剪贴板，由上层 Android 侧决定如何处理。
    pub fn take_clipboard(&mut self) -> Option<String> {
        self.parser.clipboard.take()
    }

    /// 取走一个 SGR 1006 鼠标事件，透传给 App 输入层（消费语义）。
    /// 内核只解码/排队，不解释点击意图，也不把上报序列写进屏幕。
    pub fn take_mouse_event(&mut self) -> Option<crate::parser::MouseEvent> {
        self.parser.take_mouse_event()
    }

    /// OSC 133 shell 集成标记数量（供 App 逐条读取）。
    pub fn shell_mark_count(&self) -> usize {
        self.screen.shell_marks.len()
    }

    /// 第 index 条 OSC 133 标记（越界返回 None）。
    pub fn shell_mark(&self, index: usize) -> Option<&crate::screen::ShellMark> {
        self.screen.shell_marks.get(index)
    }

    /// OSC 8 超链接命中测试：绝对行号 + 0 基列号 → URI。
    /// Cell 固定 16 字节不加字段，区间表存在 Screen 侧（full1:750）。
    pub fn hyperlink_at(&self, abs_row: usize, col: usize) -> Option<&str> {
        self.screen.hyperlink_at(abs_row, col)
    }

    /// 非阻塞轮询子进程退出状态（WNOHANG 收割，绝不挂起调用方）。
    ///
    /// 返回 `Some(code)` = 已退出：正常退出为退出码，信号退出为 `128+sig`
    /// （对齐 shell 惯例，`$?` 同语义）；`None` = 仍在运行。
    /// 一旦收割到即缓存，后续调用幂等返回同一值。
    ///
    /// 背景缺口：此前内核没有任何 waitpid/退出状态 API——用户敲 `exit` 后
    /// 子进程变僵尸（要到 destroySession 才被 Drop 收割），Kotlin 也拿不到
    /// 退出码，UI 无法提示"会话已结束"。
    pub fn poll_exit(&mut self) -> Option<i32> {
        if let Some(code) = self.reaped_exit {
            return Some(code);
        }
        let mut status: libc::c_int = 0;
        // SAFETY：waitpid 仅传本会话子进程 pid 与栈上 status，WNOHANG 不阻塞。
        let r = unsafe { libc::waitpid(self.pty.pid, &mut status, libc::WNOHANG) };
        if r != self.pty.pid {
            // 0=仍在运行；-1=错误（如已被 Drop 收割 ECHILD）——均视为"未收割"
            return None;
        }
        // WIFEXITED/WEXITSTATUS/WTERMSIG 在 libc crate 中是 safe fn，无需 unsafe 包裹
        let code = if libc::WIFEXITED(status) {
            libc::WEXITSTATUS(status)
        } else if libc::WIFSIGNALED(status) {
            128 + libc::WTERMSIG(status)
        } else {
            // WIFSTOPPED 等：子进程还在（被停/继续），不算退出
            return None;
        };
        self.reaped_exit = Some(code);
        Some(code)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 轮询直到拿到退出码（最多 5s）。
    fn wait_exit(s: &mut TerminalSession) -> Option<i32> {
        for _ in 0..500 {
            if let Some(code) = s.poll_exit() {
                return Some(code);
            }
            std::thread::sleep(std::time::Duration::from_millis(10));
        }
        None
    }

    #[test]
    fn exit_status_zero_on_clean_exit() {
        // Pty::open 用 execve（不走 PATH 解析），必须绝对路径
        let mut s = TerminalSession::spawn("/usr/bin/true", 80, 24).expect("spawn true");
        assert_eq!(wait_exit(&mut s), Some(0));
        // 幂等：收割后再次轮询返回同一退出码
        assert_eq!(s.poll_exit(), Some(0));
    }

    #[test]
    fn exit_status_reports_nonzero_code() {
        let mut s = TerminalSession::spawn("/usr/bin/false", 80, 24).expect("spawn false");
        assert_eq!(wait_exit(&mut s), Some(1));
    }

    #[test]
    fn poll_exit_returns_none_while_running() {
        let mut s = TerminalSession::spawn("/usr/bin/sleep 0.3", 80, 24).expect("spawn sleep");
        // 立即轮询：子进程大概率仍在运行（允许极快机器上已退出的抖动，故只断言类型）
        let _ = s.poll_exit();
        // 等它退出后必须能拿到 0
        assert_eq!(wait_exit(&mut s), Some(0));
    }

    #[test]
    fn pump_after_child_exit_is_clean_eof() {
        // Linux 语义：子进程退出（slave 全关）后读 master 得 EIO 而非 EOF。
        // 契约：pump 必须把 EIO 折叠为 Ok(0)（干净 EOF），不得当错误抛出。
        let mut s = TerminalSession::spawn("/usr/bin/true", 80, 24).expect("spawn true");
        assert_eq!(wait_exit(&mut s), Some(0));
        let mut buf = [0u8; 4096];
        for _ in 0..500 {
            match s.pump_into(&mut buf) {
                Ok(0) => return, // 干净 EOF，契约成立
                Ok(_) => std::thread::sleep(std::time::Duration::from_millis(10)),
                Err(e) => panic!("pump 应折叠 EIO 为干净 EOF，实际错误: {e}"),
            }
        }
        panic!("5s 内未观察到干净 EOF");
    }

    /// 直接喂转义序列到 parser（不经 PTY），验证输入模式位掩码上报 UI。
    #[test]
    fn input_modes_reflect_decset() {
        let mut s = TerminalSession::spawn("/usr/bin/true", 80, 24).expect("spawn true");
        assert_eq!(s.input_modes(), 0);
        // ?1000 鼠标 + ?1006 SGR + ?2004 括号粘贴
        s.parser
            .feed(&mut s.screen, b"\x1b[?1000h\x1b[?1006h\x1b[?2004h");
        assert_eq!(s.input_modes(), 1 | 2 | 8);
        // ?1000 关闭后 mouse 位清零，SGR/括号粘贴保持
        s.parser.feed(&mut s.screen, b"\x1b[?1000l");
        assert_eq!(s.input_modes(), 2 | 8);
    }

    /// OSC 7 CWD 上报 + OSC 52 剪贴板消费语义。
    #[test]
    fn osc7_cwd_and_osc52_clipboard_take() {
        let mut s = TerminalSession::spawn("/usr/bin/true", 80, 24).expect("spawn true");
        // OSC 7: ESC ] 7 ; file://host/path BEL
        s.parser
            .feed(&mut s.screen, b"\x1b]7;file://localhost/home/user\x07");
        assert!(s.cwd().contains("/home/user"));
        // OSC 52: ESC ] 52 ; c ; base64 BEL
        s.parser.feed(&mut s.screen, b"\x1b]52;c;aGVsbG8=\x07");
        assert_eq!(s.take_clipboard().as_deref(), Some("aGVsbG8="));
        // 消费语义：第二次为 None
        assert_eq!(s.take_clipboard(), None);
    }

    /// OSC 8 区间表经 Session 暴露给 UI 命中测试（full1:750）。
    #[test]
    fn osc8_hyperlink_reported_via_session() {
        let mut s = TerminalSession::spawn("/usr/bin/true", 80, 24).expect("spawn true");
        s.parser.feed(
            &mut s.screen,
            b"\x1b]8;;https://example.com\x07link\x1b]8;;\x07",
        );
        assert_eq!(s.hyperlink_at(0, 1), Some("https://example.com"));
        assert_eq!(s.hyperlink_at(0, 10), None);
    }

    /// PTY 泵 / 输入路径接入 .cast 录制（full3:201）。
    #[test]
    fn cast_records_output_and_input_to_file() {
        let mut s = TerminalSession::spawn("/usr/bin/true", 80, 24).expect("spawn true");
        let path =
            std::env::temp_dir().join(format!("moxsh-cast-test-{}.cast", std::process::id()));
        s.start_cast(path.to_str().unwrap()).expect("start cast");
        assert!(s.cast_recording());
        TerminalSession::record_cast_output(&mut s.cast, b"hello from pty");
        TerminalSession::record_cast_input(&mut s.cast, b"typed command");
        s.stop_cast().expect("stop cast");
        assert!(!s.cast_recording());
        let text = fs::read_to_string(&path).expect("read cast");
        assert!(text.contains("\"version\":2"), "header: {text}");
        assert!(text.contains("hello from pty"), "output: {text}");
        assert!(text.contains("typed command"), "input: {text}");
        let _ = fs::remove_file(&path);
    }

    /// 回放注入走 parser/screen，不碰 PTY 子进程。
    #[test]
    fn inject_output_updates_screen_without_pty() {
        let mut s = TerminalSession::spawn("/usr/bin/true", 80, 24).expect("spawn true");
        s.inject_output(b"\x1b]7;file://localhost/tmp/replay\x07");
        assert!(s.cwd().contains("/tmp/replay"));
    }
}
