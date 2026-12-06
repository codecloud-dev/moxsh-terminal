//! VT100/ANSI/xterm 转义序列解析器（Rust 自研，clean-room）。
//!
//! 一个紧凑但覆盖日常使用的状态机：处理可打印字符、C0 控制符、ESC 序列、
//! CSI（光标/擦除/SGR/滚动）、OSC（标题）。解析结果直接作用于 [`crate::screen::Screen`]。

use crate::screen::{Screen, ATTR_INVERSE};

#[derive(Debug, Clone, Copy, PartialEq)]
enum State {
    Ground,
    Escape,
    CsiEntry,
    CsiParam,
    OscString,
    /// OSC 以 ST（ESC \\）结束时，等待第二字节 `\`。
    OscEscape,
    Charset,
}

/// 终端私有模式状态（DECSET / DECRST）。
///
/// 2026-11-11 审计修复：旧解析器遇到 `?2004` / `?1006` / `?1000` 一律静默丢弃，
/// 上层输入层根本拿不到「程序要求括号粘贴 / SGR 鼠标上报」的信号。这里把状态
/// 显式记录并暴露；渲染/输入层按需消费（当前 App 输入层尚未全部接入，属已知差距）。
#[derive(Debug, Clone, Default, PartialEq)]
pub struct Modes {
    /// ?1000 / ?1002 / ?1003：鼠标事件上报。
    pub mouse: bool,
    /// ?1006：SGR 扩展鼠标坐标编码。
    pub sgr_mouse: bool,
    /// ?1015：urxvt 鼠标编码。
    pub urxvt_mouse: bool,
    /// ?2004：括号粘贴（paste 应用 \x1b[200~ / \x1b[201~ 包裹）。
    pub bracketed_paste: bool,
    /// ?1049 / ?47 / ?1047：备用屏。
    pub alt_screen: bool,
}

pub struct Parser {
    state: State,
    params: Vec<u32>,
    cur_param: u32,
    osc_buf: String,
    /// 是否处于 G0 图形字符集（line-drawing）。
    g1_graphic: bool,
    /// UTF-8 多字节累积缓冲（用于把跨字节序列合成一个码点）。
    utf8: Vec<u8>,
    /// 当前 CSI 是否为私有模式（`?` 前缀）。
    private: bool,
    /// 已解析的私有模式状态，供输入/渲染层消费。
    pub modes: Modes,
    /// OSC 52 请求写入剪贴板的 base64 原文（不含 `c;` 选择子）。
    /// 核心库不碰系统剪贴板（无平台权限、也不该有），由上层解码后决定如何处理。
    pub clipboard: Option<String>,
    /// OSC 8 当前活动超链接 URI（空=无）。`8;params;uri` 开始、`8;;` 结束。
    active_hyperlink: Option<String>,
    /// 当前 CSI 是否是 SGR 1006 鼠标上报（`CSI < Cb;Cx;Cy M/m`）。
    /// 这类序列是**到达的鼠标事件**，不得作用于屏幕（旧实现把 `M` 当滚动、
    /// 参数当文本打印），只解码入队并透传给 App。
    mouse_report: bool,
    /// 已从 PTY 输出解析出的鼠标事件队列（App 侧取走消费）。
    mouse_events: Vec<MouseEvent>,
}

impl Default for Parser {
    fn default() -> Self {
        Self::new()
    }
}

impl Parser {
    pub fn new() -> Parser {
        Parser {
            state: State::Ground,
            params: Vec::new(),
            cur_param: 0,
            osc_buf: String::new(),
            g1_graphic: false,
            utf8: Vec::new(),
            private: false,
            modes: Modes::default(),
            clipboard: None,
            active_hyperlink: None,
            mouse_report: false,
            mouse_events: Vec::new(),
        }
    }

    pub fn feed(&mut self, screen: &mut Screen, bytes: &[u8]) {
        for &b in bytes {
            self.step(screen, b);
        }
    }

    fn push_param(&mut self) {
        // P1 修复：参数个数上限 32（VT 兼容上限），超出丢弃——防 `ESC[;;;;...` 把
        // params Vec 撑到无界（每字节 4B 内存）。
        if self.params.len() < 32 {
            self.params.push(self.cur_param);
        }
        self.cur_param = 0;
    }

    fn step(&mut self, screen: &mut Screen, b: u8) {
        match self.state {
            State::Ground => self.ground(screen, b),
            State::Escape => self.escape(screen, b),
            State::CsiEntry => self.csi_entry(screen, b),
            State::CsiParam => self.csi_param(screen, b),
            State::OscString => self.osc_string(screen, b),
            State::OscEscape => {
                // ST 的第二字节 `\`：吞掉，绝不把它当可打印字符写进屏幕。
                // 容错：即便下一字节不是 `\` 也只丢弃这一个字节，不污染主屏。
                self.state = State::Ground;
            }
            State::Charset => {
                // ESC ( B / ESC ) 0 等之后的单字节
                if b == b'0' {
                    self.g1_graphic = true;
                } else if b == b'B' {
                    self.g1_graphic = false;
                }
                self.state = State::Ground;
            }
        }
    }

    fn ground(&mut self, screen: &mut Screen, b: u8) {
        // 可靠性：残缺的 UTF-8 前缀若被"非续字节"打断（C0 控制符 / ESC /
        // ASCII 可打印字符 / 新的多字节首字节），必须先原地吐出 U+FFFD 并清空
        // utf8 缓冲。否则残留前缀会污染下一个多字节字符：
        // 例 [E4,B8] + LF + "中(E4 B8 AD)" → utf8_complete([E4,B8,E4]) 失败，
        // 整段被静默丢弃，屏幕出现空白（实测见回归测试）。
        // 续字节区间是 0x80..=0xBF，只有落在该区间的字节才继续累积。
        if !self.utf8.is_empty() && !(0x80..0xC0).contains(&b) {
            self.utf8.clear();
            screen.put_char(0xfffd);
        }
        if b == 0x7f {
            return; // P3：DEL 不写入格子（0x7f 是删除而非可见字符）
        }
        match b {
            0x1b => self.state = State::Escape,
            0x0d => {
                screen.carriage_return();
            }
            0x0a..=0x0c => {
                screen.line_feed();
            }
            0x09 => {
                // tab 前进到下一个 8 列制表位
                let next = (screen.cursor_x / 8 + 1) * 8;
                screen.cursor_x = next.min(screen.cols - 1);
            }
            0x08 => {
                screen.cursor_x = screen.cursor_x.saturating_sub(1);
            }
            0x07 => { /* BEL 忽略 */ }
            _ => {
                if b < 0x20 {
                    return; // 其余 C0 控制符忽略
                }
                if b < 0x80 {
                    // ASCII 可打印字符（可能需图形字符集映射）
                    let code = if self.g1_graphic && (0x61..=0x7a).contains(&b) {
                        GRAPHIC_MAP
                            .iter()
                            .find(|(k, _)| *k == b)
                            .map(|(_, v)| *v)
                            .unwrap_or(b as u32)
                    } else {
                        b as u32
                    };
                    screen.put_char(code);
                } else {
                    // 多字节 UTF-8：累积到完整序列再解码。
                    // 【bug 修复】期望长度 need 只应由"首字节"（utf8[0]）判定：
                    // 原实现对每个字节都用当前字节判定，续字节（0x80..=0xBF）
                    // 右移后落入 else 分支得 need=1，被误判为非法首字节——缓冲
                    // 被清空并输出 U+FFFD，导致所有多字节字符（中文/emoji）损坏。
                    // 改为按缓冲首字节判定后，续字节正常累积到完整序列。
                    self.utf8.push(b);
                    let head = self.utf8[0];
                    let need = if head >> 5 == 0b110 {
                        2
                    } else if head >> 4 == 0b1110 {
                        3
                    } else if head >> 3 == 0b11110 {
                        4
                    } else {
                        1 // 非法首字节
                    };
                    if need == 1 {
                        self.utf8.clear();
                        screen.put_char(0xfffd);
                    } else if self.utf8.len() >= need {
                        if let Some(cp) = crate::arch::utf8_complete(&self.utf8) {
                            screen.put_char(cp);
                        }
                        self.utf8.clear();
                    }
                }
            }
        }
    }

    fn escape(&mut self, screen: &mut Screen, b: u8) {
        match b {
            b'[' => {
                self.state = State::CsiEntry;
                self.params.clear();
                self.cur_param = 0;
                self.private = false;
                self.mouse_report = false;
            }
            b']' => {
                self.state = State::OscString;
                self.osc_buf.clear();
            }
            b'(' | b')' => {
                self.state = State::Charset;
            }
            b'c' => {
                // RIS：重置屏幕
                *screen = Screen::new(screen.cols, screen.rows, screen.max_history);
                self.state = State::Ground;
            }
            b'M' => {
                screen.reverse_line_feed();
                self.state = State::Ground;
            }
            b'E' => {
                screen.carriage_return();
                screen.line_feed();
                self.state = State::Ground;
            }
            b'D' => {
                screen.line_feed();
                self.state = State::Ground;
            }
            b'7' => {
                screen.save_cursor();
                self.state = State::Ground;
            }
            b'8' => {
                screen.restore_cursor();
                self.state = State::Ground;
            }
            _ => self.state = State::Ground,
        }
    }

    fn csi_entry(&mut self, screen: &mut Screen, b: u8) {
        match b {
            b'0'..=b'9' => {
                self.cur_param = (b - b'0') as u32;
                self.state = State::CsiParam;
            }
            b';' => {
                self.push_param();
                self.state = State::CsiParam;
            }
            // SGR 1006 鼠标上报：`ESC [ < Cb;Cx;Cy M/m`。`<` 不是 CSI 参数，
            // 只作标记；后续参数解码为事件入队，绝不当滚动/文本写进屏幕。
            b'<' => {
                self.mouse_report = true;
                self.state = State::CsiParam;
            }
            b'?' => {
                self.private = true;
            }
            _ => {
                self.dispatch_csi(screen, b);
                self.state = State::Ground;
            }
        }
    }

    fn csi_param(&mut self, screen: &mut Screen, b: u8) {
        match b {
            b'0'..=b'9' => {
                // P1 修复：saturating + 上限钳制，防 u32 回绕与天文数字参数
                self.cur_param = self
                    .cur_param
                    .saturating_mul(10)
                    .saturating_add((b - b'0') as u32)
                    .min(65_535);
            }
            b';' => {
                self.push_param();
            }
            b'M' | b'm' if self.mouse_report => {
                self.push_param();
                if let Some(ev) = decode_sgr_mouse(&self.params, b) {
                    // 队列有界：App 长时间不取时丢最旧事件，防无界增长。
                    if self.mouse_events.len() >= 128 {
                        self.mouse_events.remove(0);
                    }
                    self.mouse_events.push(ev);
                }
                self.mouse_report = false;
                self.state = State::Ground;
            }
            _ => {
                self.push_param();
                self.dispatch_csi(screen, b);
                self.state = State::Ground;
            }
        }
    }

    /// 取走一个已解析的鼠标事件（App 输入层消费；无事件返回 None）。
    pub fn take_mouse_event(&mut self) -> Option<MouseEvent> {
        if self.mouse_events.is_empty() {
            None
        } else {
            Some(self.mouse_events.remove(0))
        }
    }

    fn dispatch_csi(&mut self, screen: &mut Screen, final_byte: u8) {
        let p = &self.params;
        let n0 = p.first().copied().unwrap_or(0);
        let n1 = p.get(1).copied().unwrap_or(0);
        match final_byte {
            b'A' => screen.move_cursor(0, -(n0.max(1) as i32)),
            b'B' => screen.move_cursor(0, n0.max(1) as i32),
            b'C' => screen.move_cursor(n0.max(1) as i32, 0),
            b'D' => screen.move_cursor(-(n0.max(1) as i32), 0),
            b'E' => {
                screen.carriage_return();
                screen.move_cursor(0, n0.max(1) as i32);
            }
            b'F' => {
                screen.carriage_return();
                screen.move_cursor(0, -(n0.max(1) as i32));
            }
            b'G' => screen.set_cursor((n0.max(1) - 1) as usize, screen.cursor_y),
            b'H' | b'f' => screen.set_cursor((n1.max(1) - 1) as usize, (n0.max(1) - 1) as usize),
            b'd' => screen.set_cursor(screen.cursor_x, (n0.max(1) - 1) as usize),
            b'J' => screen.erase_in_display(n0),
            b'K' => screen.erase_in_line(n0),
            b'L' => {
                // P1 修复：滚动次数钳制到行数（等价语义：一次滚 N 行 == 多次滚 1 行直到 N 行），
                // 防恶意大参数触发天文数字次全网格拷贝。
                let n = n0.max(1).min(screen.rows as u32);
                for _ in 0..n {
                    screen.scroll_down(1);
                }
            }
            b'M' => {
                // P1 修复：滚动次数钳制到行数（等价语义：一次滚 N 行 == 多次滚 1 行直到 N 行），
                // 防恶意大参数触发天文数字次全网格拷贝。
                let n = n0.max(1).min(screen.rows as u32);
                for _ in 0..n {
                    screen.scroll_up(1);
                }
            }
            b'P' => {
                let y = screen.cursor_y;
                let x = screen.cursor_x;
                let n = n0.max(1) as usize;
                for c in x..screen.cols.saturating_sub(n) {
                    screen.cells[y * screen.cols + c] = screen.cells[y * screen.cols + c + n];
                }
                for c in screen.cols.saturating_sub(n)..screen.cols {
                    screen.cells[y * screen.cols + c] = crate::screen::Cell::default();
                }
                screen.mark(y);
            }
            b'@' => {
                let y = screen.cursor_y;
                let x = screen.cursor_x;
                let n = n0.max(1) as usize;
                for c in (x + n..screen.cols).rev() {
                    screen.cells[y * screen.cols + c] = screen.cells[y * screen.cols + c - n];
                }
                for c in x..(x + n).min(screen.cols) {
                    screen.cells[y * screen.cols + c] = crate::screen::Cell::default();
                }
                screen.mark(y);
            }
            b'S' => {
                // P1 修复：滚动次数钳制到行数（等价语义：一次滚 N 行 == 多次滚 1 行直到 N 行），
                // 防恶意大参数触发天文数字次全网格拷贝。
                let n = n0.max(1).min(screen.rows as u32);
                for _ in 0..n {
                    screen.scroll_up(1);
                }
            }
            b'T' => {
                // P1 修复：滚动次数钳制到行数（等价语义：一次滚 N 行 == 多次滚 1 行直到 N 行），
                // 防恶意大参数触发天文数字次全网格拷贝。
                let n = n0.max(1).min(screen.rows as u32);
                for _ in 0..n {
                    screen.scroll_down(1);
                }
            }
            b'm' => screen.set_sgr(p),
            b'r' => {
                let top = (n0.max(1) - 1) as usize;
                let bottom = (n1.max(1) - 1) as usize;
                screen.set_scroll_region(top, bottom);
            }
            b's' => screen.save_cursor(),
            b'u' => screen.restore_cursor(),
            b'h' | b'l' if self.private => {
                // 2026-11-11 审计修复：私有模式不再只处理 ?25 / ?1049 且不再静默清屏。
                // 支持一次多个模式（CSI ?1049;1006;2004h），并同步记录到 self.modes。
                let set = final_byte == b'h';
                let ms: Vec<u32> = p.to_vec();
                for m in ms {
                    match m {
                        25 => screen.cursor_visible = set,
                        47 | 1047 | 1049 => {
                            if m == 1049 && set {
                                screen.save_cursor();
                            }
                            if set {
                                screen.enter_alt_screen();
                            } else {
                                screen.exit_alt_screen();
                                if m == 1049 {
                                    screen.restore_cursor();
                                }
                            }
                        }
                        1000 | 1002 | 1003 => self.modes.mouse = set,
                        1006 => self.modes.sgr_mouse = set,
                        1015 => self.modes.urxvt_mouse = set,
                        2004 => self.modes.bracketed_paste = set,
                        _ => {}
                    }
                }
                self.modes.alt_screen = screen.in_alt_screen();
            }
            b'h' | b'l' => {
                // 非私有 CSI h/l（如插入模式）当前渲染层不支持，明确忽略，
                // 不再被误当成 DECSET 触发备用屏。
            }
            _ => {}
        }
    }

    fn osc_string(&mut self, screen: &mut Screen, b: u8) {
        if b == 0x07 {
            // BEL 终止：单字节，直接收尾。
            self.finish_osc(screen);
            self.state = State::Ground;
        } else if b == 0x1b {
            // ST 终止（ESC \）：先收尾，再吞掉后续 `\`。旧实现在这里直接回
            // Ground，导致 `\` 被当成普通字符打印到屏幕上（标题栏之后多出反斜杠）。
            self.finish_osc(screen);
            self.state = State::OscEscape;
        } else if b >= 0x20 {
            // P2 修复：OSC 缓冲上限 4KiB，超出进入静默丢弃态（仍消费字节直到终止符），
            // 防无终止符的无限 OSC 流把 String 撑到 OOM。
            if self.osc_buf.len() < 4096 {
                self.osc_buf.push(b as char);
            }
        }
    }

    fn finish_osc(&mut self, screen: &mut Screen) {
        if let Some(idx) = self.osc_buf.find(';') {
            let command = &self.osc_buf[..idx];
            let value = &self.osc_buf[idx + 1..];
            match command {
                "0" | "2" => screen.title = value.to_string(),
                // OSC 52：程序请求写系统剪贴板，格式 `52;c;<base64>`。
                // 只记录原始 base64，不在此处写剪贴板（核心库无平台权限）；
                // `52;c;?` 是查询剪贴板，需要宿主回写 PTY，当前不支持，忽略。
                "52" => {
                    if let Some(b64) = value.strip_prefix("c;") {
                        if b64 != "?" {
                            self.clipboard = Some(b64.to_string());
                        }
                    }
                }
                // OSC 7：CWD 通知，格式 `7;file://host/path`（也可裸路径）。
                // 核心库只记录字符串，UI 状态栏按需显示。
                "7" => {
                    if !value.is_empty() {
                        screen.cwd = value.to_string();
                    }
                }
                // OSC 8：超链接。`8;<params>;<uri>`（params 常为 `id=xxx`）；
                // `<uri>` 为空表示结束当前链接。Cell 是 FFI 固定布局不能加字段，
                // 故区间记在 Screen 的 hyperlinks 表，UI 命中测试时查表。
                "8" => {
                    // value 形如 `id=xxx;https://...`；取最后一个分号后的 URI。
                    let uri = value.rsplit_once(';').map(|(_, u)| u).unwrap_or(value);
                    if uri.is_empty() {
                        screen.end_hyperlink();
                        self.active_hyperlink = None;
                    } else {
                        // 上一段未显式结束就开了新链接：先钉住上一段，避免区间泄漏。
                        if self.active_hyperlink.is_some() {
                            screen.end_hyperlink();
                        }
                        screen.begin_hyperlink(uri.to_string());
                        self.active_hyperlink = Some(uri.to_string());
                    }
                }
                // OSC 133：shell 集成（wezterm/iTerm2/kitty 现代终端必备）。
                // A=prompt 开始 B=prompt 结束/命令开始 C=命令结束/输出开始
                // D;exitcode=命令完成。标记落在当前绝对行，供 UI 分段导航。
                "133" => {
                    let mut it = value.splitn(2, ';');
                    let kind = it.next().unwrap_or("");
                    let arg = it.next();
                    match kind {
                        "A" => screen.mark_shell(b'A', None),
                        "B" => screen.mark_shell(b'B', None),
                        "C" => screen.mark_shell(b'C', None),
                        "D" => screen.mark_shell(b'D', arg.and_then(|s| s.parse::<i32>().ok())),
                        _ => {}
                    }
                }
                _ => {}
            }
        }
        self.osc_buf.clear();
    }
}

/// 鼠标事件（解码自 CSI 鼠标上报序列，供上层输入层转给 UI）。
///
/// 2026-11 审计：旧解析器只记录 `Modes.mouse/sgr_mouse` 开关，却从未把
/// `ESC [ < Cb;Cx;Cy M/m` 字节流解码成事件对象上报——"识别了开关，鼠标
/// 点击/移动全丢"。这里提供纯函数解码，输入层直接消费即可。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct MouseEvent {
    /// 0=按下 1=抬起 2=移动/拖动。
    pub kind: u8,
    /// 0=左 1=中 2=右。
    pub button: u8,
    /// 修饰键位：1=Shift 2=Meta(Alt) 4=Ctrl。
    pub modifiers: u8,
    /// 1-based 列/行。
    pub col: u16,
    pub row: u16,
}

/// 解码 SGR 1006 鼠标序列的参数体（`Cb;Cx;Cy` + 终止字节 `M`/`m`）。
///
/// `Cb` 位编码：bit0-1 按钮（0左/1中/2右/3释放），bit2=Shift，bit3=Meta，
/// bit4=Ctrl，bit5=滚动（bit0=上/bit1=下），bit6=拖动。终止 `M`=按下/滚动，
/// `m`=抬起。返回 None 表示参数不足或非法。
pub fn decode_sgr_mouse(params: &[u32], final_byte: u8) -> Option<MouseEvent> {
    if params.len() < 3 {
        return None;
    }
    let cb = params[0];
    let col = u16::try_from(params[1]).ok()?;
    let row = u16::try_from(params[2]).ok()?;
    let released = final_byte == b'm';
    let modifiers = (((cb >> 2) & 0x01) | ((cb >> 3) & 0x01) << 1 | ((cb >> 4) & 0x01) << 2) as u8;
    let scroll = cb & 0x40 != 0;
    let raw_btn = (cb & 0x03) as u8;
    let (kind, button) = if scroll {
        // 滚动：raw 0=上、1=下，映射为 kind=2（滚轮事件，button 保留方向）。
        (2u8, raw_btn)
    } else if released {
        (1u8, raw_btn.min(2))
    } else {
        (0u8, raw_btn.min(2))
    };
    Some(MouseEvent {
        kind,
        button,
        modifiers,
        col,
        row,
    })
}

/// 图形字符集近似映射（DEC Special Graphics → Unicode）。
const GRAPHIC_MAP: &[(u8, u32)] = &[
    (b'q', 0x2500), // ─
    (b'w', 0x2501), // ━
    (b'e', 0x2502), // │
    (b't', 0x2514), // └
    (b'u', 0x2518), // ┘
    (b'k', 0x2510), // ┐
    (b'l', 0x250c), // ┌
    (b'm', 0x2534), // ┴
    (b'j', 0x252c), // ┬
    (b'n', 0x253c), // ┼
    (b'x', 0x2715), // ✕
    (b'o', 0x2022), // •
];

impl Parser {
    pub fn reset(&mut self, screen: &mut Screen) {
        *screen = Screen::new(screen.cols, screen.rows, screen.max_history);
        self.state = State::Ground;
        self.params.clear();
        self.cur_param = 0;
        self.osc_buf.clear();
        self.utf8.clear();
        self.active_hyperlink = None;
        self.mouse_report = false;
        self.mouse_events.clear();
    }

    /// 标记屏幕为反显（测试/调试用）。
    #[allow(dead_code)]
    pub fn debug_inverse(screen: &mut Screen) {
        screen.cur_attrs |= ATTR_INVERSE;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::screen::{Screen, ATTR_BOLD};

    /// M5-1：普通字符打印——逐格落位、光标推进。
    #[test]
    fn plain_chars_print_and_advance() {
        let mut s = Screen::new(10, 4, 16);
        let mut p = Parser::new();
        p.feed(&mut s, b"Hi");
        assert_eq!(s.cell_at(0, 0).code, 'H' as u32);
        assert_eq!(s.cell_at(0, 1).code, 'i' as u32);
        assert_eq!(s.cursor_x, 2);
        assert_eq!(s.cursor_y, 0);
    }

    /// M5-2：C0 控制符——\r 归零、\n 换行、\b 退格、\t 到 8 列制表位。
    #[test]
    fn c0_controls() {
        let mut s = Screen::new(40, 4, 16);
        let mut p = Parser::new();
        p.feed(&mut s, b"AB");
        assert_eq!(s.cursor_x, 2);
        p.feed(&mut s, b"\r");
        assert_eq!(s.cursor_x, 0);
        p.feed(&mut s, b"\n");
        assert_eq!(s.cursor_y, 1);
        p.feed(&mut s, b"C");
        assert_eq!(s.cursor_x, 1);
        p.feed(&mut s, b"\x08"); // BS：退回 C 之前
        assert_eq!(s.cursor_x, 0);
        p.feed(&mut s, b"\t"); // HT：0 → 下一个 8 列制表位
        assert_eq!(s.cursor_x, 8);
    }

    /// M5-3：CSI 光标移动——CUP 绝对定位、CUU 上移、CUD 下移。
    #[test]
    fn csi_cursor_moves() {
        let mut s = Screen::new(20, 10, 8);
        let mut p = Parser::new();
        p.feed(&mut s, b"\x1b[3;5H"); // 行 3 列 5（1-based）→ (x=4, y=2)
        assert_eq!((s.cursor_x, s.cursor_y), (4, 2));
        p.feed(&mut s, b"\x1b[2A"); // CUU 上移 2 → y=0
        assert_eq!(s.cursor_y, 0);
        p.feed(&mut s, b"\x1b[2B"); // CUD 下移 2 → y=2
        assert_eq!(s.cursor_y, 2);
        p.feed(&mut s, b"\x1b[3D"); // CUB 左移 3 → x=1
        assert_eq!(s.cursor_x, 1);
    }

    /// M5-4：SGR——前景/背景/粗体，0 复位全部样式。
    #[test]
    fn sgr_colors() {
        let mut s = Screen::new(20, 4, 8);
        let mut p = Parser::new();
        p.feed(&mut s, b"\x1b[1;31mX"); // 粗体 + 前景红
        let c = s.cell_at(0, 0);
        assert_eq!(c.code, 'X' as u32);
        assert_eq!(c.attrs & ATTR_BOLD, ATTR_BOLD);
        assert_eq!(c.fg, 0xcd3131);
        p.feed(&mut s, b"\x1b[41mY"); // 背景红（前景保持）
        let c = s.cell_at(0, 1);
        assert_eq!(c.bg, 0xcd3131);
        assert_eq!(c.fg, 0xcd3131);
        p.feed(&mut s, b"\x1b[0mZ"); // 全复位
        let c = s.cell_at(0, 2);
        assert_eq!(c.attrs, 0);
        assert_eq!(c.fg, 0);
        assert_eq!(c.bg, 0);
    }

    /// M5-5：OSC 标题设置——只写 title，不污染屏幕网格与光标。
    #[test]
    fn osc_title_no_screen_pollution() {
        let mut s = Screen::new(20, 4, 8);
        let mut p = Parser::new();
        p.feed(&mut s, b"\x1b]0;moxsh-term\x07");
        assert_eq!(s.title, "moxsh-term");
        assert_eq!(s.cell_at(0, 0).code, 0);
        assert_eq!((s.cursor_x, s.cursor_y), (0, 0));
        // OSC 以 ST（BEL 同效）结束后解析器回到 Ground 态，继续正常收字符。
        p.feed(&mut s, b"\x1b]2;sh\x07ok");
        assert_eq!(s.title, "sh");
        assert_eq!(s.cell_at(0, 0).code, 'o' as u32);
        assert_eq!(s.cursor_x, 2);
    }

    /// M5-6：ICH/DCH——插入/删除字符，右侧内容相应平移、尾部补空。
    #[test]
    fn ich_and_dch() {
        let mut s = Screen::new(10, 3, 8);
        let mut p = Parser::new();
        p.feed(&mut s, b"ABCDEF");
        p.feed(&mut s, b"\x1b[1;1H"); // 回 (0,0)
        p.feed(&mut s, b"\x1b[2P"); // DCH：删 2 字符 → "CDEF" 左移
        assert_eq!(s.cell_at(0, 0).code, 'C' as u32);
        assert_eq!(s.cell_at(0, 1).code, 'D' as u32);
        assert_eq!(s.cell_at(0, 4).code, 0); // 尾部补空
        p.feed(&mut s, b"\x1b[1;1H");
        p.feed(&mut s, b"\x1b[2@"); // ICH：插 2 空位 → 内容右移
        assert_eq!(s.cell_at(0, 0).code, 0);
        assert_eq!(s.cell_at(0, 2).code, 'C' as u32);
    }

    /// M5-7：自动换行回绕——写满一行后回绕到下一行行首。
    #[test]
    fn auto_wrap_to_next_line() {
        let mut s = Screen::new(5, 3, 8);
        let mut p = Parser::new();
        p.feed(&mut s, b"ABCDEFG"); // 5 列屏，7 字符
        assert_eq!(s.cell_at(0, 4).code, 'E' as u32); // 行尾
        assert_eq!(s.cell_at(1, 0).code, 'F' as u32); // 回绕
        assert_eq!(s.cell_at(1, 1).code, 'G' as u32);
        assert_eq!(s.cursor_y, 1);
        assert_eq!(s.cursor_x, 2);
    }

    /// M5-8：滚动区域——区域内的 LF 触发区域内上滚，区域外行不动。
    #[test]
    fn scroll_region_confined() {
        let mut s = Screen::new(8, 5, 16);
        let mut p = Parser::new();
        p.feed(&mut s, b"\x1b[1;3r"); // 区域 = 行 1..3（0-indexed 0..=2）
        assert_eq!(s.scroll_top, 0);
        assert_eq!(s.scroll_bottom, 2);
        p.feed(&mut s, b"\x1b[1;1HR1"); // row0
        p.feed(&mut s, b"\x1b[2;1HR2"); // row1
        p.feed(&mut s, b"\x1b[4;1HKEEP"); // row3：区域外
        p.feed(&mut s, b"\x1b[3;1H"); // 光标到 scroll_bottom 行
        p.feed(&mut s, b"\n"); // bottom 行 LF → 区域内上滚
        assert_eq!(s.cell_at(0, 0).code, 'R' as u32); // row0 ← "R2"
        assert_eq!(s.cell_at(0, 1).code, '2' as u32);
        assert_eq!(s.cell_at(3, 0).code, 'K' as u32); // 区域外 KEEP 不动
    }

    /// M5-9：UTF-8 中文与 emoji——解码为正确码点，宽字符按 2 列落位推进
    /// （主格写码点，占用格写 0，即 screen 侧的 wide 占位标记）。
    #[test]
    fn utf8_wide_chars_two_columns() {
        let mut s = Screen::new(20, 3, 8);
        let mut p = Parser::new();
        p.feed(&mut s, "中".as_bytes()); // E4 B8 AD
        assert_eq!(s.cell_at(0, 0).code, 0x4e2d);
        assert_eq!(s.cell_at(0, 1).code, 0); // 宽字符占用格
        assert_eq!(s.cursor_x, 2); // 按 2 列推进
        p.feed(&mut s, "\u{1F600}".as_bytes()); // 😀 F0 9F 98 80（4 字节）
        assert_eq!(s.cell_at(0, 2).code, 0x1f600);
        assert_eq!(s.cell_at(0, 3).code, 0);
        assert_eq!(s.cursor_x, 4);
    }

    // ===== 2026-11-11 全仓审计回归：终端备用屏 / 私有模式 / OSC52 =====

    /// ?1049 进出备用屏必须还原主屏内容与光标（旧实现退出时只留花屏）。
    #[test]
    fn audit_alt_screen_1049_saves_and_restores() {
        let mut s = Screen::new(10, 3, 16);
        let mut p = Parser::new();
        p.feed(&mut s, b"MAIN");
        s.set_cursor(4, 1);
        p.feed(&mut s, b"\x1b[?1049h");
        assert!(s.in_alt_screen(), "应进入备用屏");
        assert!(p.modes.alt_screen);
        assert_eq!(s.cell_at(0, 0).code, 0, "进入备用屏应清屏");
        p.feed(&mut s, b"VIM");
        assert_eq!(s.cell_at(0, 0).code, 'V' as u32);
        p.feed(&mut s, b"\x1b[?1049l");
        assert!(!s.in_alt_screen(), "应退回主屏");
        assert!(!p.modes.alt_screen);
        assert_eq!(s.cell_at(0, 0).code, 'M' as u32, "主屏内容必须还原");
        assert_eq!(s.cell_at(0, 3).code, 'N' as u32);
        assert_eq!((s.cursor_x, s.cursor_y), (4, 1), "1049 应同时恢复光标");
    }

    /// 重复 ?1049h 不能覆盖快照（嵌套进入不得丢主屏）。
    #[test]
    fn audit_alt_screen_double_enter_is_idempotent() {
        let mut s = Screen::new(8, 2, 8);
        let mut p = Parser::new();
        p.feed(&mut s, b"AB");
        p.feed(&mut s, b"\x1b[?1049h\x1b[?1049h");
        p.feed(&mut s, b"\x1b[?1049l");
        assert_eq!(s.cell_at(0, 0).code, 'A' as u32);
        assert_eq!(s.cell_at(0, 1).code, 'B' as u32);
    }

    /// ?47 / ?1047 只切屏不负责保存光标。
    #[test]
    fn audit_alt_screen_47_toggles() {
        let mut s = Screen::new(8, 2, 8);
        let mut p = Parser::new();
        p.feed(&mut s, b"XY\x1b[?47h");
        assert!(s.in_alt_screen());
        p.feed(&mut s, b"\x1b[?47l");
        assert!(!s.in_alt_screen());
        assert_eq!(s.cell_at(0, 0).code, 'X' as u32);
    }

    /// 一次多个私有模式 + 状态真实可查，不再静默丢弃。
    #[test]
    fn audit_private_modes_are_recorded() {
        let mut s = Screen::new(10, 3, 16);
        let mut p = Parser::new();
        p.feed(&mut s, b"\x1b[?2004h\x1b[?1006h\x1b[?1000h\x1b[?1015h");
        assert!(p.modes.bracketed_paste, "?2004");
        assert!(p.modes.sgr_mouse, "?1006");
        assert!(p.modes.mouse, "?1000");
        assert!(p.modes.urxvt_mouse, "?1015");
        p.feed(&mut s, b"\x1b[?2004;1006l");
        assert!(!p.modes.bracketed_paste, "分号批量 DECRST");
        assert!(!p.modes.sgr_mouse, "分号批量 DECRST");
    }

    /// 非私有 CSI h 不得被误判成 DECSET。
    #[test]
    fn audit_non_private_csi_h_is_not_decset() {
        let mut s = Screen::new(10, 3, 16);
        let mut p = Parser::new();
        p.feed(&mut s, b"\x1b[4h");
        assert!(!s.in_alt_screen());
    }

    /// OSC 52 剪贴板内容被捕获；ST（ESC \）不再漏出反斜杠字符。
    #[test]
    fn audit_osc52_and_st_terminator() {
        let mut s = Screen::new(10, 3, 16);
        let mut p = Parser::new();
        p.feed(&mut s, b"\x1b]52;c;aGVsbG8=\x07");
        assert_eq!(p.clipboard.as_deref(), Some("aGVsbG8="));
        p.feed(&mut s, b"\x1b]0;title\x1b\\OK");
        assert_eq!(s.title, "title");
        assert_eq!(s.cell_at(0, 0).code, 'O' as u32, "ST 的 \\ 不能被打印");
        assert_eq!(s.cell_at(0, 1).code, 'K' as u32);
    }

    /// OSC 52 查询（`?`）不应被当成剪贴板写入。
    #[test]
    fn audit_osc52_query_ignored() {
        let mut s = Screen::new(10, 3, 16);
        let mut p = Parser::new();
        p.feed(&mut s, b"\x1b]52;c;?\x07");
        assert_eq!(p.clipboard, None);
    }

    /// 可靠性回归：残缺的 UTF-8 前缀被 C0 控制符（如 \n）打断后，
    /// 后续的多字节字符不应被污染成 U+FFFD。
    /// 修复前：utf8 缓冲残留 [0xE4,0xB8]，下一个汉字首字节进来后
    /// utf8_complete 失败，整个序列被丢弃 → 屏幕出现 U+FFFD。
    #[test]
    fn utf8_prefix_broken_by_c0_does_not_poison_next_char() {
        let mut s = Screen::new(20, 3, 8);
        let mut p = Parser::new();
        // "中" = E4 B8 AD；先喂前两字节，再用 CRLF 打断（换行并归列），再喂完整 "中"。
        p.feed(&mut s, &[0xE4, 0xB8]);
        p.feed(&mut s, b"\r\n");
        p.feed(&mut s, "中".as_bytes());
        assert_eq!(
            s.cell_at(1, 0).code,
            0x4e2d,
            "残缺 UTF-8 前缀不应污染后续汉字（实际 code={:#x}）",
            s.cell_at(1, 0).code
        );
    }

    /// 可靠性回归：残缺 UTF-8 前缀被 ESC 序列打断后同样不能污染屏幕。
    #[test]
    fn utf8_prefix_broken_by_escape_does_not_poison_next_char() {
        let mut s = Screen::new(20, 3, 8);
        let mut p = Parser::new();
        p.feed(&mut s, &[0xE4]); // "中" 首字节
        p.feed(&mut s, b"\x1b[2J"); // ED2 全屏擦除打断
        p.feed(&mut s, b"\x1b[1;1H"); // CUP 归位到 (0,0)，让断言坐标确定
        p.feed(&mut s, "中".as_bytes());
        assert_eq!(s.cell_at(0, 0).code, 0x4e2d, "ESC 序列打断后汉字应完整显示");
    }

    /// OSC 7：CWD 通知被记录（file:// URL）。
    #[test]
    fn osc7_cwd_recorded() {
        let mut s = Screen::new(20, 3, 8);
        let mut p = Parser::new();
        p.feed(&mut s, b"\x1b]7;file://localhost/home/user\x07");
        assert_eq!(s.cwd, "file://localhost/home/user");
    }

    /// OSC 8：超链接区间 + 命中测试。
    #[test]
    fn osc8_hyperlink_span_and_hit_test() {
        let mut s = Screen::new(40, 3, 8);
        let mut p = Parser::new();
        p.feed(&mut s, b"\x1b]8;id=x;https://example.com\x07");
        p.feed(&mut s, b"click-me");
        p.feed(&mut s, b"\x1b]8;;\x07");
        assert_eq!(s.hyperlinks.len(), 1);
        assert_eq!(s.hyperlinks[0].uri, "https://example.com");
        // 文本写了 8 列（0..8），命中第 3 列应拿到 URI。
        assert_eq!(s.hyperlink_at(0, 3), Some("https://example.com"));
    }

    /// OSC 133：shell 集成四段标记（A/B/C/D）。
    #[test]
    fn osc133_shell_marks() {
        let mut s = Screen::new(40, 3, 8);
        let mut p = Parser::new();
        p.feed(&mut s, b"\x1b]133;A\x07");
        p.feed(&mut s, b"$ ls\r\n");
        p.feed(&mut s, b"\x1b]133;B\x07");
        p.feed(&mut s, b"\x1b]133;C\x07");
        p.feed(&mut s, b"file1\r\n");
        p.feed(&mut s, b"\x1b]133;D;0\x07");
        assert_eq!(s.shell_marks.len(), 4);
        assert_eq!(s.shell_marks[0].kind, b'A');
        assert_eq!(s.shell_marks[1].kind, b'B');
        assert_eq!(s.shell_marks[2].kind, b'C');
        assert_eq!(s.shell_marks[3].kind, b'D');
        assert_eq!(s.shell_marks[3].exit_code, Some(0));
    }

    /// SGR 1006 鼠标解码：按下/抬起/拖动/滚动。
    #[test]
    fn sgr_mouse_decode() {
        // 左键按下 (0;10;20M)：button=0 kind=0 col=10 row=20
        let e = decode_sgr_mouse(&[0, 10, 20], b'M').unwrap();
        assert_eq!(e.kind, 0);
        assert_eq!(e.button, 0);
        assert_eq!((e.col, e.row), (10, 20));
        // 右键抬起 (2;5;6m)：button=2 kind=1
        let e = decode_sgr_mouse(&[2, 5, 6], b'm').unwrap();
        assert_eq!(e.kind, 1);
        assert_eq!(e.button, 2);
        // Ctrl+Shift 修饰：cb = 1(button) + 4(shift) + 16(ctrl) = 21
        let e = decode_sgr_mouse(&[21, 3, 4], b'M').unwrap();
        assert_eq!(e.modifiers, 0b101); // shift=1, ctrl=4
                                        // 向上滚动 cb=64
        let e = decode_sgr_mouse(&[64, 1, 1], b'M').unwrap();
        assert_eq!(e.kind, 2);
        // 参数不足 → None
        assert!(decode_sgr_mouse(&[0, 1], b'M').is_none());
    }

    /// 鼠标事件必须透传给 App：内核不把 SGR 上报序列写进屏幕，也不当滚动执行。
    #[test]
    fn sgr_mouse_report_is_queued_not_consumed_by_screen() {
        let mut s = Screen::new(40, 10, 20);
        let mut p = Parser::new();
        // 左键按下 (1,1)、滚动 (64;2;2)、抬起 (0;1;1m)
        p.feed(&mut s, b"\x1b[<0;1;1M\x1b[<64;2;2M\x1b[<0;1;1m");
        let a = p.take_mouse_event().expect("应入队第一个鼠标事件");
        assert_eq!((a.kind, a.button, a.col, a.row), (0, 0, 1, 1));
        let b = p.take_mouse_event().expect("应入队第二个鼠标事件");
        assert_eq!((b.kind, b.button, b.col, b.row), (2, 0, 2, 2));
        let c = p.take_mouse_event().expect("应入队第三个鼠标事件");
        assert_eq!((c.kind, c.button, c.col, c.row), (1, 0, 1, 1));
        assert!(p.take_mouse_event().is_none(), "队列取空后应返回 None");
        // 屏幕不应出现鼠标上报参数文本，也不应被 `M` 滚动污染。
        assert_eq!(s.cell_at(0, 0).code, 0);
        assert_eq!(s.cell_at(0, 1).code, 0);
    }
}
