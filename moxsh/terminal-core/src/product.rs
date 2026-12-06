//! 产品功能核心逻辑（P0/P1/P2）：只放可独立测试的语义，不含 UI 与外部服务。
//!
//! P0：会话状态持久化 + 增量刷新、令牌静默续期、凭据保险箱（AES-256-GCM）。
//! P1：命令面板模糊搜索与内建命令、多会话管理、配置跨端同步接口 + 本地实现。
//! P2：分栏/折叠状态、字体与配色导入导出、无障碍与中英双语。

use crate::{aesgcm, crypto, ssh};
use std::collections::HashMap;
use std::fs;
use std::io;
use std::path::{Path, PathBuf};

fn atomic_write(path: &Path, data: &[u8]) -> io::Result<()> {
    let tmp = path.with_extension("tmp");
    fs::write(&tmp, data)?;
    fs::rename(&tmp, path)
}

fn read_lines(path: &Path) -> io::Result<Vec<String>> {
    match fs::read_to_string(path) {
        Ok(t) => Ok(t.lines().map(|s| s.to_string()).collect()),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(Vec::new()),
        Err(e) => Err(e),
    }
}

fn enc(s: &str) -> String {
    ssh::escape_field(s)
}

fn dec(s: &str) -> String {
    ssh::unescape_field(s)
}

// ───────────────────────── P0：会话状态持久化 ─────────────────────────

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SessionSnapshot {
    pub id: String,
    pub name: String,
    pub command: String,
    pub cwd: String,
    pub group: String,
    /// 单调递增版本号：增量刷新只取 revision 变化的会话。
    pub revision: u64,
    pub updated_ms: u64,
    pub last_line: String,
}

impl SessionSnapshot {
    fn to_line(&self) -> String {
        [
            enc(&self.id),
            enc(&self.name),
            enc(&self.command),
            enc(&self.cwd),
            enc(&self.group),
            self.revision.to_string(),
            self.updated_ms.to_string(),
            enc(&self.last_line),
        ]
        .join("\t")
    }

    fn from_line(line: &str) -> Option<Self> {
        let p: Vec<String> = line.split('\t').map(dec).collect();
        if p.len() != 8 {
            return None;
        }
        Some(Self {
            id: p[0].clone(),
            name: p[1].clone(),
            command: p[2].clone(),
            cwd: p[3].clone(),
            group: p[4].clone(),
            revision: p[5].parse().ok()?,
            updated_ms: p[6].parse().ok()?,
            last_line: p[7].clone(),
        })
    }
}

pub struct SessionStore {
    dir: PathBuf,
}

impl SessionStore {
    pub fn new(dir: impl Into<PathBuf>) -> Self {
        Self { dir: dir.into() }
    }

    fn path(&self) -> PathBuf {
        self.dir.join("sessions.tsv")
    }

    pub fn list(&self) -> io::Result<Vec<SessionSnapshot>> {
        Ok(read_lines(&self.path())?
            .iter()
            .filter_map(|l| SessionSnapshot::from_line(l))
            .collect())
    }

    fn write_all(&self, all: &[SessionSnapshot]) -> io::Result<()> {
        fs::create_dir_all(&self.dir)?;
        let text: String = all.iter().map(|s| format!("{}\n", s.to_line())).collect();
        atomic_write(&self.path(), text.as_bytes())
    }

    /// 写入快照；revision 由调用方递增，持久化层不自行改写语义。
    pub fn upsert(&self, s: SessionSnapshot) -> io::Result<()> {
        let mut all = self.list()?;
        if let Some(slot) = all.iter_mut().find(|x| x.id == s.id) {
            *slot = s;
        } else {
            all.push(s);
        }
        self.write_all(&all)
    }

    pub fn remove(&self, id: &str) -> io::Result<bool> {
        let mut all = self.list()?;
        let n = all.len();
        all.retain(|s| s.id != id);
        if n == all.len() {
            return Ok(false);
        }
        self.write_all(&all)?;
        Ok(true)
    }

    /// 增量刷新：只返回 revision 高于本地已知版本的会话（秒级恢复的关键）。
    pub fn changed_since(&self, known: &HashMap<String, u64>) -> io::Result<Vec<SessionSnapshot>> {
        Ok(self
            .list()?
            .into_iter()
            .filter(|s| known.get(&s.id).copied().unwrap_or(0) < s.revision)
            .collect())
    }
}

// ───────────────────────── P0：令牌静默续期 ─────────────────────────

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Token {
    pub value: String,
    /// 过期时间戳（毫秒）；0 表示不过期。
    pub expires_ms: u64,
}

pub struct TokenVault {
    tokens: HashMap<String, Token>,
    /// 剩余有效期低于该阈值即提前续期（毫秒）。
    renew_window_ms: u64,
}

impl Default for TokenVault {
    fn default() -> Self {
        Self::new(60_000)
    }
}

impl TokenVault {
    pub fn new(renew_window_ms: u64) -> Self {
        Self {
            tokens: HashMap::new(),
            renew_window_ms,
        }
    }

    pub fn put(&mut self, id: &str, token: Token) {
        self.tokens.insert(id.to_string(), token);
    }

    /// 取有效令牌；临近过期时静默调用 [refresh] 换新，失败则返回 None。
    /// 调用方无需感知续期过程，也不会把过期 token 发给服务端。
    pub fn get_or_renew<F>(&mut self, id: &str, now: u64, refresh: F) -> Option<String>
    where
        F: FnOnce(&str) -> Option<Token>,
    {
        let need = match self.tokens.get(id) {
            None => true,
            Some(t) => {
                t.value.is_empty()
                    || (t.expires_ms != 0
                        && t.expires_ms.saturating_sub(now) <= self.renew_window_ms)
            }
        };
        if need {
            let fresh = refresh(id)?;
            if fresh.value.is_empty() {
                return None;
            }
            self.tokens.insert(id.to_string(), fresh);
        }
        self.tokens
            .get(id)
            .filter(|t| t.expires_ms == 0 || t.expires_ms > now)
            .map(|t| t.value.clone())
    }
}

// ───────────────────────── P0：凭据保险箱 ─────────────────────────

/// 双因素解锁材料：用户口令 + 设备指纹派生 AES-256-GCM 密钥。
/// 设备指纹由上层提供（Android Keystore 中的设备密钥标识），核心库不采集硬件信息。
pub struct Vault {
    dir: PathBuf,
}

impl Vault {
    pub fn new(dir: impl Into<PathBuf>) -> Self {
        Self { dir: dir.into() }
    }

    fn path(&self, id: &str) -> PathBuf {
        self.dir.join(format!("vault-{id}.bin"))
    }

    fn key(passphrase: &[u8], device_fp: &str, salt: &[u8]) -> [u8; 32] {
        let mut material = Vec::with_capacity(passphrase.len() + 1 + device_fp.len());
        material.extend_from_slice(passphrase);
        material.push(0);
        material.extend_from_slice(device_fp.as_bytes());
        aesgcm::derive_key(&material, salt, 100_000)
    }

    /// 加密落盘，返回可供导出/备份的完整 blob。
    pub fn seal(
        &self,
        id: &str,
        secret: &[u8],
        passphrase: &[u8],
        device_fp: &str,
    ) -> io::Result<Option<Vec<u8>>> {
        if id.is_empty() || !ssh::valid_id(id) {
            return Ok(None);
        }
        let mut salt = [0u8; 16];
        let mut nonce = [0u8; 12];
        if !crypto::random_bytes(&mut salt) || !crypto::random_bytes(&mut nonce) {
            return Ok(None);
        }
        let key = Self::key(passphrase, device_fp, &salt);
        let Some(sealed) = aesgcm::seal(&key, Some(&nonce), id.as_bytes(), secret) else {
            return Ok(None);
        };
        let mut blob = Vec::with_capacity(28 + sealed.len());
        blob.extend_from_slice(&salt);
        blob.extend_from_slice(&nonce);
        blob.extend_from_slice(&sealed);
        fs::create_dir_all(&self.dir)?;
        atomic_write(&self.path(id), &blob)?;
        Ok(Some(blob))
    }

    pub fn open(
        &self,
        id: &str,
        passphrase: &[u8],
        device_fp: &str,
    ) -> io::Result<Option<Vec<u8>>> {
        let blob = match fs::read(self.path(id)) {
            Ok(b) => b,
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
            Err(e) => return Err(e),
        };
        Self::open_blob(id, &blob, passphrase, device_fp)
    }

    fn open_blob(
        id: &str,
        blob: &[u8],
        passphrase: &[u8],
        device_fp: &str,
    ) -> io::Result<Option<Vec<u8>>> {
        if blob.len() < 28 + 16 {
            return Ok(None);
        }
        let key = Self::key(passphrase, device_fp, &blob[..16]);
        let nonce: &[u8; 12] = blob[16..28].try_into().unwrap();
        Ok(aesgcm::open(&key, nonce, id.as_bytes(), &blob[28..]))
    }

    /// 导入外部备份 blob（先在本机口令 + 设备指纹下校验，再落盘）。
    pub fn import(
        &self,
        id: &str,
        blob: &[u8],
        passphrase: &[u8],
        device_fp: &str,
    ) -> io::Result<bool> {
        if Self::open_blob(id, blob, passphrase, device_fp)?.is_none() {
            return Ok(false);
        }
        fs::create_dir_all(&self.dir)?;
        atomic_write(&self.path(id), blob)?;
        Ok(true)
    }
}

// ───────────────────────── P1：命令面板 ─────────────────────────

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PaletteAction {
    /// `!ls -la` → 直通 shell
    Shell(String),
    Clear,
    Compact,
    Search(String),
}

/// 解析面板输入：内建命令优先，`!` 直通 shell，其余作为模糊搜索词。
pub fn parse_palette_input(input: &str) -> PaletteAction {
    let s = input.trim();
    match s {
        "/clear" => PaletteAction::Clear,
        "/compact" => PaletteAction::Compact,
        _ => {
            if let Some(cmd) = s.strip_prefix('!') {
                PaletteAction::Shell(cmd.trim().to_string())
            } else {
                PaletteAction::Search(s.to_string())
            }
        }
    }
}

/// 子序列模糊评分：连续命中 / 词首 / 前缀加权；不匹配返回 None。
pub fn fuzzy_score(query: &str, candidate: &str) -> Option<i32> {
    let q: Vec<char> = query.to_lowercase().chars().collect();
    let c: Vec<char> = candidate.to_lowercase().chars().collect();
    if q.is_empty() {
        return Some(0);
    }
    let mut score = 0i32;
    let mut qi = 0usize;
    let mut prev = usize::MAX;
    for (i, ch) in c.iter().enumerate() {
        if qi < q.len() && *ch == q[qi] {
            score += 1;
            if prev.checked_add(1) == Some(i) {
                score += 3; // 连续
            }
            if i == 0 || c[i - 1] == ' ' || c[i - 1] == '/' || c[i - 1] == '.' {
                score += 4; // 词首
            }
            prev = i;
            qi += 1;
        }
    }
    if qi != q.len() {
        return None;
    }
    if c.starts_with(&q) {
        score += 8;
    }
    Some(score)
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PaletteItem {
    pub title: String,
    pub subtitle: String,
    pub kind: String,
}

pub struct CommandPalette {
    items: Vec<PaletteItem>,
}

impl CommandPalette {
    pub fn new(items: Vec<PaletteItem>) -> Self {
        Self { items }
    }

    /// 按分数降序返回命中项；相同分数保持录入顺序（稳定排序）。
    pub fn search(&self, query: &str) -> Vec<(PaletteItem, i32)> {
        let mut hits: Vec<(PaletteItem, i32)> = self
            .items
            .iter()
            .filter_map(|i| {
                let base = fuzzy_score(query, &i.title)?;
                let extra = fuzzy_score(query, &i.subtitle).unwrap_or(0);
                Some((i.clone(), base + extra))
            })
            .collect();
        hits.sort_by(|a, b| b.1.cmp(&a.1));
        hits
    }
}

// ───────────────────────── P1：多会话管理 ─────────────────────────

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ManagedSession {
    pub id: String,
    pub name: String,
    pub group: String,
    context: Vec<String>,
    history: Vec<String>,
}

pub struct SessionManager {
    sessions: HashMap<String, ManagedSession>,
    common_context: Vec<String>,
}

impl Default for SessionManager {
    fn default() -> Self {
        Self::new()
    }
}

impl SessionManager {
    pub fn new() -> Self {
        Self {
            sessions: HashMap::new(),
            common_context: Vec::new(),
        }
    }

    pub fn create(&mut self, id: &str, name: &str, group: &str) -> bool {
        if id.is_empty() || self.sessions.contains_key(id) {
            return false;
        }
        self.sessions.insert(
            id.to_string(),
            ManagedSession {
                id: id.to_string(),
                name: name.to_string(),
                group: group.to_string(),
                context: Vec::new(),
                history: Vec::new(),
            },
        );
        true
    }

    pub fn rename(&mut self, id: &str, name: &str, group: &str) -> bool {
        let Some(s) = self.sessions.get_mut(id) else {
            return false;
        };
        s.name = name.to_string();
        s.group = group.to_string();
        true
    }

    pub fn get(&self, id: &str) -> Option<&ManagedSession> {
        self.sessions.get(id)
    }

    /// 每个会话上下文独立；这里只注入公共上下文，不污染其他会话。
    pub fn inject_common(&self, id: &str, target: &mut Vec<String>) -> bool {
        let Some(s) = self.sessions.get(id) else {
            return false;
        };
        target.extend(s.context.iter().cloned());
        target.extend(self.common_context.iter().cloned());
        true
    }

    pub fn set_common_context(&mut self, lines: Vec<String>) {
        self.common_context = lines;
    }

    pub fn push_context(&mut self, id: &str, line: String) -> bool {
        let Some(s) = self.sessions.get_mut(id) else {
            return false;
        };
        s.context.push(line);
        true
    }

    pub fn record_history(&mut self, id: &str, line: String, limit: usize) -> bool {
        let Some(s) = self.sessions.get_mut(id) else {
            return false;
        };
        s.history.push(line);
        if s.history.len() > limit {
            s.history.remove(0);
        }
        true
    }

    /// 断线恢复：返回保存的历史（调用方重放到新会话）。
    pub fn restore_history(&self, id: &str) -> Vec<String> {
        self.sessions
            .get(id)
            .map(|s| s.history.clone())
            .unwrap_or_default()
    }

    pub fn ids(&self) -> Vec<String> {
        let mut v: Vec<String> = self.sessions.keys().cloned().collect();
        v.sort();
        v
    }
}

// ───────────────────────── P1：配置跨端同步 ─────────────────────────

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ConfigBundle {
    pub sessions: Vec<String>,
    pub theme: String,
    pub mirrors: Vec<String>,
    pub shortcuts: HashMap<String, String>,
}

impl ConfigBundle {
    pub fn to_bytes(&self) -> Vec<u8> {
        let mut lines = vec![
            format!("theme\t{}", enc(&self.theme)),
            format!(
                "mirrors\t{}",
                self.mirrors
                    .iter()
                    .map(|s| enc(s))
                    .collect::<Vec<_>>()
                    .join(",")
            ),
            format!(
                "sessions\t{}",
                self.sessions
                    .iter()
                    .map(|s| enc(s))
                    .collect::<Vec<_>>()
                    .join(",")
            ),
        ];
        let mut keys: Vec<_> = self.shortcuts.keys().collect();
        keys.sort();
        for k in keys {
            lines.push(format!("shortcut\t{}\t{}", enc(k), enc(&self.shortcuts[k])));
        }
        lines.join("\n").into_bytes()
    }

    pub fn from_bytes(data: &[u8]) -> Option<Self> {
        let text = std::str::from_utf8(data).ok()?;
        let mut out = Self {
            sessions: Vec::new(),
            theme: String::new(),
            mirrors: Vec::new(),
            shortcuts: HashMap::new(),
        };
        let split_list = |s: &str| -> Vec<String> {
            if s.is_empty() {
                Vec::new()
            } else {
                s.split(',').map(dec).collect()
            }
        };
        for line in text.lines() {
            let p: Vec<&str> = line.split('\t').collect();
            match (p.first().copied(), p.get(1).copied()) {
                (Some("theme"), Some(v)) => out.theme = dec(v),
                (Some("mirrors"), Some(v)) => out.mirrors = split_list(v),
                (Some("sessions"), Some(v)) => out.sessions = split_list(v),
                (Some("shortcut"), Some(k)) => {
                    out.shortcuts
                        .insert(dec(k), dec(p.get(2).copied().unwrap_or("")));
                }
                _ => {}
            }
        }
        Some(out)
    }
}

/// 同步传输抽象：接外部服务时实现此 trait，本地实现见 [LocalConfigTransport]。
pub trait ConfigTransport {
    fn save(&self, bundle: &ConfigBundle) -> io::Result<()>;
    fn load(&self) -> io::Result<Option<ConfigBundle>>;
}

pub struct LocalConfigTransport {
    dir: PathBuf,
}

impl LocalConfigTransport {
    pub fn new(dir: impl Into<PathBuf>) -> Self {
        Self { dir: dir.into() }
    }

    fn path(&self) -> PathBuf {
        self.dir.join("config-bundle.txt")
    }
}

impl ConfigTransport for LocalConfigTransport {
    fn save(&self, bundle: &ConfigBundle) -> io::Result<()> {
        fs::create_dir_all(&self.dir)?;
        atomic_write(&self.path(), &bundle.to_bytes())
    }

    fn load(&self) -> io::Result<Option<ConfigBundle>> {
        match fs::read(self.path()) {
            Ok(b) => Ok(ConfigBundle::from_bytes(&b)),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
            Err(e) => Err(e),
        }
    }
}

// ───────────────────────── P2：布局 / 外观 / 无障碍 ─────────────────────────

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Pane {
    pub id: String,
    pub session_id: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SplitLayout {
    pub panes: Vec<Pane>,
    pub sidebar_open: bool,
    /// 折叠前保存的面板宽度，展开时原样恢复（状态连续）。
    saved_sidebar_width: u32,
}

impl Default for SplitLayout {
    fn default() -> Self {
        Self::new()
    }
}

impl SplitLayout {
    pub fn new() -> Self {
        Self {
            panes: Vec::new(),
            sidebar_open: true,
            saved_sidebar_width: 320,
        }
    }

    pub fn split(&mut self, session_id: &str) -> bool {
        if self.panes.len() >= 4 {
            return false;
        }
        let n = self.panes.len() + 1;
        self.panes.push(Pane {
            id: format!("pane-{n}"),
            session_id: session_id.to_string(),
        });
        true
    }

    pub fn fold(&mut self, width: u32) {
        self.saved_sidebar_width = width;
        self.sidebar_open = false;
    }

    pub fn unfold(&mut self) -> u32 {
        self.sidebar_open = true;
        self.saved_sidebar_width
    }
}

/// 字体文件校验：扩展名 + 文件魔数（TTF/OTF）。
pub fn is_valid_font(name: &str, data: &[u8]) -> bool {
    let ok_name = name.to_lowercase().ends_with(".ttf") || name.to_lowercase().ends_with(".otf");
    let magic: [u8; 4] = data
        .get(..4)
        .and_then(|s| s.try_into().ok())
        .unwrap_or([0; 4]);
    ok_name && (magic == [0x00, 0x01, 0x00, 0x00] || &magic == b"OTTO" || &magic == b"true")
}

/// 配色 JSON 的最小结构校验（不引第三方 JSON 库；完整解析由平台层完成）。
pub fn valid_color_json(data: &str) -> bool {
    let s = data.trim();
    s.starts_with('{') && s.ends_with('}') && s.contains(':')
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Lang {
    Zh,
    En,
}

pub struct I18n {
    lang: Lang,
    strings: HashMap<(&'static str, &'static str), String>,
}

impl Default for I18n {
    fn default() -> Self {
        let mut strings = HashMap::new();
        strings.insert(("zh", "connect"), "连接".to_string());
        strings.insert(("en", "connect"), "Connect".to_string());
        strings.insert(("zh", "cancel"), "取消".to_string());
        strings.insert(("en", "cancel"), "Cancel".to_string());
        Self {
            lang: Lang::Zh,
            strings,
        }
    }
}

impl I18n {
    pub fn set_lang(&mut self, lang: Lang) {
        self.lang = lang;
    }

    pub fn t(&self, key: &str) -> String {
        let lang = match self.lang {
            Lang::Zh => "zh",
            Lang::En => "en",
        };
        self.strings
            .get(&(lang, key))
            .cloned()
            .unwrap_or_else(|| key.to_string())
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct Accessibility {
    pub talkback: bool,
    pub reduced_motion: bool,
    pub high_contrast: bool,
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn tmp(tag: &str) -> PathBuf {
        let d =
            std::env::temp_dir().join(format!("moxsh-product-test-{}-{tag}", std::process::id()));
        let _ = fs::remove_dir_all(&d);
        d
    }

    #[test]
    fn session_store_persists_and_incremental_refresh() {
        let dir = tmp("sessions");
        let store = SessionStore::new(&dir);
        let s = SessionSnapshot {
            id: "s1".into(),
            name: "主会话".into(),
            command: "/bin/bash".into(),
            cwd: "/home".into(),
            group: "工作".into(),
            revision: 3,
            updated_ms: SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_millis() as u64,
            last_line: "$ ls\n".into(),
        };
        store.upsert(s.clone()).unwrap();
        let reopened = SessionStore::new(&dir);
        assert_eq!(reopened.list().unwrap()[0], s);
        let mut known = HashMap::new();
        known.insert("s1".to_string(), 2u64);
        assert_eq!(reopened.changed_since(&known).unwrap().len(), 1);
        known.insert("s1".to_string(), 3u64);
        assert!(reopened.changed_since(&known).unwrap().is_empty());
        assert!(reopened.remove("s1").unwrap());
        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn token_renews_silently_before_expiry() {
        let mut v = TokenVault::new(60_000);
        let mut calls = 0;
        let refresh = |_id: &str| {
            calls += 1;
            Some(Token {
                value: "fresh".into(),
                expires_ms: 200_000,
            })
        };
        v.put(
            "a",
            Token {
                value: "old".into(),
                expires_ms: 150_000,
            },
        );
        assert_eq!(v.get_or_renew("a", 100_000, refresh).unwrap(), "fresh");
        // 未临近过期不重复续期（用闭包计数不可变，改查值即可）
        assert_eq!(v.get_or_renew("a", 101_000, |_| None).unwrap(), "fresh");
        let mut v2 = TokenVault::new(60_000);
        v2.put(
            "b",
            Token {
                value: "expired".into(),
                expires_ms: 90_000,
            },
        );
        assert!(v2.get_or_renew("b", 100_000, |_| None).is_none());
    }

    #[test]
    fn vault_seal_open_import_export() {
        let dir = tmp("vault");
        let v = Vault::new(&dir);
        let blob = v
            .seal("k1", b"secret", b"pass", "device-A")
            .unwrap()
            .unwrap();
        assert_eq!(
            v.open("k1", b"pass", "device-A").unwrap().unwrap(),
            b"secret"
        );
        assert!(v.open("k1", b"wrong", "device-A").unwrap().is_none());
        assert!(
            v.open("k1", b"pass", "device-B").unwrap().is_none(),
            "设备指纹不符必须拒绝"
        );
        let v2 = Vault::new(tmp("vault2"));
        assert!(v2.import("k1", &blob, b"pass", "device-A").unwrap());
        assert_eq!(
            v2.open("k1", b"pass", "device-A").unwrap().unwrap(),
            b"secret"
        );
        let _ = fs::remove_dir_all(dir);
        let _ = fs::remove_dir_all(tmp("vault2"));
    }

    #[test]
    fn palette_parsing_and_fuzzy_search() {
        assert_eq!(
            parse_palette_input("!ls -la"),
            PaletteAction::Shell("ls -la".into())
        );
        assert_eq!(parse_palette_input("/clear"), PaletteAction::Clear);
        assert_eq!(parse_palette_input("/compact"), PaletteAction::Compact);
        assert_eq!(
            parse_palette_input("git st"),
            PaletteAction::Search("git st".into())
        );
        assert!(fuzzy_score("gs", "git status").is_some());
        assert!(fuzzy_score("zz", "git status").is_none());
        let p = CommandPalette::new(vec![
            PaletteItem {
                title: "git status".into(),
                subtitle: "查看状态".into(),
                kind: "cmd".into(),
            },
            PaletteItem {
                title: "godot".into(),
                subtitle: "引擎".into(),
                kind: "cmd".into(),
            },
        ]);
        assert_eq!(p.search("gs")[0].0.title, "git status");
    }

    #[test]
    fn session_manager_isolation_and_common_context() {
        let mut m = SessionManager::new();
        assert!(m.create("a", "A", "work"));
        assert!(m.create("b", "B", "work"));
        assert!(!m.create("a", "dup", "x"));
        m.push_context("a", "only-a".into());
        m.set_common_context(vec!["shared".into()]);
        m.record_history("a", "ls".into(), 2);
        let mut ctx = Vec::new();
        assert!(m.inject_common("a", &mut ctx));
        assert_eq!(ctx, vec!["only-a", "shared"]);
        let mut other = Vec::new();
        m.inject_common("b", &mut other);
        assert_eq!(other, vec!["shared"]);
        assert_eq!(m.restore_history("a"), vec!["ls"]);
        assert!(m.rename("b", "B2", "home"));
        assert_eq!(m.get("b").unwrap().name, "B2");
    }

    #[test]
    fn config_bundle_roundtrip_and_local_transport() {
        let dir = tmp("config");
        let mut shortcuts = HashMap::new();
        shortcuts.insert("ctrl+r".into(), "history".into());
        let b = ConfigBundle {
            sessions: vec!["s1".into()],
            theme: "aurora".into(),
            mirrors: vec!["cn".into(), "global".into()],
            shortcuts,
        };
        let bytes = b.to_bytes();
        assert_eq!(ConfigBundle::from_bytes(&bytes), Some(b.clone()));
        let t = LocalConfigTransport::new(&dir);
        t.save(&b).unwrap();
        assert_eq!(LocalConfigTransport::new(&dir).load().unwrap(), Some(b));
        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn layout_fold_keeps_state() {
        let mut l = SplitLayout::new();
        assert!(l.split("s1"));
        assert!(l.split("s2"));
        l.fold(480);
        assert!(!l.sidebar_open);
        assert_eq!(l.unfold(), 480);
        assert_eq!(l.panes.len(), 2);
    }

    #[test]
    fn font_color_i18n_and_a11y() {
        assert!(is_valid_font("a.ttf", b"\x00\x01\x00\x00rest"));
        assert!(is_valid_font("a.otf", b"OTTOrest"));
        assert!(!is_valid_font("a.ttf", b"nope"));
        assert!(valid_color_json("{\"fg\":\"#fff\"}"));
        assert!(!valid_color_json("not json"));
        let mut i = I18n::default();
        assert_eq!(i.t("connect"), "连接");
        i.set_lang(Lang::En);
        assert_eq!(i.t("connect"), "Connect");
        let a = Accessibility {
            talkback: true,
            reduced_motion: true,
            high_contrast: true,
        };
        assert!(a.talkback && a.reduced_motion && a.high_contrast);
    }
}
