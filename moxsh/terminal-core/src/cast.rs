//! 会话录制 / 回放：兼容 asciinema v2 `.cast` 格式（零依赖，手写 JSONL）。
//!
//! # 为什么 .cast
//! bug 现场「录一段比截图有用」——能回放时序、能导出 GIF（生态成熟）。
//! v2 是纯文本 JSONL，解析/生成都简单，适合端侧：
//! - 第一行 header：`{"version":2,"width":W,"height":H,"timestamp":T,...}`
//! - 事件行：`[t,"o","输出"]` / `[t,"i","输入"]` / `[t,"r","WxH"]`
//!
//! # 边界
//! - 本模块只负责**结构化记录与序列化/解析**，不碰 PTY（录音由上层在
//!   `pump` 拿到输出字节后调 [`CastWriter::record_output`]，写入输入时调
//!   [`CastWriter::record_input`]）。
//! - JSON 解析是够用子集（对象/数组/字符串/数字/bool/null），不引 serde，
//!   保持零依赖；非本格式字段忽略，不报错。
//! - 字符串用标准 JSON 转义（`\n \r \t \\ \"` + `\u00XX` 控制符），
//!   与 asciinema/Node `JSON.stringify` 互通。

use std::time::{Duration, Instant};

/// 事件类型（asciinema v2 的第二个字段）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CastEventKind {
    /// 输出（PTY → 屏幕）。
    Output,
    /// 输入（用户 → PTY）。
    Input,
    /// 窗口尺寸变化，值为 `WxH`。
    Resize,
    /// 其它（扩展类型，保留原文）。
    Other(String),
}

impl CastEventKind {
    fn code(&self) -> &str {
        match self {
            CastEventKind::Output => "o",
            CastEventKind::Input => "i",
            CastEventKind::Resize => "r",
            CastEventKind::Other(s) => s,
        }
    }
    fn from_code(s: &str) -> Self {
        match s {
            "o" => CastEventKind::Output,
            "i" => CastEventKind::Input,
            "r" => CastEventKind::Resize,
            other => CastEventKind::Other(other.to_string()),
        }
    }
}

/// 单条事件。
#[derive(Debug, Clone, PartialEq)]
pub struct CastEvent {
    /// 相对开始时间（秒，浮点）。
    pub time: f64,
    pub kind: CastEventKind,
    pub data: String,
}

/// 录制器。
pub struct CastWriter {
    width: usize,
    height: usize,
    timestamp: Option<i64>,
    start: Instant,
    events: Vec<CastEvent>,
}

impl CastWriter {
    pub fn new(width: usize, height: usize) -> Self {
        Self {
            width: width.max(1),
            height: height.max(1),
            timestamp: None,
            start: Instant::now(),
            events: Vec::new(),
        }
    }

    /// 设置 header 的 unix 时间戳（秒）。
    pub fn with_timestamp(mut self, ts: i64) -> Self {
        self.timestamp = Some(ts);
        self
    }

    fn elapsed(&self) -> f64 {
        self.start.elapsed().as_secs_f64()
    }

    pub fn record_output(&mut self, bytes: &[u8]) {
        self.record(CastEventKind::Output, bytes);
    }

    pub fn record_input(&mut self, bytes: &[u8]) {
        self.record(CastEventKind::Input, bytes);
    }

    pub fn record_resize(&mut self, cols: usize, rows: usize) {
        self.width = cols.max(1);
        self.height = rows.max(1);
        let data = format!("{}x{}", self.width, self.height).into_bytes();
        self.record(CastEventKind::Resize, &data);
    }

    fn record(&mut self, kind: CastEventKind, bytes: &[u8]) {
        // PTY 输出未必是合法 UTF-8（转义序列夹杂），用 lossy 保留可读文本。
        let data = String::from_utf8_lossy(bytes).into_owned();
        self.events.push(CastEvent {
            time: self.elapsed(),
            kind,
            data,
        });
    }

    pub fn events(&self) -> &[CastEvent] {
        &self.events
    }

    /// 序列化为 asciinema v2 JSONL。
    pub fn to_cast(&self) -> String {
        let mut out = String::new();
        let ts = self
            .timestamp
            .map(|t| t.to_string())
            .unwrap_or_else(|| "null".to_string());
        out.push_str(&format!(
            "{{\"version\":2,\"width\":{},\"height\":{},\"timestamp\":{}}}\n",
            self.width, self.height, ts
        ));
        for e in &self.events {
            out.push_str(&format!(
                "[{},{} ,{}]\n",
                fmt_f64(e.time),
                json_string(e.kind.code()),
                json_string(&e.data)
            ));
        }
        out
    }
}

/// 回放器：解析 v2 JSONL，供 UI 按时间轴重放。
#[derive(Debug, Clone, PartialEq)]
pub struct Cast {
    pub width: usize,
    pub height: usize,
    pub timestamp: Option<i64>,
    pub events: Vec<CastEvent>,
}

impl Cast {
    /// 解析 .cast 文本。容错：跳过空行/坏行，header 缺失时用默认值。
    pub fn parse(text: &str) -> Cast {
        let mut width = 80usize;
        let mut height = 24usize;
        let mut timestamp = None;
        let mut events = Vec::new();
        for line in text.lines() {
            let line = line.trim();
            if line.is_empty() {
                continue;
            }
            if line.starts_with('{') {
                if let Some(obj) = parse_object(line) {
                    if let Some(v) = obj.get("version") {
                        if v.trim() != "2" {
                            continue; // 只支持 v2
                        }
                    }
                    if let Some(v) = obj.get("width").and_then(|s| s.parse().ok()) {
                        width = v;
                    }
                    if let Some(v) = obj.get("height").and_then(|s| s.parse().ok()) {
                        height = v;
                    }
                    if let Some(v) = obj.get("timestamp").and_then(|s| s.parse().ok()) {
                        timestamp = Some(v);
                    }
                }
            } else if line.starts_with('[') {
                if let Some(e) = parse_event(line) {
                    events.push(e);
                }
            }
        }
        Cast {
            width,
            height,
            timestamp,
            events,
        }
    }

    /// 取 `[0, t]` 时间窗内的事件（回放游标）。
    pub fn events_until(&self, t: f64) -> impl Iterator<Item = &CastEvent> {
        self.events.iter().filter(move |e| e.time <= t)
    }

    /// 总时长（最后一个事件的时间）。
    pub fn duration(&self) -> Duration {
        let last = self.events.last().map(|e| e.time).unwrap_or(0.0);
        Duration::from_secs_f64(last.max(0.0))
    }

    /// 离线回放：把录制到的输出/尺寸事件喂给纯逻辑 Screen + Parser，重建最终屏幕。
    ///
    /// 与 `TerminalSession` 的在线会话不同，这里不启动 PTY、不读环境变量，
    /// 因此可在任意平台（含桌面/测试环境）重现 bug 现场：录一段 cast 带回来，
    /// 直接得到当时的屏幕内容。输入事件不参与屏幕重建（键盘不改变显示）。
    /// 尺寸/宽高做上限保护，避免恶意 cast 声明超大网格导致 OOM。
    pub fn replay(&self) -> crate::screen::Screen {
        const MAX_DIM: usize = 500;
        let cols = if self.width == 0 || self.width > MAX_DIM {
            80
        } else {
            self.width
        };
        let rows = if self.height == 0 || self.height > MAX_DIM {
            24
        } else {
            self.height
        };
        let mut screen = crate::screen::Screen::new(cols, rows, 2000);
        let mut parser = crate::parser::Parser::new();
        for ev in &self.events {
            match ev.kind {
                CastEventKind::Output => {
                    // parse_event 已用 unquote_json 解码，data 里是真实控制字符。
                    parser.feed(&mut screen, ev.data.as_bytes());
                }
                CastEventKind::Resize => {
                    if let Some((w, h)) = parse_resize(&ev.data) {
                        if w > 0 && h > 0 && w <= MAX_DIM && h <= MAX_DIM {
                            screen.resize(w, h);
                        }
                    }
                }
                _ => {}
            }
        }
        screen
    }
}

// ---------- 极简 JSON 助手（够 .cast 用，零依赖） ----------

/// JSON 字符串转义（含控制符的 \u00XX）。
pub fn json_string(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 2);
    out.push('"');
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            '\u{08}' => out.push_str("\\b"),
            '\u{0c}' => out.push_str("\\f"),
            c if (c as u32) < 0x20 => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out.push('"');
    out
}

/// f64 格式化（避免 `1.0` 变 `1` 影响可读，但对整数时间可以用简洁形式）。
fn fmt_f64(v: f64) -> String {
    if v.fract() == 0.0 {
        format!("{:.6}", v)
    } else {
        format!("{:.6}", v).trim_end_matches('0').to_string()
    }
}

/// 解析 JSON 对象顶层键值（仅取字符串值，够 header 用）。
fn parse_object(s: &str) -> Option<std::collections::BTreeMap<String, String>> {
    let inner = s.strip_prefix('{')?.strip_suffix('}')?;
    let mut map = std::collections::BTreeMap::new();
    for part in split_top_level(inner, ',') {
        let (k, v) = split_once_top(part, ':')?;
        let key = unquote_json(k.trim())?;
        let val = v.trim();
        // 数字 / null / bool 直接存文本；字符串去引号并反转义。
        let value = if val.starts_with('"') {
            unquote_json(val)?
        } else {
            val.to_string()
        };
        map.insert(key, value);
    }
    Some(map)
}

/// 解析事件数组 `[t, "o", "data"]`。
fn parse_event(s: &str) -> Option<CastEvent> {
    let inner = s.strip_prefix('[')?.strip_suffix(']')?;
    let parts = split_top_level(inner, ',');
    if parts.len() < 3 {
        return None;
    }
    let time = parts[0].trim().parse::<f64>().ok()?;
    let code = unquote_json(parts[1].trim())?;
    let data = unquote_json(parts[2].trim())?;
    Some(CastEvent {
        time,
        kind: CastEventKind::from_code(&code),
        data,
    })
}

/// 按分隔符切分，忽略引号/转义内的分隔符。
/// 解析 resize 事件的 "WxH" 载荷；非法格式返回 None。
fn parse_resize(s: &str) -> Option<(usize, usize)> {
    let (w, h) = s.split_once('x')?;
    Some((w.trim().parse().ok()?, h.trim().parse().ok()?))
}

fn split_top_level(s: &str, sep: char) -> Vec<&str> {
    let mut out = Vec::new();
    let mut depth = 0i32;
    let mut in_str = false;
    let mut escape = false;
    let mut start = 0usize;
    for (i, c) in s.char_indices() {
        if in_str {
            if escape {
                escape = false;
            } else if c == '\\' {
                escape = true;
            } else if c == '"' {
                in_str = false;
            }
            continue;
        }
        match c {
            '"' => in_str = true,
            '[' | '{' => depth += 1,
            ']' | '}' => depth -= 1,
            c if c == sep && depth == 0 => {
                out.push(&s[start..i]);
                start = i + c.len_utf8();
            }
            _ => {}
        }
    }
    out.push(&s[start..]);
    out
}

/// 顶层第一次分隔（冒号），忽略引号内。
fn split_once_top(s: &str, sep: char) -> Option<(&str, &str)> {
    let parts = split_top_level(s, sep);
    if parts.len() < 2 {
        return None;
    }
    // 重新定位第一个分隔符字节偏移。
    let idx = s.find(sep)?;
    Some((&s[..idx], &s[idx + sep.len_utf8()..]))
}

/// 去 JSON 引号并反转义常见序列与 \uXXXX。
fn unquote_json(s: &str) -> Option<String> {
    let t = s.trim();
    if !t.starts_with('"') || !t.ends_with('"') || t.len() < 2 {
        return None;
    }
    let inner = &t[1..t.len() - 1];
    let mut out = String::new();
    let mut chars = inner.chars();
    while let Some(c) = chars.next() {
        if c != '\\' {
            out.push(c);
            continue;
        }
        match chars.next()? {
            '"' => out.push('"'),
            '\\' => out.push('\\'),
            '/' => out.push('/'),
            'n' => out.push('\n'),
            'r' => out.push('\r'),
            't' => out.push('\t'),
            'b' => out.push('\u{08}'),
            'f' => out.push('\u{0c}'),
            'u' => {
                let hex: String = chars.by_ref().take(4).collect();
                let cp = u32::from_str_radix(&hex, 16).ok()?;
                out.push(char::from_u32(cp)?);
            }
            other => out.push(other),
        }
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn json_string_escapes_controls() {
        assert_eq!(json_string("a\nb\tc\"d\\e"), "\"a\\nb\\tc\\\"d\\\\e\"");
        assert_eq!(json_string("\u{01}"), "\"\\u0001\"");
    }

    #[test]
    fn writer_roundtrip_events() {
        let mut w = CastWriter::new(80, 24).with_timestamp(1_700_000_000);
        w.record_output(b"hello\r\n");
        w.record_input(b"ls\r");
        w.record_resize(100, 30);
        let text = w.to_cast();
        let cast = Cast::parse(&text);
        assert_eq!(cast.width, 100);
        assert_eq!(cast.height, 30);
        assert_eq!(cast.timestamp, Some(1_700_000_000));
        assert_eq!(cast.events.len(), 3);
        assert_eq!(cast.events[0].kind, CastEventKind::Output);
        assert_eq!(cast.events[0].data, "hello\r\n");
        assert_eq!(cast.events[1].kind, CastEventKind::Input);
        assert_eq!(cast.events[2].data, "100x30");
    }

    #[test]
    fn parse_tolerates_bad_lines() {
        let text = "{\"version\":2,\"width\":10,\"height\":5}\n\
                    [0,\"o\",\"ok\"]\n\
                    BAD LINE\n\
                    [1.5,\"i\",\"x\"]\n";
        let cast = Cast::parse(text);
        assert_eq!(cast.width, 10);
        assert_eq!(cast.events.len(), 2);
        assert_eq!(cast.events[1].time, 1.5);
    }

    #[test]
    fn events_until_and_duration() {
        let mut events = Vec::new();
        for (t, d) in [(0.1, "a"), (0.5, "b"), (1.2, "c")] {
            events.push(CastEvent {
                time: t,
                kind: CastEventKind::Output,
                data: d.to_string(),
            });
        }
        let cast = Cast {
            width: 80,
            height: 24,
            timestamp: None,
            events,
        };
        assert_eq!(cast.events_until(0.6).count(), 2);
        assert!((cast.duration().as_secs_f64() - 1.2).abs() < 1e-6);
    }

    #[test]
    fn replay_rebuilds_screen_without_pty() {
        // 重大升级验证：cast 离线回放输出事件到 Screen，不依赖 PTY 进程。
        // 用 CastWriter 录一段含换行的输出，再把生成的 cast 解析回放，
        // 断言最终屏幕首行文本与录制时一致。
        let mut w = CastWriter::new(20, 4);
        w.record_output(b"hello\r\nworld");
        let text = w.to_cast();
        let cast = Cast::parse(&text);
        let screen = cast.replay();
        assert_eq!(screen.cols, 20);
        assert_eq!(screen.rows, 4);
        let row0: String = (0..20)
            .map(|c| char::from_u32(screen.cell_at(0, c).code).unwrap_or(' '))
            .collect();
        let row1: String = (0..20)
            .map(|c| char::from_u32(screen.cell_at(1, c).code).unwrap_or(' '))
            .collect();
        assert!(row0.starts_with("hello"), "row0={:?}", row0);
        assert!(row1.starts_with("world"), "row1={:?}", row1);
    }

    #[test]
    fn replay_honors_resize_event() {
        let cast = Cast {
            width: 10,
            height: 2,
            timestamp: None,
            events: vec![CastEvent {
                time: 0.0,
                kind: CastEventKind::Resize,
                data: "40x12".into(),
            }],
        };
        let screen = cast.replay();
        assert_eq!((screen.cols, screen.rows), (40, 12));
    }

    #[test]
    fn split_respects_commas_in_strings() {
        let parts = split_top_level("\"a,b\",c", ',');
        assert_eq!(parts.len(), 2);
        assert_eq!(parts[0], "\"a,b\"");
    }
}
