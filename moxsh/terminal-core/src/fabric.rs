//! MFP v1（Moxsh Fabric Protocol）运行时：dsh 式「一切皆插件」的语言无关内核。
//!
//! 插件是外部子进程，通过 stdin/stdout 的 NDJSON + JSON-RPC 2.0 子集通信；
//! 任何能读写 stdin/stdout 的进程（Python / Node / Shell / Go / Rust / C）都能当插件。
//! 权威规范见 `docs/plugin-fabric-protocol.md`，本模块严格按它实现。
//!
//! # 设计要点
//! - 零外部依赖：JSON 解析器/序列化器在本文件内手写（crate 禁止引入 serde）。
//! - 可逆副作用：每次 contribution 注册压入 [`UndoStack`]，禁用/崩溃时逆序撤销并恢复前任，
//!   宿主不依赖插件自己清理（dsh Cordis 核心语义）。
//! - 唯一信任锚：官方插件市场 `market.*` 不可替换/卸载；**其余一切（含内核自带功能）
//!   都是可被替换的插槽**。内核内置能力以官方默认 bundle 注册，第三方 `replace` 后
//!   撤销即恢复官方实现（dsh「官方插件只是默认组合」语义）。

use std::collections::HashMap;
use std::io::{BufRead, BufReader, Write};
use std::path::{Path, PathBuf};
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

// ══════════════════════════════ 常量（协议基线） ══════════════════════════════

/// 单行 NDJSON 上限 1 MiB（协议 §1）：超限宿主杀进程并标记 FAULTED。
pub const MAX_LINE_BYTES: usize = 1024 * 1024;
/// `initialize` 握手超时（协议 §2）：5s 未响应 → FAULTED，不注册任何能力。
pub const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(5);
/// 普通 RPC 调用超时。
pub const CALL_TIMEOUT: Duration = Duration::from_secs(5);
/// 插件 `disabled` 后自行撤销并退出的宽限期（协议 §2：2s，否则 kill）。
pub const SHUTDOWN_TIMEOUT: Duration = Duration::from_secs(2);

const POLL_INTERVAL: Duration = Duration::from_millis(5);
const MAX_JSON_DEPTH: usize = 64;

/// 协议 §7 错误码（字符串符号名，直接进 JSON-RPC `error.code`）。
pub const ERR_RESERVED_SLOT: &str = "ERR_RESERVED_SLOT";
pub const ERR_PERMISSION: &str = "ERR_PERMISSION";
pub const ERR_TIMEOUT: &str = "ERR_TIMEOUT";
pub const ERR_FAULTED: &str = "ERR_FAULTED";
pub const ERR_BAD_MANIFEST: &str = "ERR_BAD_MANIFEST";

/// 协议 §3 的 10 类能力插槽（contributes）。
pub const CONTRIBUTION_TYPES: &[&str] = &[
    "tool",
    "skill",
    "command",
    "ui",
    "theme",
    "keybinding",
    "session-backend",
    "inference-backend",
    "renderer",
    "provider",
];

/// 唯一信任锚：官方插件市场。除它以外，官方内置功能也是「默认 bundle」的插槽，
/// 一律可被第三方插件替换，撤销后恢复（dsh 式「官方插件平起平坐」）。
pub const OFFICIAL_MARKET_SLOT: &str = "provider:market.official";
/// 官方默认 bundle 的 owner 标识：内核启动即注册，占据默认插槽，可被替换。
pub const OFFICIAL_BUNDLE_OWNER: &str = "bundle.official";

/// 官方默认 bundle 提供的能力插槽（`(类型, 名称, 描述)`）。
/// 它们是终端的内置功能——命令、主题、渲染器、会话/推理后端等——
/// 以「默认 provider」身份占据插槽，第三方插件可 replace 覆盖，撤销后自动恢复。
pub const OFFICIAL_BUNDLE_SLOTS: &[(&str, &str, &str)] = &[
    ("command", "clear", "清屏命令"),
    ("command", "compact", "回滚区清理命令"),
    ("theme", "glass", "液态玻璃主题"),
    ("renderer", "gpu", "GPU 终端渲染器"),
    ("renderer", "cpu", "CPU 终端渲染器"),
    ("session-backend", "local-pty", "本地 PTY 会话后端"),
    ("session-backend", "ssh", "SSH 会话后端"),
    ("inference-backend", "llama-cpp", "本地 llama.cpp 推理后端"),
    ("keybinding", "palette", "命令面板快捷键"),
    ("ui", "palette", "命令面板 UI 区块"),
    ("ui", "statusbar", "状态栏 UI 区块"),
];

/// C-ABI 整数错误码（0 = 成功；-99 由 lib.rs 的 MOXSH_ERR_PANIC 保留）。
pub const FABRIC_OK: i32 = 0;
pub const FABRIC_ERR_RESERVED_SLOT: i32 = -1;
pub const FABRIC_ERR_PERMISSION: i32 = -2;
pub const FABRIC_ERR_TIMEOUT: i32 = -3;
pub const FABRIC_ERR_FAULTED: i32 = -4;
pub const FABRIC_ERR_BAD_MANIFEST: i32 = -5;
pub const FABRIC_ERR_INVALID_ARG: i32 = -6;
pub const FABRIC_ERR_NOT_FOUND: i32 = -7;

// ══════════════════════════════ 零依赖 JSON ══════════════════════════════

/// 够用且严格的 JSON 值。对象用 `Vec<(String, JsonValue)>` 保序，
/// 使序列化结果稳定可测（序列化/解析闭环不丢字段顺序）。
#[derive(Debug, Clone, PartialEq)]
pub enum JsonValue {
    Null,
    Bool(bool),
    Num(f64),
    Str(String),
    Arr(Vec<JsonValue>),
    Obj(Vec<(String, JsonValue)>),
}

impl JsonValue {
    pub fn get(&self, key: &str) -> Option<&JsonValue> {
        match self {
            JsonValue::Obj(entries) => entries.iter().find(|(k, _)| k == key).map(|(_, v)| v),
            _ => None,
        }
    }

    pub fn as_str(&self) -> Option<&str> {
        if let JsonValue::Str(s) = self {
            Some(s)
        } else {
            None
        }
    }

    pub fn as_bool(&self) -> Option<bool> {
        if let JsonValue::Bool(b) = self {
            Some(*b)
        } else {
            None
        }
    }

    pub fn as_f64(&self) -> Option<f64> {
        if let JsonValue::Num(n) = self {
            Some(*n)
        } else {
            None
        }
    }

    pub fn as_u64(&self) -> Option<u64> {
        match self.as_f64() {
            Some(n) if n >= 0.0 && n.fract() == 0.0 && n <= u64::MAX as f64 => Some(n as u64),
            _ => None,
        }
    }

    pub fn as_array(&self) -> Option<&[JsonValue]> {
        if let JsonValue::Arr(a) = self {
            Some(a)
        } else {
            None
        }
    }

    pub fn as_object(&self) -> Option<&[(String, JsonValue)]> {
        if let JsonValue::Obj(o) = self {
            Some(o)
        } else {
            None
        }
    }

    pub fn is_null(&self) -> bool {
        matches!(self, JsonValue::Null)
    }

    /// 取字符串数组（如 permissions / contributes 名），非字符串项被忽略。
    pub fn string_array(&self) -> Vec<String> {
        self.as_array()
            .map(|a| {
                a.iter()
                    .filter_map(|v| v.as_str().map(str::to_string))
                    .collect()
            })
            .unwrap_or_default()
    }

    /// 严格解析一个完整 JSON 文档；任何非法输入返回 Err，绝不 panic。
    pub fn parse(input: &str) -> Result<Self, String> {
        let mut p = JsonParser {
            bytes: input.as_bytes(),
            pos: 0,
            depth: 0,
        };
        p.skip_ws();
        let value = p.value()?;
        p.skip_ws();
        if p.pos != p.bytes.len() {
            return Err(format!("JSON 尾部有多余字节 @{}", p.pos));
        }
        Ok(value)
    }

    /// 构造 JSON 对象（键值顺序即输入顺序）。
    pub fn obj(entries: Vec<(&str, JsonValue)>) -> Self {
        JsonValue::Obj(
            entries
                .into_iter()
                .map(|(k, v)| (k.to_string(), v))
                .collect(),
        )
    }

    pub fn string(s: impl Into<String>) -> Self {
        JsonValue::Str(s.into())
    }
}

impl std::fmt::Display for JsonValue {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            JsonValue::Null => write!(f, "null"),
            JsonValue::Bool(b) => write!(f, "{b}"),
            JsonValue::Num(n) => {
                if n.fract() == 0.0 && n.is_finite() && n.abs() < 1e15 {
                    write!(f, "{}", *n as i64)
                } else {
                    write!(f, "{n}")
                }
            }
            JsonValue::Str(s) => write!(f, "{}", escape_json(s)),
            JsonValue::Arr(items) => {
                write!(f, "[")?;
                for (i, v) in items.iter().enumerate() {
                    if i > 0 {
                        write!(f, ",")?;
                    }
                    write!(f, "{v}")?;
                }
                write!(f, "]")
            }
            JsonValue::Obj(entries) => {
                write!(f, "{{")?;
                for (i, (k, v)) in entries.iter().enumerate() {
                    if i > 0 {
                        write!(f, ",")?;
                    }
                    write!(f, "{}:{v}", escape_json(k))?;
                }
                write!(f, "}}")
            }
        }
    }
}

/// JSON 字符串转义（含控制符的 `\\u00XX`），与 Python `json.dumps` 互通。
fn escape_json(s: &str) -> String {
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

struct JsonParser<'a> {
    bytes: &'a [u8],
    pos: usize,
    depth: usize,
}

impl JsonParser<'_> {
    fn skip_ws(&mut self) {
        while matches!(self.bytes.get(self.pos), Some(b' ' | b'\t' | b'\n' | b'\r')) {
            self.pos += 1;
        }
    }

    fn value(&mut self) -> Result<JsonValue, String> {
        if self.depth > MAX_JSON_DEPTH {
            return Err("JSON 嵌套过深".into());
        }
        self.skip_ws();
        let c = *self.bytes.get(self.pos).ok_or("JSON 意外结束")?;
        match c {
            b'n' => {
                self.literal(b"null")?;
                Ok(JsonValue::Null)
            }
            b't' => {
                self.literal(b"true")?;
                Ok(JsonValue::Bool(true))
            }
            b'f' => {
                self.literal(b"false")?;
                Ok(JsonValue::Bool(false))
            }
            b'"' => Ok(JsonValue::Str(self.string()?)),
            b'[' => self.array(),
            b'{' => self.object(),
            b'-' | b'0'..=b'9' => self.number(),
            _ => Err(format!("非法 JSON 字节 {} @{}", c as char, self.pos)),
        }
    }

    fn literal(&mut self, lit: &[u8]) -> Result<(), String> {
        if self.bytes.get(self.pos..self.pos + lit.len()) == Some(lit) {
            self.pos += lit.len();
            Ok(())
        } else {
            Err(format!("非法字面量 @{}", self.pos))
        }
    }

    fn string(&mut self) -> Result<String, String> {
        self.pos += 1; // 跳过起始 '"'
        let mut out = String::new();
        loop {
            let c = *self.bytes.get(self.pos).ok_or("字符串未闭合")?;
            self.pos += 1;
            match c {
                b'"' => return Ok(out),
                b'\\' => {
                    let e = *self.bytes.get(self.pos).ok_or("非法转义")?;
                    self.pos += 1;
                    match e {
                        b'"' => out.push('"'),
                        b'\\' => out.push('\\'),
                        b'/' => out.push('/'),
                        b'b' => out.push('\u{08}'),
                        b'f' => out.push('\u{0c}'),
                        b'n' => out.push('\n'),
                        b'r' => out.push('\r'),
                        b't' => out.push('\t'),
                        b'u' => out.push(self.unicode_escape()?),
                        _ => return Err(format!("非法转义 \\{} @{}", e as char, self.pos)),
                    }
                }
                0..=31 => return Err("字符串内含裸控制符".into()),
                _ => {
                    let width = utf8_width(c);
                    let start = self.pos - 1;
                    let end = start + width;
                    if end > self.bytes.len() {
                        return Err("UTF-8 截断".into());
                    }
                    let s = std::str::from_utf8(&self.bytes[start..end])
                        .map_err(|_| "非法 UTF-8".to_string())?;
                    out.push_str(s);
                    self.pos = end;
                }
            }
        }
    }

    fn unicode_escape(&mut self) -> Result<char, String> {
        let hex = self
            .bytes
            .get(self.pos..self.pos + 4)
            .ok_or("Unicode 转义截断")?;
        let s = std::str::from_utf8(hex).map_err(|_| "非法 Unicode 转义".to_string())?;
        let cp = u32::from_str_radix(s, 16).map_err(|_| "非法 Unicode 转义".to_string())?;
        self.pos += 4;
        if (0xd800..=0xdbff).contains(&cp) {
            // 高代理项：必须紧跟 \uDC00-\uDFFF。
            if self.bytes.get(self.pos..self.pos + 2) != Some(b"\\u") {
                return Err("代理项缺失低位".into());
            }
            let hex2 = self
                .bytes
                .get(self.pos + 2..self.pos + 6)
                .ok_or("代理对截断")?;
            let s2 = std::str::from_utf8(hex2).map_err(|_| "非法代理对".to_string())?;
            let low = u32::from_str_radix(s2, 16).map_err(|_| "非法代理对".to_string())?;
            if !(0xdc00..=0xdfff).contains(&low) {
                return Err("非法代理对低位".into());
            }
            self.pos += 6;
            let combined = 0x10000 + ((cp - 0xd800) << 10) + (low - 0xdc00);
            char::from_u32(combined).ok_or("非法 Unicode 码点".into())
        } else {
            char::from_u32(cp).ok_or("非法 Unicode 码点".into())
        }
    }

    fn number(&mut self) -> Result<JsonValue, String> {
        let start = self.pos;
        if self.bytes.get(self.pos) == Some(&b'-') {
            self.pos += 1;
        }
        // JSON 不允许前导零（"01" 非法）。
        if self.bytes.get(self.pos) == Some(&b'0') {
            self.pos += 1;
            if matches!(self.bytes.get(self.pos), Some(b'0'..=b'9')) {
                return Err("数字含前导零".into());
            }
        } else {
            if !matches!(self.bytes.get(self.pos), Some(b'1'..=b'9')) {
                return Err(format!("非法数字 @{}", self.pos));
            }
            while matches!(self.bytes.get(self.pos), Some(b'0'..=b'9')) {
                self.pos += 1;
            }
        }
        if self.bytes.get(self.pos) == Some(&b'.') {
            self.pos += 1;
            if !matches!(self.bytes.get(self.pos), Some(b'0'..=b'9')) {
                return Err("小数点后缺数字".into());
            }
            while matches!(self.bytes.get(self.pos), Some(b'0'..=b'9')) {
                self.pos += 1;
            }
        }
        if matches!(self.bytes.get(self.pos), Some(b'e' | b'E')) {
            self.pos += 1;
            if matches!(self.bytes.get(self.pos), Some(b'+' | b'-')) {
                self.pos += 1;
            }
            if !matches!(self.bytes.get(self.pos), Some(b'0'..=b'9')) {
                return Err("指数缺数字".into());
            }
            while matches!(self.bytes.get(self.pos), Some(b'0'..=b'9')) {
                self.pos += 1;
            }
        }
        let s = std::str::from_utf8(&self.bytes[start..self.pos])
            .map_err(|_| "非法数字".to_string())?;
        let n = s.parse::<f64>().map_err(|_| "非法数字".to_string())?;
        if !n.is_finite() {
            return Err("非有限数字".into());
        }
        Ok(JsonValue::Num(n))
    }

    fn array(&mut self) -> Result<JsonValue, String> {
        self.pos += 1;
        self.depth += 1;
        let mut items = Vec::new();
        self.skip_ws();
        if self.bytes.get(self.pos) == Some(&b']') {
            self.pos += 1;
            self.depth -= 1;
            return Ok(JsonValue::Arr(items));
        }
        loop {
            items.push(self.value()?);
            self.skip_ws();
            match self.bytes.get(self.pos) {
                Some(b',') => self.pos += 1,
                Some(b']') => {
                    self.pos += 1;
                    break;
                }
                _ => return Err(format!("数组缺少 , 或 ] @{}", self.pos)),
            }
        }
        self.depth -= 1;
        Ok(JsonValue::Arr(items))
    }

    fn object(&mut self) -> Result<JsonValue, String> {
        self.pos += 1;
        self.depth += 1;
        let mut entries = Vec::new();
        self.skip_ws();
        if self.bytes.get(self.pos) == Some(&b'}') {
            self.pos += 1;
            self.depth -= 1;
            return Ok(JsonValue::Obj(entries));
        }
        loop {
            self.skip_ws();
            if self.bytes.get(self.pos) != Some(&b'"') {
                return Err(format!("对象键不是字符串 @{}", self.pos));
            }
            let key = self.string()?;
            self.skip_ws();
            if self.bytes.get(self.pos) != Some(&b':') {
                return Err(format!("对象键缺少冒号 @{}", self.pos));
            }
            self.pos += 1;
            let value = self.value()?;
            entries.push((key, value));
            self.skip_ws();
            match self.bytes.get(self.pos) {
                Some(b',') => self.pos += 1,
                Some(b'}') => {
                    self.pos += 1;
                    break;
                }
                _ => return Err(format!("对象缺少 , 或 }} @{}", self.pos)),
            }
        }
        self.depth -= 1;
        Ok(JsonValue::Obj(entries))
    }
}

fn utf8_width(c: u8) -> usize {
    match c {
        0x00..=0x7f => 1,
        0xc0..=0xdf => 2,
        0xe0..=0xef => 3,
        0xf0..=0xf7 => 4,
        _ => 1,
    }
}

/// NDJSON 行拆分（协议 §1）：超限行/非法 UTF-8 返回 Err，不 panic。
pub fn split_ndjson(bytes: &[u8]) -> Result<Vec<String>, String> {
    let mut lines = Vec::new();
    for raw in bytes.split(|b| *b == b'\n') {
        if raw.is_empty() {
            continue;
        }
        if raw.len() > MAX_LINE_BYTES {
            return Err(format!("NDJSON 行超 1MiB（{}B）", raw.len()));
        }
        let body = if raw.last() == Some(&b'\r') {
            &raw[..raw.len() - 1]
        } else {
            raw
        };
        if body.is_empty() {
            continue;
        }
        lines.push(
            std::str::from_utf8(body)
                .map_err(|_| "NDJSON 非法 UTF-8".to_string())?
                .to_string(),
        );
    }
    Ok(lines)
}

// ══════════════════════════════ JSON-RPC 2.0 子集 ══════════════════════════════

#[derive(Debug, Clone, PartialEq)]
pub struct RpcError {
    pub code: String,
    pub message: String,
}

impl RpcError {
    pub fn new(code: &str, message: impl Into<String>) -> Self {
        Self {
            code: code.to_string(),
            message: message.into(),
        }
    }

    pub fn to_json(&self) -> JsonValue {
        JsonValue::obj(vec![
            ("code", JsonValue::string(self.code.clone())),
            ("message", JsonValue::string(self.message.clone())),
        ])
    }

    pub fn from_json(v: &JsonValue) -> Option<Self> {
        let code = v.get("code")?.as_str()?.to_string();
        let message = v
            .get("message")
            .and_then(|m| m.as_str())
            .unwrap_or("")
            .to_string();
        Some(Self { code, message })
    }
}

/// 请求（有 method；id 可选，无 id 即通知）。
#[derive(Debug, Clone, PartialEq)]
pub struct RpcRequest {
    pub id: Option<u64>,
    pub method: String,
    pub params: Option<JsonValue>,
}

impl RpcRequest {
    pub fn new(id: Option<u64>, method: impl Into<String>, params: Option<JsonValue>) -> Self {
        Self {
            id,
            method: method.into(),
            params,
        }
    }

    pub fn to_json(&self) -> JsonValue {
        let mut entries = vec![("jsonrpc", JsonValue::string("2.0"))];
        if let Some(id) = self.id {
            entries.push(("id", JsonValue::Num(id as f64)));
        }
        entries.push(("method", JsonValue::string(self.method.clone())));
        if let Some(params) = &self.params {
            entries.push(("params", params.clone()));
        }
        JsonValue::obj(entries)
    }

    pub fn to_line(&self) -> String {
        format!("{}\n", self.to_json())
    }

    pub fn from_json(v: &JsonValue) -> Option<Self> {
        if let Some(j) = v.get("jsonrpc") {
            if j.as_str() != Some("2.0") {
                return None;
            }
        }
        let method = v.get("method")?.as_str()?.to_string();
        let id = v.get("id").and_then(|x| x.as_u64());
        let params = v.get("params").cloned();
        Some(Self { id, method, params })
    }
}

/// 响应（有 result 或 error；无 method）。
#[derive(Debug, Clone, PartialEq)]
pub struct RpcResponse {
    pub id: Option<u64>,
    pub result: Option<JsonValue>,
    pub error: Option<RpcError>,
}

impl RpcResponse {
    pub fn ok(id: u64, result: JsonValue) -> Self {
        Self {
            id: Some(id),
            result: Some(result),
            error: None,
        }
    }

    pub fn err(id: Option<u64>, code: &str, message: impl Into<String>) -> Self {
        Self {
            id,
            result: None,
            error: Some(RpcError::new(code, message)),
        }
    }

    pub fn to_json(&self) -> JsonValue {
        let id = match self.id {
            Some(id) => JsonValue::Num(id as f64),
            None => JsonValue::Null,
        };
        let mut entries = vec![("jsonrpc", JsonValue::string("2.0")), ("id", id)];
        if let Some(error) = &self.error {
            entries.push(("error", error.to_json()));
        } else {
            entries.push(("result", self.result.clone().unwrap_or(JsonValue::Null)));
        }
        JsonValue::obj(entries)
    }

    pub fn to_line(&self) -> String {
        format!("{}\n", self.to_json())
    }

    pub fn from_json(v: &JsonValue) -> Option<Self> {
        if v.get("method").is_some() {
            return None;
        }
        if let Some(j) = v.get("jsonrpc") {
            if j.as_str() != Some("2.0") {
                return None;
            }
        }
        let id = v.get("id").and_then(|x| x.as_u64());
        if let Some(error) = v.get("error") {
            if !error.is_null() {
                return Some(Self {
                    id,
                    result: None,
                    error: RpcError::from_json(error),
                });
            }
        }
        if let Some(result) = v.get("result") {
            return Some(Self {
                id,
                result: Some(result.clone()),
                error: None,
            });
        }
        None
    }
}

// ══════════════════════════════ 清单 / 贡献 ══════════════════════════════

/// 唯一保留 id 前缀（协议 §0/§5）：官方市场 `market.*` 是信任锚。
/// `kernel.*` 已不再是保留前缀——内核自带功能改为「官方默认 bundle」注册进同一插槽表，
/// 与第三方插件平起平坐、可被替换。仅保留 `market.` 保证市场本体永不被冒名/替换。
pub fn is_reserved_id(id: &str) -> bool {
    id.starts_with("market.")
}

/// replace 目标是否为保留插槽：$OFFICIAL_MARKET_SLOT 信任锚不可替换。
/// 官方默认 bundle（`bundle.official` / `kernel.*`）的插槽**可以**被替换。
pub fn is_reserved_slot(slot: &str) -> bool {
    slot == OFFICIAL_MARKET_SLOT || slot.split(':').any(|p| p == "market.official")
}

/// `replace: true` 替换同 name 实现；`replace: "<slot-id>"` 替换指定实现。
#[derive(Debug, Clone, PartialEq)]
pub enum ReplaceSpec {
    SameName,
    Target(String),
}

#[derive(Debug, Clone)]
pub struct Contribution {
    pub ctype: String,
    pub name: String,
    pub title: Option<String>,
    pub schema: Option<JsonValue>,
    pub command: Option<String>,
    pub slot: Option<String>,
    pub keybinding: Option<String>,
    pub replace: Option<ReplaceSpec>,
}

impl Contribution {
    pub fn from_json(v: &JsonValue) -> Option<Self> {
        let ctype = v.get("type")?.as_str()?.to_string();
        if !CONTRIBUTION_TYPES.contains(&ctype.as_str()) {
            return None;
        }
        let slot = v.get("slot").and_then(|x| x.as_str()).map(str::to_string);
        let name = v
            .get("name")
            .and_then(|x| x.as_str())
            .or(slot.as_deref())
            .unwrap_or("")
            .to_string();
        if name.is_empty() {
            return None;
        }
        let replace = match v.get("replace") {
            Some(JsonValue::Bool(true)) => Some(ReplaceSpec::SameName),
            Some(JsonValue::Str(s)) => Some(ReplaceSpec::Target(s.clone())),
            _ => None,
        };
        Some(Self {
            ctype,
            name,
            title: v.get("title").and_then(|x| x.as_str()).map(str::to_string),
            schema: v.get("schema").cloned(),
            command: v
                .get("command")
                .and_then(|x| x.as_str())
                .map(str::to_string),
            slot,
            keybinding: v.get("key").and_then(|x| x.as_str()).map(str::to_string),
            replace,
        })
    }

    /// 插槽键：`ui` 用 `slot` 字段，其余用 `name`；前缀类型避免跨类冲突。
    pub fn slot_key(&self) -> String {
        let id = if self.ctype == "ui" {
            self.slot.as_deref().unwrap_or(&self.name)
        } else {
            &self.name
        };
        format!("{}:{}", self.ctype, id)
    }

    /// 该 contribution 声称替换的目标 key（用于预校验保留守卫）。
    pub fn replace_key(&self) -> Option<String> {
        match &self.replace {
            Some(ReplaceSpec::SameName) => Some(self.slot_key()),
            Some(ReplaceSpec::Target(t)) => Some(if t.contains(':') {
                t.clone()
            } else {
                format!("{}:{}", self.ctype, t)
            }),
            None => None,
        }
    }

    /// 实际写入插槽表的 key：显式 `replace: "renderer:gpu"` 时必须写入目标 key，
    /// 否则「替换」只通过校验却注册到自己的名字上（旧 bug：官方实现并未被替换）。
    pub fn target_key(&self) -> String {
        self.replace_key().unwrap_or_else(|| self.slot_key())
    }
}

#[derive(Debug, Clone)]
pub struct PluginManifest {
    pub id: String,
    pub name: String,
    pub version: String,
    pub plugin_type: String,
    pub runtime: Option<String>,
    pub entry: Option<String>,
    pub contributes: Vec<Contribution>,
    pub replaceable: bool,
    pub permissions: Vec<String>,
    pub schema_version: Option<String>,
    pub min_plugin_api: Option<String>,
    /// manifest 所在目录，用于把相对 `entry` 解析为绝对路径。
    pub package_root: Option<PathBuf>,
}

impl PluginManifest {
    pub fn from_json(v: &JsonValue) -> Result<Self, FabricError> {
        let get = |k: &str| {
            v.get(k)
                .and_then(|x| x.as_str())
                .map(str::to_string)
                .unwrap_or_default()
        };
        let id = get("id");
        let name = get("name");
        let version = get("version");
        if id.is_empty() || name.is_empty() || version.is_empty() {
            return Err(FabricError::bad_manifest("id/name/version 必填"));
        }
        if is_reserved_id(&id) {
            return Err(FabricError::reserved(format!("保留 id 前缀不可用：{id}")));
        }
        let contributes = v
            .get("contributes")
            .and_then(|x| x.as_array())
            .map(|arr| {
                arr.iter()
                    .filter_map(Contribution::from_json)
                    .collect::<Vec<_>>()
            })
            .unwrap_or_default();
        for c in &contributes {
            if let Some(target) = c.replace_key() {
                if is_reserved_slot(&target) || is_reserved_slot(&c.name) {
                    return Err(FabricError::reserved(format!(
                        "替换目标为保留插槽：{target}"
                    )));
                }
            }
        }
        let schema_version = v
            .get("schemaVersion")
            .and_then(|x| x.as_str())
            .map(str::to_string);
        Ok(Self {
            id,
            name,
            version,
            plugin_type: get("type"),
            runtime: v
                .get("runtime")
                .and_then(|x| x.as_str())
                .map(str::to_string),
            entry: v.get("entry").and_then(|x| x.as_str()).map(str::to_string),
            contributes,
            replaceable: v
                .get("replaceable")
                .and_then(|x| x.as_bool())
                .unwrap_or(true),
            permissions: v
                .get("permissions")
                .map(|x| x.string_array())
                .unwrap_or_default(),
            schema_version,
            min_plugin_api: v
                .get("minPluginApi")
                .and_then(|x| x.as_str())
                .map(str::to_string),
            // 宿主注入的绝对包根：把 v2 清单里的相对 entry 解析到已安装目录。
            // JNI 侧传来该字段，外部进程才会从正确目录启动；缺省保持 None
            // （旧行为：按当前工作目录解析），不破坏已有单测。
            package_root: v
                .get("packageRoot")
                .and_then(|x| x.as_str())
                .filter(|s| !s.is_empty())
                .map(PathBuf::from),
        })
    }

    pub fn from_json_str(s: &str) -> Result<Self, FabricError> {
        let v = JsonValue::parse(s).map_err(FabricError::bad_manifest)?;
        Self::from_json(&v)
    }

    /// 把相对 `entry` 解析到包根下。
    pub fn resolve_entry(&self, entry: &str) -> PathBuf {
        let p = Path::new(entry);
        if p.is_absolute() {
            p.to_path_buf()
        } else {
            match &self.package_root {
                Some(root) => root.join(p),
                None => p.to_path_buf(),
            }
        }
    }
}

// ══════════════════════════════ FabricError ══════════════════════════════

#[derive(Debug, Clone, PartialEq)]
pub struct FabricError {
    pub code: String,
    pub message: String,
}

impl FabricError {
    pub fn new(code: &str, message: impl Into<String>) -> Self {
        Self {
            code: code.to_string(),
            message: message.into(),
        }
    }

    pub fn bad_manifest(message: impl Into<String>) -> Self {
        Self::new(ERR_BAD_MANIFEST, message)
    }

    pub fn reserved(message: impl Into<String>) -> Self {
        Self::new(ERR_RESERVED_SLOT, message)
    }

    pub fn permission(message: impl Into<String>) -> Self {
        Self::new(ERR_PERMISSION, message)
    }

    pub fn timeout(message: impl Into<String>) -> Self {
        Self::new(ERR_TIMEOUT, message)
    }

    pub fn faulted(message: impl Into<String>) -> Self {
        Self::new(ERR_FAULTED, message)
    }
}

impl std::fmt::Display for FabricError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}: {}", self.code, self.message)
    }
}

impl std::error::Error for FabricError {}

/// FabricError → C-ABI 整数错误码。
pub fn error_code(e: &FabricError) -> i32 {
    match e.code.as_str() {
        ERR_RESERVED_SLOT => FABRIC_ERR_RESERVED_SLOT,
        ERR_PERMISSION => FABRIC_ERR_PERMISSION,
        ERR_TIMEOUT => FABRIC_ERR_TIMEOUT,
        ERR_FAULTED => FABRIC_ERR_FAULTED,
        ERR_BAD_MANIFEST => FABRIC_ERR_BAD_MANIFEST,
        _ => FABRIC_ERR_INVALID_ARG,
    }
}

// ══════════════════════════════ 插槽注册表 + 撤销栈 ══════════════════════════════

#[derive(Debug, Clone)]
pub struct SlotEntry {
    pub contribution: Contribution,
    pub owner: String,
}

#[derive(Debug, Default)]
pub struct SlotRegistry {
    slots: HashMap<String, SlotEntry>,
}

impl SlotRegistry {
    pub fn new() -> Self {
        Self::default()
    }

    /// 注册插槽，返回被替换的前任（若有）。
    pub fn register(&mut self, key: String, entry: SlotEntry) -> Option<SlotEntry> {
        self.slots.insert(key, entry)
    }

    pub fn get(&self, key: &str) -> Option<&SlotEntry> {
        self.slots.get(key)
    }

    pub fn remove(&mut self, key: &str) -> Option<SlotEntry> {
        self.slots.remove(key)
    }

    pub fn len(&self) -> usize {
        self.slots.len()
    }

    pub fn is_empty(&self) -> bool {
        self.slots.is_empty()
    }

    pub fn keys(&self) -> Vec<String> {
        let mut keys: Vec<String> = self.slots.keys().cloned().collect();
        keys.sort();
        keys
    }

    /// 稳定序列化的插槽快照（list_slots C-ABI 用）。
    pub fn to_json(&self) -> JsonValue {
        let entries: Vec<JsonValue> = self
            .keys()
            .into_iter()
            .filter_map(|key| {
                self.slots.get(&key).map(|e| {
                    JsonValue::obj(vec![
                        ("key", JsonValue::string(key.clone())),
                        ("type", JsonValue::string(e.contribution.ctype.clone())),
                        ("name", JsonValue::string(e.contribution.name.clone())),
                        ("owner", JsonValue::string(e.owner.clone())),
                    ])
                })
            })
            .collect();
        JsonValue::Arr(entries)
    }
}

#[derive(Debug, Clone)]
enum UndoAction {
    /// 新增插槽：撤销时删除（仅当仍属于该插件）。
    Added { owner: String, key: String },
    /// 替换插槽：撤销时恢复前任实现（不依赖插件自身清理）。
    Replaced {
        owner: String,
        key: String,
        previous: Box<SlotEntry>,
    },
}

#[derive(Debug, Default)]
pub struct UndoStack {
    actions: Vec<UndoAction>,
}

impl UndoStack {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn push_added(&mut self, owner: &str, key: &str) {
        self.actions.push(UndoAction::Added {
            owner: owner.to_string(),
            key: key.to_string(),
        });
    }

    pub fn push_replaced(&mut self, owner: &str, key: &str, previous: SlotEntry) {
        self.actions.push(UndoAction::Replaced {
            owner: owner.to_string(),
            key: key.to_string(),
            previous: Box::new(previous),
        });
    }

    pub fn len(&self) -> usize {
        self.actions.len()
    }

    pub fn is_empty(&self) -> bool {
        self.actions.is_empty()
    }

    /// 逆序撤销属于 `owner` 的全部动作，恢复被替换的前任；返回受影响的 key（按撤销顺序）。
    ///
    /// 这是 dsh Cordis 的可逆副作用语义：后加载者替换前任，卸载时按逆序回滚。
    pub fn undo(&mut self, owner: &str, registry: &mut SlotRegistry) -> Vec<String> {
        let mut affected = Vec::new();
        let mut i = self.actions.len();
        while i > 0 {
            i -= 1;
            let belongs = match &self.actions[i] {
                UndoAction::Added { owner: o, .. } | UndoAction::Replaced { owner: o, .. } => {
                    o == owner
                }
            };
            if !belongs {
                continue;
            }
            match self.actions[i].clone() {
                UndoAction::Added { key, .. } => {
                    // 仅当该 key 当前仍属于本插件才删除，避免误删后来者。
                    if registry.get(&key).map(|e| e.owner.as_str()) == Some(owner) {
                        registry.remove(&key);
                        affected.push(key);
                    }
                }
                UndoAction::Replaced { key, previous, .. } => {
                    registry.register(key.clone(), *previous);
                    affected.push(key);
                }
            }
            self.actions.remove(i);
        }
        affected
    }
}

// ══════════════════════════════ 权限 / 审计 ══════════════════════════════

#[derive(Debug, Clone, PartialEq)]
pub struct AuditEntry {
    pub plugin: String,
    pub method: String,
    pub granted: bool,
    pub reason: String,
}

/// JSON-RPC 方法 → 所需权限（协议 §4 的 10 项权限集合）。
pub fn required_permission(method: &str) -> Option<&'static str> {
    match method {
        "run_command" | "command/run" => Some("run_command"),
        "session/create" | "session/close" | "session/write" => Some("manage_sessions"),
        "screen/read" => Some("read_screen"),
        "network/request" => Some("network"),
        "storage/read" | "storage/write" => Some("storage"),
        "events/subscribe" => Some("subscribe_events"),
        "skill/register" => Some("register_skill"),
        "clipboard/read" | "clipboard/write" => Some("clipboard"),
        "notification/post" => Some("post_notification"),
        "vibrate" => Some("vibrate"),
        _ => None,
    }
}

fn build_host_handler(
    plugin_id: &str,
    granted: Vec<String>,
    audit: &Arc<Mutex<Vec<AuditEntry>>>,
) -> Arc<dyn Fn(&RpcRequest) -> RpcResponse + Send + Sync> {
    let pid = plugin_id.to_string();
    let audit = Arc::clone(audit);
    Arc::new(move |req| {
        let (allowed, reason) = match required_permission(&req.method) {
            Some(perm) if !granted.iter().any(|p| p == perm) => {
                (false, format!("缺少权限：{perm}"))
            }
            Some(perm) => (true, format!("已授予：{perm}")),
            None => (true, "无需权限".to_string()),
        };
        if let Ok(mut log) = audit.lock() {
            log.push(AuditEntry {
                plugin: pid.clone(),
                method: req.method.clone(),
                granted: allowed,
                reason: reason.clone(),
            });
        }
        if allowed {
            RpcResponse::ok(req.id.unwrap_or(0), JsonValue::string("ok"))
        } else {
            RpcResponse::err(req.id, ERR_PERMISSION, reason)
        }
    })
}

// ══════════════════════════════ 插件进程管理 ══════════════════════════════

type HostHandler = Arc<dyn Fn(&RpcRequest) -> RpcResponse + Send + Sync>;

struct PluginProcess {
    child: Mutex<Child>,
    stdin: Arc<Mutex<ChildStdin>>,
    pending: Arc<Mutex<HashMap<u64, RpcResponse>>>,
    next_id: AtomicU64,
    faulted: Arc<AtomicBool>,
    shutting_down: Arc<AtomicBool>,
    reader: Mutex<Option<JoinHandle<()>>>,
}

impl PluginProcess {
    fn spawn(manifest: &PluginManifest, host_handler: HostHandler) -> Result<Self, FabricError> {
        let mut cmd = match &manifest.runtime {
            Some(rt) => {
                let mut c = Command::new(rt);
                if let Some(entry) = &manifest.entry {
                    c.arg(manifest.resolve_entry(entry));
                }
                c
            }
            None => {
                let entry = manifest
                    .entry
                    .as_ref()
                    .ok_or_else(|| FabricError::bad_manifest("原生插件必须提供 entry"))?;
                Command::new(manifest.resolve_entry(entry))
            }
        };
        cmd.stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null());

        let mut child = cmd
            .spawn()
            .map_err(|e| FabricError::faulted(format!("插件进程启动失败：{e}")))?;
        let stdin = child
            .stdin
            .take()
            .ok_or_else(|| FabricError::faulted("无法获取插件 stdin"))?;
        let stdout = child
            .stdout
            .take()
            .ok_or_else(|| FabricError::faulted("无法获取插件 stdout"))?;

        let stdin = Arc::new(Mutex::new(stdin));
        let pending = Arc::new(Mutex::new(HashMap::new()));
        let faulted = Arc::new(AtomicBool::new(false));
        let shutting_down = Arc::new(AtomicBool::new(false));

        let r_stdin = Arc::clone(&stdin);
        let r_pending = Arc::clone(&pending);
        let r_faulted = Arc::clone(&faulted);
        let r_shutdown = Arc::clone(&shutting_down);
        let reader = std::thread::spawn(move || {
            reader_loop(
                BufReader::new(stdout),
                r_stdin,
                r_pending,
                r_faulted,
                r_shutdown,
                host_handler,
            );
        });

        Ok(Self {
            child: Mutex::new(child),
            stdin,
            pending,
            next_id: AtomicU64::new(1),
            faulted,
            shutting_down,
            reader: Mutex::new(Some(reader)),
        })
    }

    fn is_faulted(&self) -> bool {
        self.faulted.load(Ordering::SeqCst)
    }

    fn send_line(&self, line: &str) -> Result<(), FabricError> {
        let mut stdin = self
            .stdin
            .lock()
            .map_err(|_| FabricError::faulted("插件 stdin 锁中毒"))?;
        stdin
            .write_all(line.as_bytes())
            .map_err(|_| FabricError::faulted("写插件 stdin 失败"))?;
        stdin
            .flush()
            .map_err(|_| FabricError::faulted("flush 插件 stdin 失败"))?;
        Ok(())
    }

    fn call(
        &self,
        method: &str,
        params: Option<JsonValue>,
        timeout: Duration,
    ) -> Result<RpcResponse, FabricError> {
        if self.is_faulted() {
            return Err(FabricError::faulted("插件已 FAULTED"));
        }
        let id = self.next_id.fetch_add(1, Ordering::SeqCst);
        let req = RpcRequest::new(Some(id), method, params);
        self.send_line(&req.to_line())?;
        let deadline = Instant::now() + timeout;
        loop {
            if let Ok(mut pending) = self.pending.lock() {
                if let Some(resp) = pending.remove(&id) {
                    return Ok(resp);
                }
            }
            if self.is_faulted() {
                return Err(FabricError::faulted("等待响应期间插件 FAULTED"));
            }
            if Instant::now() >= deadline {
                return Err(FabricError::timeout(format!("调用 {method} 超时")));
            }
            std::thread::sleep(POLL_INTERVAL);
        }
    }

    fn notify(&self, method: &str, params: Option<JsonValue>) -> Result<(), FabricError> {
        self.send_line(&RpcRequest::new(None, method, params).to_line())
    }

    /// 发 shutdown/disabled，宽限 2s 后 kill；回收读线程。
    fn shutdown(&self) {
        self.shutting_down.store(true, Ordering::SeqCst);
        let _ = self.notify("shutdown", None);
        let deadline = Instant::now() + SHUTDOWN_TIMEOUT;
        if let Ok(mut child) = self.child.lock() {
            loop {
                match child.try_wait() {
                    Ok(Some(_)) => break,
                    Ok(None) => {
                        if Instant::now() >= deadline {
                            let _ = child.kill();
                            let _ = child.wait();
                            break;
                        }
                        std::thread::sleep(POLL_INTERVAL);
                    }
                    Err(_) => {
                        let _ = child.kill();
                        let _ = child.wait();
                        break;
                    }
                }
            }
        }
        if let Ok(mut guard) = self.reader.lock() {
            if let Some(handle) = guard.take() {
                let _ = handle.join();
            }
        }
    }
}

/// stdout 后台读线程：按行解析 NDJSON；识别响应（存 pending）与插件发起的请求（走权限守卫）。
#[allow(clippy::too_many_arguments)]
fn reader_loop<R: BufRead>(
    reader: R,
    stdin: Arc<Mutex<ChildStdin>>,
    pending: Arc<Mutex<HashMap<u64, RpcResponse>>>,
    faulted: Arc<AtomicBool>,
    shutting_down: Arc<AtomicBool>,
    host_handler: HostHandler,
) {
    let mut reader = reader;
    let mut buf = Vec::new();
    loop {
        buf.clear();
        match reader.read_until(b'\n', &mut buf) {
            Ok(0) => break, // EOF：插件退出
            Ok(_) => {}
            Err(_) => {
                faulted.store(true, Ordering::SeqCst);
                break;
            }
        }
        if buf.len() > MAX_LINE_BYTES {
            faulted.store(true, Ordering::SeqCst);
            break;
        }
        while matches!(buf.last(), Some(b'\n' | b'\r')) {
            buf.pop();
        }
        if buf.is_empty() {
            continue;
        }
        let text = match std::str::from_utf8(&buf) {
            Ok(s) => s.to_string(),
            Err(_) => {
                faulted.store(true, Ordering::SeqCst);
                break;
            }
        };
        let value = match JsonValue::parse(&text) {
            Ok(v) => v,
            Err(_) => {
                // 非法协议行 → FAULTED（协议 §2）。
                faulted.store(true, Ordering::SeqCst);
                break;
            }
        };

        if let Some(req) = RpcRequest::from_json(&value) {
            // 插件主动调用宿主能力：权限校验 + 审计，回写响应。
            let resp = host_handler(&req);
            if req.id.is_some() {
                if let Ok(mut out) = stdin.lock() {
                    let _ = out.write_all(resp.to_line().as_bytes());
                    let _ = out.flush();
                }
            }
            continue;
        }
        if let Some(resp) = RpcResponse::from_json(&value) {
            if let Some(id) = resp.id {
                if let Ok(mut map) = pending.lock() {
                    map.insert(id, resp);
                }
            }
            continue;
        }
        faulted.store(true, Ordering::SeqCst);
        break;
    }
    if !shutting_down.load(Ordering::SeqCst) {
        faulted.store(true, Ordering::SeqCst);
    }
}

// ══════════════════════════════ FabricRuntime ══════════════════════════════

struct PluginState {
    manifest: PluginManifest,
    enabled: bool,
    faulted: bool,
    process: Option<Arc<PluginProcess>>,
}

/// MFP v1 运行时：管理插件进程、能力插槽、撤销栈与权限审计。
pub struct FabricRuntime {
    plugins: HashMap<String, PluginState>,
    slots: SlotRegistry,
    undo: UndoStack,
    audit: Arc<Mutex<Vec<AuditEntry>>>,
    granted: HashMap<String, Vec<String>>,
    handshake_timeout: Duration,
}

impl Default for FabricRuntime {
    fn default() -> Self {
        Self::new()
    }
}

impl FabricRuntime {
    /// 空运行时（不预装官方 bundle）：供单元测试从干净插槽表验证注册/撤销语义。
    /// 生产入口请用 [FabricRuntime::with_official_bundle]。
    pub fn new() -> Self {
        Self {
            plugins: HashMap::new(),
            slots: SlotRegistry::new(),
            undo: UndoStack::new(),
            audit: Arc::new(Mutex::new(Vec::new())),
            granted: HashMap::new(),
            handshake_timeout: HANDSHAKE_TIMEOUT,
        }
    }

    /// 生产运行时：预装官方默认 bundle（内置功能作为可替换插槽的默认实现）。
    pub fn with_official_bundle() -> Self {
        let mut rt = Self::new();
        rt.install_official_bundle();
        rt
    }

    /// 安装官方默认 bundle：把终端内置功能注册为插槽的默认 provider。
    ///
    /// 这是 dsh「一切皆插件」的关键落地：内置命令/主题/渲染器/后端不再是写死的
    /// 特权代码，而是与第三方平起平坐的插槽实现。它们纳入同一个撤销栈——
    /// 第三方 `replace` 后 disable 即自动恢复官方实现，无需宿主特判。
    /// 官方 bundle 不入 `plugins` 表（无进程），因此不可被 enable/disable/invoke。
    fn install_official_bundle(&mut self) {
        for &(ctype, name, title) in OFFICIAL_BUNDLE_SLOTS {
            let key = format!("{ctype}:{name}");
            let contribution = Contribution {
                ctype: ctype.to_string(),
                name: name.to_string(),
                title: Some(title.to_string()),
                schema: None,
                command: None,
                slot: None,
                keybinding: None,
                replace: None,
            };
            // 官方默认实现直接写入注册表，不压撤销栈（它永远存在，是回滚的终点）。
            self.slots.register(
                key,
                SlotEntry {
                    contribution,
                    owner: OFFICIAL_BUNDLE_OWNER.to_string(),
                },
            );
        }
    }

    /// 仅供测试收紧握手超时（生产恒为协议规定的 5s）。
    pub fn set_handshake_timeout(&mut self, timeout: Duration) {
        self.handshake_timeout = timeout;
    }

    /// 注册 manifest（校验但不启动进程）。保留 id 前缀直接拒绝。
    pub fn register_manifest(&mut self, manifest: PluginManifest) -> Result<(), FabricError> {
        if self.plugins.contains_key(&manifest.id) {
            return Err(FabricError::bad_manifest("插件 id 重复"));
        }
        for c in &manifest.contributes {
            if let Some(target) = c.replace_key() {
                if is_reserved_slot(&target) || is_reserved_slot(&c.name) {
                    return Err(FabricError::reserved(format!(
                        "替换目标为保留插槽：{target}"
                    )));
                }
            }
        }
        let id = manifest.id.clone();
        let permissions = manifest.permissions.clone();
        self.granted.insert(id.clone(), permissions);
        self.plugins.insert(
            id,
            PluginState {
                manifest,
                enabled: false,
                faulted: false,
                process: None,
            },
        );
        Ok(())
    }

    pub fn register_manifest_json(&mut self, json: &str) -> Result<(), FabricError> {
        let manifest = PluginManifest::from_json_str(json)?;
        self.register_manifest(manifest)
    }

    /// 启动插件、握手 5s、注册全部 contributes（逆序可撤销）。
    pub fn enable(&mut self, plugin_id: &str) -> Result<(), FabricError> {
        if is_reserved_id(plugin_id) {
            return Err(FabricError::reserved("禁止启用官方保留插件"));
        }
        let manifest = self
            .plugins
            .get(plugin_id)
            .ok_or_else(|| FabricError::bad_manifest("插件未注册"))?
            .manifest
            .clone();
        if self.plugins.get(plugin_id).is_some_and(|s| s.enabled) {
            return Ok(());
        }
        let granted = self.granted.get(plugin_id).cloned().unwrap_or_default();
        let handler = build_host_handler(plugin_id, granted.clone(), &self.audit);
        let process = match PluginProcess::spawn(&manifest, handler) {
            Ok(p) => Arc::new(p),
            Err(e) => {
                self.mark_faulted(plugin_id);
                return Err(e);
            }
        };

        let init_params = JsonValue::obj(vec![
            (
                "hostInfo",
                JsonValue::obj(vec![
                    ("name", JsonValue::string("moxsh")),
                    ("version", JsonValue::string("1.2.0")),
                ]),
            ),
            (
                "capabilities",
                JsonValue::Arr(vec![JsonValue::string("fabric.v1")]),
            ),
            (
                "grantedPermissions",
                JsonValue::Arr(
                    granted
                        .iter()
                        .map(|p| JsonValue::string(p.clone()))
                        .collect(),
                ),
            ),
        ]);

        let resp = match process.call("initialize", Some(init_params), self.handshake_timeout) {
            Ok(r) => r,
            Err(e) => {
                process.shutdown();
                self.mark_faulted(plugin_id);
                return Err(e);
            }
        };
        if let Some(err) = resp.error {
            process.shutdown();
            self.mark_faulted(plugin_id);
            return Err(FabricError::new(&err.code, err.message));
        }
        let init_result = match resp.result {
            Some(r) => r,
            None => {
                process.shutdown();
                self.mark_faulted(plugin_id);
                return Err(FabricError::faulted("initialize 响应缺少 result"));
            }
        };

        // 贡献来源：插件在 initialize 响应中动态声明优先；否则回退 manifest.contributes。
        let contributes = match init_result.get("contributes").and_then(|v| v.as_array()) {
            Some(arr) if !arr.is_empty() => arr
                .iter()
                .filter_map(Contribution::from_json)
                .collect::<Vec<_>>(),
            _ => manifest.contributes.clone(),
        };

        // 先全量预校验 replace 目标，杜绝「部分注册后再发现保留插槽」。
        for c in &contributes {
            if let Some(target) = c.replace_key() {
                if is_reserved_slot(&target) || is_reserved_slot(&c.name) {
                    process.shutdown();
                    return Err(FabricError::reserved(format!(
                        "替换目标为保留插槽：{target}"
                    )));
                }
            }
        }

        for c in contributes {
            // 写入目标 key：显式 replace 落到被替换的插槽上（如 renderer:gpu），
            // 让官方默认实现真正被覆盖；撤销时 previous 就是官方 entry，逆序恢复。
            let key = c.target_key();
            let previous = self.slots.register(
                key.clone(),
                SlotEntry {
                    contribution: c,
                    owner: plugin_id.to_string(),
                },
            );
            match previous {
                Some(prev) => self.undo.push_replaced(plugin_id, &key, prev),
                None => self.undo.push_added(plugin_id, &key),
            }
        }

        if let Err(e) = process.notify("enabled", None) {
            process.shutdown();
            self.mark_faulted(plugin_id);
            return Err(e);
        }

        let state = self.plugins.get_mut(plugin_id).unwrap();
        state.enabled = true;
        state.faulted = false;
        state.process = Some(process);
        Ok(())
    }

    /// 禁用插件：逆序撤销其全部贡献、恢复前任、发 disabled 并回收进程。
    pub fn disable(&mut self, plugin_id: &str) -> Result<Vec<String>, FabricError> {
        if is_reserved_id(plugin_id) {
            return Err(FabricError::reserved("禁止禁用官方保留插槽"));
        }
        let process = {
            let state = self
                .plugins
                .get_mut(plugin_id)
                .ok_or_else(|| FabricError::bad_manifest("插件未注册"))?;
            if !state.enabled {
                return Ok(Vec::new());
            }
            let process = state.process.take();
            state.enabled = false;
            process
        };
        if let Some(proc) = process {
            let _ = proc.notify("disabled", None);
            proc.shutdown();
        }
        Ok(self.undo.undo(plugin_id, &mut self.slots))
    }

    /// 崩溃清理：进程FAULTED时由 invoke 触发，逆序撤销、恢复前任，不依赖插件自清理。
    fn crash_clean(&mut self, plugin_id: &str) {
        let process = self
            .plugins
            .get_mut(plugin_id)
            .and_then(|state| state.process.take());
        if let Some(proc) = process {
            proc.shutdown();
        }
        self.undo.undo(plugin_id, &mut self.slots);
        if let Some(state) = self.plugins.get_mut(plugin_id) {
            state.enabled = false;
            state.faulted = true;
        }
    }

    /// 宿主调用插件方法；插件崩溃（FAULTED）时自动触发逆序撤销。
    pub fn invoke(
        &mut self,
        plugin_id: &str,
        method: &str,
        params: Option<JsonValue>,
    ) -> Result<JsonValue, FabricError> {
        if is_reserved_id(plugin_id) {
            return Err(FabricError::reserved("保留插槽不可调用"));
        }
        let process = match self.plugins.get(plugin_id) {
            Some(state) if state.enabled => match &state.process {
                Some(p) => Arc::clone(p),
                None => return Err(FabricError::faulted("插件未启用")),
            },
            _ => return Err(FabricError::faulted("插件未启用")),
        };
        if process.is_faulted() {
            self.crash_clean(plugin_id);
            return Err(FabricError::faulted("插件已 FAULTED，贡献已撤销"));
        }
        let resp = match process.call(method, params, CALL_TIMEOUT) {
            Ok(r) => r,
            Err(e) => {
                if e.code == ERR_FAULTED {
                    self.crash_clean(plugin_id);
                }
                return Err(e);
            }
        };
        if let Some(err) = resp.error {
            return Err(FabricError::new(&err.code, err.message));
        }
        resp.result
            .ok_or_else(|| FabricError::faulted("响应缺少 result"))
    }

    pub fn ping(&mut self, plugin_id: &str) -> Result<JsonValue, FabricError> {
        self.invoke(plugin_id, "ping", None)
    }

    pub fn is_enabled(&self, plugin_id: &str) -> bool {
        self.plugins
            .get(plugin_id)
            .is_some_and(|state| state.enabled)
    }

    /// 插件是否处于 FAULTED（握手超时、非法协议、崩溃后为 true）。
    pub fn is_faulted(&self, plugin_id: &str) -> bool {
        self.plugins
            .get(plugin_id)
            .is_some_and(|state| state.faulted)
    }

    fn mark_faulted(&mut self, plugin_id: &str) {
        if let Some(state) = self.plugins.get_mut(plugin_id) {
            state.faulted = true;
        }
    }

    /// 解析插槽当前生效的实现（Consumer 角色）：上层（命令面板/主题/渲染器/
    /// 会话与推理后端）据此决定调用哪个 provider，只认稳定的插槽 key。
    pub fn resolve_slot(&self, slot_key: &str) -> Option<SlotEntry> {
        self.slots.get(slot_key).cloned()
    }

    /// 当前谁在提供服务：官方默认 bundle，还是某个第三方插件 id。
    /// `None` 表示插槽尚无任何实现。
    pub fn slot_owner(&self, slot_key: &str) -> Option<String> {
        self.slots.get(slot_key).map(|e| e.owner.clone())
    }

    /// 按插槽调用当前生效 provider——「一切听插件」的核心入口。
    ///
    /// - 官方默认 bundle 占据时：回 `{official:true,...}`，由宿主走内置实现；
    /// - 已被第三方替换：转发到该插件进程执行 method；
    /// - 无实现：`ERR_NOT_FOUND`。
    ///
    /// 这正是 dsh 的 Service Definition / Provider / Consumer 三角色：
    /// 上层只依赖插槽 key（稳定接口），不关心背后是官方还是哪个插件。
    pub fn invoke_slot(
        &mut self,
        slot_key: &str,
        method: &str,
        params: Option<JsonValue>,
    ) -> Result<JsonValue, FabricError> {
        let entry = self
            .resolve_slot(slot_key)
            .ok_or_else(|| FabricError::new("ERR_NOT_FOUND", format!("插槽不存在：{slot_key}")))?;
        if entry.owner == OFFICIAL_BUNDLE_OWNER {
            return Ok(JsonValue::obj(vec![
                ("official", JsonValue::Bool(true)),
                ("type", JsonValue::string(entry.contribution.ctype.clone())),
                ("name", JsonValue::string(entry.contribution.name.clone())),
                ("slot", JsonValue::string(slot_key.to_string())),
            ]));
        }
        self.invoke(&entry.owner, method, params)
    }

    pub fn list_slots(&self) -> JsonValue {
        self.slots.to_json()
    }

    /// 查询单个插槽快照（供宿主 UI 与测试核对前任恢复内容）。
    pub fn slot(&self, key: &str) -> Option<SlotEntry> {
        self.slots.get(key).cloned()
    }

    pub fn audit_log(&self) -> Vec<AuditEntry> {
        self.audit.lock().map(|log| log.clone()).unwrap_or_default()
    }

    pub fn clear_audit(&self) {
        if let Ok(mut log) = self.audit.lock() {
            log.clear();
        }
    }

    pub fn undo_depth(&self) -> usize {
        self.undo.len()
    }
}

impl Drop for FabricRuntime {
    fn drop(&mut self) {
        // 运行时销毁时回收所有仍在运行的插件进程（不执行插件自清理）。
        for (id, state) in self.plugins.iter_mut() {
            if let Some(proc) = state.process.take() {
                let _ = proc.notify("disabled", None);
                proc.shutdown();
            }
            state.enabled = false;
            let _ = id;
        }
    }
}

// ══════════════════════════════ 单元测试 ══════════════════════════════

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn package_root_resolves_relative_entry() {
        let m = PluginManifest::from_json_str(
            r#"{"id":"x","name":"X","version":"1.0.0","runtime":"python3",
                "entry":"main.py","packageRoot":"/data/data/com.moxsh/files/x"}"#,
        )
        .unwrap();
        assert_eq!(
            m.resolve_entry("main.py"),
            PathBuf::from("/data/data/com.moxsh/files/x/main.py")
        );
        // 绝对路径不受 packageRoot 影响。
        assert_eq!(m.resolve_entry("/bin/sh"), PathBuf::from("/bin/sh"));
        // 未注入 packageRoot 时退回旧行为。
        let m2 = PluginManifest::from_json_str(
            r#"{"id":"y","name":"Y","version":"1.0.0","entry":"main.py"}"#,
        )
        .unwrap();
        assert_eq!(m2.resolve_entry("main.py"), PathBuf::from("main.py"));
    }

    #[test]
    fn json_parse_and_display_roundtrip() {
        let src =
            r#"{"jsonrpc":"2.0","id":7,"method":"m","params":{"a":[1,true,null,"x\ny"],"b":-2.5}}"#;
        let v = JsonValue::parse(src).unwrap();
        assert_eq!(v.get("id").and_then(|x| x.as_u64()), Some(7));
        assert_eq!(v.get("method").and_then(|x| x.as_str()), Some("m"));
        let params = v.get("params").unwrap();
        assert_eq!(
            params
                .get("a")
                .and_then(|x| x.as_array())
                .map(<[JsonValue]>::len),
            Some(4)
        );
        assert_eq!(
            params.get("a").unwrap().as_array().unwrap()[3]
                .as_str()
                .unwrap(),
            "x\ny"
        );
        assert_eq!(params.get("b").and_then(|x| x.as_f64()), Some(-2.5));
        let rendered = v.to_string();
        assert_eq!(JsonValue::parse(&rendered).unwrap(), v);
    }

    #[test]
    fn json_unicode_surrogate_and_escape() {
        let v = JsonValue::parse(r#""\uD83D\uDE00 \u00e9 \t""#).unwrap();
        assert_eq!(v.as_str(), Some("😀 é \t"));
        assert_eq!(JsonValue::parse(&v.to_string()).unwrap(), v);
    }

    #[test]
    fn json_invalid_inputs_never_panic() {
        for bad in [
            "",
            "{",
            "[1,]",
            r#"{"a":1,}"#,
            r#""unterminated"#,
            r#""\q""#,
            "01",
            "NaN",
            r#"{"a" 1}"#,
            "[1,2",
            "nul",
            r#""\uZZZZ""#,
        ] {
            assert!(
                JsonValue::parse(bad).is_err(),
                "非法 JSON 应返回 Err：{bad}"
            );
        }
    }

    #[test]
    fn rpc_request_response_roundtrip() {
        let req = RpcRequest::new(
            Some(1),
            "initialize",
            Some(JsonValue::obj(vec![("k", JsonValue::string("v"))])),
        );
        let line = req.to_line();
        assert!(line.ends_with('\n'));
        let parsed = RpcRequest::from_json(&JsonValue::parse(line.trim()).unwrap()).unwrap();
        assert_eq!(parsed, req);

        let ok = RpcResponse::ok(1, JsonValue::string("pong"));
        let parsed =
            RpcResponse::from_json(&JsonValue::parse(ok.to_line().trim()).unwrap()).unwrap();
        assert_eq!(parsed, ok);

        let err = RpcResponse::err(Some(2), ERR_PERMISSION, "denied");
        let parsed =
            RpcResponse::from_json(&JsonValue::parse(err.to_line().trim()).unwrap()).unwrap();
        assert_eq!(parsed.error.unwrap().code, ERR_PERMISSION);
        assert!(RpcResponse::from_json(&req.to_json()).is_none());
        assert!(RpcRequest::from_json(&ok.to_json()).is_none());
    }

    #[test]
    fn rpc_error_codes_match_protocol() {
        assert_eq!(ERR_RESERVED_SLOT, "ERR_RESERVED_SLOT");
        assert_eq!(ERR_PERMISSION, "ERR_PERMISSION");
        assert_eq!(ERR_TIMEOUT, "ERR_TIMEOUT");
        assert_eq!(ERR_FAULTED, "ERR_FAULTED");
        assert_eq!(ERR_BAD_MANIFEST, "ERR_BAD_MANIFEST");
        assert_eq!(
            error_code(&FabricError::reserved("x")),
            FABRIC_ERR_RESERVED_SLOT
        );
        assert_eq!(
            error_code(&FabricError::permission("x")),
            FABRIC_ERR_PERMISSION
        );
        assert_eq!(error_code(&FabricError::timeout("x")), FABRIC_ERR_TIMEOUT);
        assert_eq!(error_code(&FabricError::faulted("x")), FABRIC_ERR_FAULTED);
        assert_eq!(
            error_code(&FabricError::bad_manifest("x")),
            FABRIC_ERR_BAD_MANIFEST
        );
    }

    #[test]
    fn ndjson_line_limit_and_split() {
        let good = b"{\"a\":1}\n{\"b\":2}\r\n\n";
        assert_eq!(split_ndjson(good).unwrap(), vec!["{\"a\":1}", "{\"b\":2}"]);
        let huge = format!("{}\n", "x".repeat(MAX_LINE_BYTES + 1));
        assert!(split_ndjson(huge.as_bytes()).is_err());
        assert!(split_ndjson(&[0xff, 0xfe, b'\n']).is_err());
    }

    #[test]
    fn manifest_validation_and_reserved_ids() {
        assert!(is_reserved_id("market.official"));
        // dsh 式：kernel.* 不再保留，官方功能是可替换的 bundle 插槽。
        assert!(!is_reserved_id("kernel.renderer"));
        assert!(!is_reserved_id("weather.py"));
        assert!(is_reserved_slot(OFFICIAL_MARKET_SLOT));
        assert!(is_reserved_slot("provider:market.official"));
        assert!(!is_reserved_slot("renderer:gpu"));
        assert!(!is_reserved_slot("command:clear"));

        let reserved = PluginManifest::from_json_str(
            r#"{"id":"market.official","name":"x","version":"1","type":"plugin"}"#,
        );
        assert_eq!(reserved.unwrap_err().code, ERR_RESERVED_SLOT);

        let reserved_replace = PluginManifest::from_json_str(
            r#"{"id":"p","name":"x","version":"1","type":"plugin","contributes":[{"type":"renderer","name":"gpu","replace":"market.official"}]}"#,
        );
        assert_eq!(reserved_replace.unwrap_err().code, ERR_RESERVED_SLOT);

        let bad = PluginManifest::from_json_str(r#"{"id":"p"}"#);
        assert_eq!(bad.unwrap_err().code, ERR_BAD_MANIFEST);

        let ok = PluginManifest::from_json_str(
            r#"{"schemaVersion":"2.0","id":"weather.py","name":"天气","version":"1.0.0","type":"plugin","runtime":"python3","entry":"main.py","permissions":["network"],"contributes":[{"type":"tool","name":"weather","schema":{"type":"object"}}]}"#,
        )
        .unwrap();
        assert_eq!(ok.permissions, vec!["network"]);
        assert_eq!(ok.contributes.len(), 1);
        assert_eq!(ok.contributes[0].slot_key(), "tool:weather");
    }

    #[test]
    fn slot_registry_replace_and_undo_restore_previous() {
        let mut registry = SlotRegistry::new();
        let mut undo = UndoStack::new();

        // A 注册 renderer:gpu。
        let key = "renderer:gpu".to_string();
        let prev = registry.register(
            key.clone(),
            SlotEntry {
                contribution: Contribution::from_json(
                    &JsonValue::parse(r#"{"type":"renderer","name":"gpu","title":"A"}"#).unwrap(),
                )
                .unwrap(),
                owner: "A".into(),
            },
        );
        assert!(prev.is_none());
        undo.push_added("A", &key);

        // B 替换 A，前任入栈。
        let old = registry
            .register(
                key.clone(),
                SlotEntry {
                    contribution: Contribution::from_json(
                        &JsonValue::parse(
                            r#"{"type":"renderer","name":"gpu","title":"B","replace":true}"#,
                        )
                        .unwrap(),
                    )
                    .unwrap(),
                    owner: "B".into(),
                },
            )
            .unwrap();
        assert_eq!(old.owner, "A");
        undo.push_replaced("B", &key, old);
        assert_eq!(registry.get(&key).unwrap().owner, "B");

        // 禁用 B → 逆序撤销，A 的前任实现被恢复（不依赖插件清理）。
        let affected = undo.undo("B", &mut registry);
        assert_eq!(affected, vec![key.clone()]);
        assert_eq!(registry.get(&key).unwrap().owner, "A");
        assert_eq!(
            registry.get(&key).unwrap().contribution.title.as_deref(),
            Some("A")
        );
        assert_eq!(undo.len(), 1); // A 的 Added 仍在栈上

        // 再禁用 A → 插槽被删除。
        let affected = undo.undo("A", &mut registry);
        assert_eq!(affected, vec![key]);
        assert!(registry.is_empty());
    }

    #[test]
    fn undo_stack_is_reverse_order() {
        let mut registry = SlotRegistry::new();
        let mut undo = UndoStack::new();
        for i in 0..3 {
            let key = format!("command:cmd{i}");
            registry.register(
                key.clone(),
                SlotEntry {
                    contribution: Contribution::from_json(
                        &JsonValue::parse(&format!(r#"{{"type":"command","name":"cmd{i}"}}"#))
                            .unwrap(),
                    )
                    .unwrap(),
                    owner: "P".into(),
                },
            );
            undo.push_added("P", &key);
        }
        // 先禁用应先删最后注册者（逆序）。
        let affected = undo.undo("P", &mut registry);
        assert_eq!(
            affected,
            vec!["command:cmd2", "command:cmd1", "command:cmd0"]
        );
        assert!(registry.is_empty());
    }

    #[test]
    fn permission_mapping_and_audit() {
        assert_eq!(required_permission("run_command"), Some("run_command"));
        assert_eq!(required_permission("network/request"), Some("network"));
        assert_eq!(required_permission("ping"), None);
        let audit = Arc::new(Mutex::new(Vec::new()));
        let handler = build_host_handler("p", vec!["network".to_string()], &audit);
        let denied = handler(&RpcRequest::new(Some(3), "run_command", None));
        assert_eq!(denied.error.unwrap().code, ERR_PERMISSION);
        let allowed = handler(&RpcRequest::new(Some(4), "network/request", None));
        assert!(allowed.error.is_none());
        let log = audit.lock().unwrap();
        assert_eq!(log.len(), 2);
        assert!(!log[0].granted);
        assert!(log[1].granted);
        assert_eq!(log[0].plugin, "p");
    }

    #[test]
    fn runtime_rejects_reserved_manifest_and_disable() {
        let mut rt = FabricRuntime::new();
        assert_eq!(
            rt.register_manifest_json(
                r#"{"id":"market.official","name":"x","version":"1","type":"plugin"}"#
            )
            .unwrap_err()
            .code,
            ERR_RESERVED_SLOT
        );
        assert_eq!(
            rt.disable("market.official").unwrap_err().code,
            ERR_RESERVED_SLOT
        );
        // kernel.* 已不再是保留 id：未注册的插件返回 BAD_MANIFEST，而非 RESERVED。
        assert_eq!(
            rt.enable("kernel.renderer").unwrap_err().code,
            ERR_BAD_MANIFEST
        );
        assert_eq!(
            rt.register_manifest_json(r#"{"id":"p"}"#).unwrap_err().code,
            ERR_BAD_MANIFEST
        );
    }

    #[test]
    fn official_bundle_occupies_default_slots_and_is_replaceable() {
        let mut rt = FabricRuntime::with_official_bundle();
        // 官方 bundle 已占据内置功能插槽。
        assert_eq!(
            rt.slot_owner("command:clear").as_deref(),
            Some(OFFICIAL_BUNDLE_OWNER)
        );
        assert_eq!(
            rt.slot_owner("renderer:gpu").as_deref(),
            Some(OFFICIAL_BUNDLE_OWNER)
        );
        assert!(
            rt.list_slots().as_array().map(|a| a.len()).unwrap_or(0) >= OFFICIAL_BUNDLE_SLOTS.len()
        );

        // 官方 bundle 实现通过 invoke_slot 被识别为「走内置」。
        let builtin = rt.invoke_slot("command:clear", "run", None).unwrap();
        assert_eq!(builtin.get("official"), Some(&JsonValue::Bool(true)));
    }

    #[test]
    fn third_party_replaces_official_slot_and_undo_restores() {
        let mut rt = FabricRuntime::new();
        // 第三方 manifest 用 replace 指向官方 renderer:gpu 插槽。
        rt.register_manifest_json(
            r#"{"schemaVersion":"2.0","id":"my-renderer","name":"我的渲染器","version":"1.0.0","type":"plugin","runtime":"python3","entry":"main.py","contributes":[{"type":"renderer","name":"mygpu","replace":"renderer:gpu"}]}"#,
        )
        .unwrap();
        // 用本地 shell 插件占位以触发真实 enable；这里只验证撤销栈对官方 entry 的恢复，
        // 直接测 SlotRegistry 层（进程生命周期在集成测覆盖）。
        let mut registry = SlotRegistry::new();
        let mut undo = UndoStack::new();
        // 预置官方实现
        let official = SlotEntry {
            contribution: Contribution::from_json(
                &JsonValue::parse(r#"{"type":"renderer","name":"gpu","title":"官方 GPU"}"#)
                    .unwrap(),
            )
            .unwrap(),
            owner: OFFICIAL_BUNDLE_OWNER.to_string(),
        };
        registry.register("renderer:gpu".into(), official.clone());
        let prev = registry
            .register(
                "renderer:gpu".into(),
                SlotEntry {
                    contribution: Contribution::from_json(
                        &JsonValue::parse(r#"{"type":"renderer","name":"gpu","replace":true}"#)
                            .unwrap(),
                    )
                    .unwrap(),
                    owner: "third.party".into(),
                },
            )
            .unwrap();
        assert_eq!(prev.owner, OFFICIAL_BUNDLE_OWNER);
        undo.push_replaced("third.party", "renderer:gpu", prev);
        assert_eq!(registry.get("renderer:gpu").unwrap().owner, "third.party");
        undo.undo("third.party", &mut registry);
        assert_eq!(
            registry.get("renderer:gpu").unwrap().owner,
            OFFICIAL_BUNDLE_OWNER
        );
    }
}
