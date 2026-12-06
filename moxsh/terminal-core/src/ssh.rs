//! SSH 远程主机核心逻辑（不依赖 Termux 内核，不实现 SSH 传输协议本身）。
//!
//! 覆盖四块可独立测试的核心：主机记录 CRUD + 本地持久化、端口转发规则管理、
//! 主机密钥指纹校验（首次信任 + 变更告警）、Ed25519 密钥生成/导入/导出与
//! 私钥 AES-256-GCM 加密落盘。传输层由上层选择实现，本模块只产出规则与校验结果。

use crate::{aesgcm, crypto, ed25519};
use std::fs;
use std::io;
use std::path::{Path, PathBuf};

const B64: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

fn b64_encode(data: &[u8]) -> String {
    let mut out = String::with_capacity(data.len().div_ceil(3) * 4);
    for chunk in data.chunks(3) {
        let n = ((chunk[0] as u32) << 16)
            | ((chunk.get(1).copied().unwrap_or(0) as u32) << 8)
            | chunk.get(2).copied().unwrap_or(0) as u32;
        out.push(B64[((n >> 18) & 63) as usize] as char);
        out.push(B64[((n >> 12) & 63) as usize] as char);
        out.push(if chunk.len() > 1 {
            B64[((n >> 6) & 63) as usize] as char
        } else {
            '='
        });
        out.push(if chunk.len() > 2 {
            B64[(n & 63) as usize] as char
        } else {
            '='
        });
    }
    out
}

fn b64_decode(s: &str) -> Option<Vec<u8>> {
    let bytes: Vec<u8> = s.bytes().filter(|b| *b != b'=' && *b != b'\n').collect();
    if bytes.len() % 4 == 1 {
        return None;
    }
    let mut out = Vec::with_capacity(bytes.len() * 3 / 4);
    for chunk in bytes.chunks(4) {
        let mut n = 0u32;
        for (i, &b) in chunk.iter().enumerate() {
            let v = B64.iter().position(|&x| x == b)? as u32;
            n |= v << (18 - 6 * i);
        }
        out.push((n >> 16) as u8);
        if chunk.len() > 2 {
            out.push((n >> 8) as u8);
        }
        if chunk.len() > 3 {
            out.push(n as u8);
        }
    }
    Some(out)
}

/// TSV 字段编码：把制表符、换行、反斜杠和 % 转义，避免用户输入的 hostname
/// 或 alias 破坏行格式。
pub(crate) fn escape_field(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-' | b'@' | b':') {
            out.push(b as char);
        } else {
            // 非 ASCII 字节同样按 %xx 编码，保证任意 UTF-8 字段往返无损。
            out.push_str(&format!("%{b:02x}"));
        }
    }
    out
}

pub(crate) fn unescape_field(s: &str) -> String {
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' && i + 2 < b.len() {
            let hex = std::str::from_utf8(&b[i + 1..i + 3]).unwrap_or("");
            if let Ok(v) = u8::from_str_radix(hex, 16) {
                out.push(v);
                i += 3;
                continue;
            }
        }
        out.push(b[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn atomic_write(path: &Path, data: &[u8]) -> io::Result<()> {
    let tmp = path.with_extension("tmp");
    fs::write(&tmp, data)?;
    fs::rename(&tmp, path)
}

fn parse_tsv(s: &str, fields: usize) -> Vec<Vec<String>> {
    s.lines()
        .filter(|l| !l.trim().is_empty())
        .filter_map(|l| {
            let parts: Vec<String> = l.split('\t').map(unescape_field).collect();
            if parts.len() == fields {
                Some(parts)
            } else {
                None
            }
        })
        .collect()
}

// ───────────────────────── 主机记录 ─────────────────────────

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Host {
    pub id: String,
    pub alias: String,
    pub hostname: String,
    pub port: u16,
    pub username: String,
    /// 关联的本模块密钥 id（空串表示使用默认/代理）
    pub key_id: String,
}

impl Host {
    fn to_line(&self) -> String {
        [
            escape_field(&self.id),
            escape_field(&self.alias),
            escape_field(&self.hostname),
            self.port.to_string(),
            escape_field(&self.username),
            escape_field(&self.key_id),
        ]
        .join("\t")
    }

    fn from_parts(p: &[String]) -> Option<Self> {
        Some(Self {
            id: p[0].clone(),
            alias: p[1].clone(),
            hostname: p[2].clone(),
            port: p[3].parse().ok()?,
            username: p[4].clone(),
            key_id: p[5].clone(),
        })
    }

    pub fn valid(&self) -> bool {
        !self.id.is_empty()
            && !self.hostname.is_empty()
            && self.id.len() <= 64
            && self.hostname.len() <= 253
            && self.port > 0
            && self.alias.len() <= 64
    }
}

/// 主机记录本地持久化（应用私有目录下的 `hosts.tsv`，原子写入）。
pub struct HostStore {
    dir: PathBuf,
}

impl HostStore {
    pub fn new(dir: impl Into<PathBuf>) -> Self {
        Self { dir: dir.into() }
    }

    fn path(&self) -> PathBuf {
        self.dir.join("hosts.tsv")
    }

    pub fn list(&self) -> io::Result<Vec<Host>> {
        let text = match fs::read_to_string(self.path()) {
            Ok(t) => t,
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(Vec::new()),
            Err(e) => return Err(e),
        };
        Ok(parse_tsv(&text, 6)
            .iter()
            .filter_map(|p| Host::from_parts(p))
            .filter(|h| h.valid())
            .collect())
    }

    fn write_all(&self, hosts: &[Host]) -> io::Result<()> {
        fs::create_dir_all(&self.dir)?;
        let mut text = String::new();
        for h in hosts {
            text.push_str(&h.to_line());
            text.push('\n');
        }
        atomic_write(&self.path(), text.as_bytes())
    }

    pub fn add(&self, host: Host) -> io::Result<bool> {
        if !host.valid() {
            return Ok(false);
        }
        let mut all = self.list()?;
        if all.iter().any(|h| h.id == host.id) {
            return Ok(false);
        }
        all.push(host);
        self.write_all(&all)?;
        Ok(true)
    }

    pub fn update(&self, host: Host) -> io::Result<bool> {
        if !host.valid() {
            return Ok(false);
        }
        let mut all = self.list()?;
        let Some(slot) = all.iter_mut().find(|h| h.id == host.id) else {
            return Ok(false);
        };
        *slot = host;
        self.write_all(&all)?;
        Ok(true)
    }

    pub fn remove(&self, id: &str) -> io::Result<bool> {
        let mut all = self.list()?;
        let before = all.len();
        all.retain(|h| h.id != id);
        if all.len() == before {
            return Ok(false);
        }
        self.write_all(&all)?;
        Ok(true)
    }

    pub fn get(&self, id: &str) -> io::Result<Option<Host>> {
        Ok(self.list()?.into_iter().find(|h| h.id == id))
    }

    pub fn find(&self, query: &str) -> io::Result<Vec<Host>> {
        let q = query.to_lowercase();
        Ok(self
            .list()?
            .into_iter()
            .filter(|h| {
                h.alias.to_lowercase().contains(&q)
                    || h.hostname.to_lowercase().contains(&q)
                    || h.username.to_lowercase().contains(&q)
            })
            .collect())
    }
}

// ───────────────────────── 端口转发 ─────────────────────────

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ForwardKind {
    /// 本地端口 → 远端目标
    Local,
    /// 远端端口 → 本地目标
    Remote,
    /// 动态 SOCKS 代理（无显式目标）
    Dynamic,
}

impl ForwardKind {
    fn as_str(self) -> &'static str {
        match self {
            Self::Local => "local",
            Self::Remote => "remote",
            Self::Dynamic => "dynamic",
        }
    }

    fn parse(s: &str) -> Option<Self> {
        match s {
            "local" => Some(Self::Local),
            "remote" => Some(Self::Remote),
            "dynamic" => Some(Self::Dynamic),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ForwardRule {
    pub id: String,
    pub kind: ForwardKind,
    pub listen_host: String,
    pub listen_port: u16,
    pub target_host: String,
    pub target_port: u16,
}

impl ForwardRule {
    pub fn valid(&self) -> bool {
        if self.id.is_empty() || self.listen_host.is_empty() || self.listen_port == 0 {
            return false;
        }
        match self.kind {
            ForwardKind::Local | ForwardKind::Remote => {
                !self.target_host.is_empty() && self.target_port > 0
            }
            ForwardKind::Dynamic => self.target_host.is_empty() && self.target_port == 0,
        }
    }

    fn to_line(&self) -> String {
        [
            escape_field(&self.id),
            self.kind.as_str().to_string(),
            escape_field(&self.listen_host),
            self.listen_port.to_string(),
            escape_field(&self.target_host),
            self.target_port.to_string(),
        ]
        .join("\t")
    }

    fn from_parts(p: &[String]) -> Option<Self> {
        Some(Self {
            id: p[0].clone(),
            kind: ForwardKind::parse(&p[1])?,
            listen_host: p[2].clone(),
            listen_port: p[3].parse().ok()?,
            target_host: p[4].clone(),
            target_port: p[5].parse().ok()?,
        })
    }
}

/// 转发规则持久化（规则是配置，隧道的实际建立交给上层传输实现）。
pub struct ForwardStore {
    dir: PathBuf,
}

impl ForwardStore {
    pub fn new(dir: impl Into<PathBuf>) -> Self {
        Self { dir: dir.into() }
    }

    fn path(&self) -> PathBuf {
        self.dir.join("forwards.tsv")
    }

    pub fn list(&self) -> io::Result<Vec<ForwardRule>> {
        let text = match fs::read_to_string(self.path()) {
            Ok(t) => t,
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(Vec::new()),
            Err(e) => return Err(e),
        };
        Ok(parse_tsv(&text, 6)
            .iter()
            .filter_map(|p| ForwardRule::from_parts(p))
            .filter(|r| r.valid())
            .collect())
    }

    fn write_all(&self, rules: &[ForwardRule]) -> io::Result<()> {
        fs::create_dir_all(&self.dir)?;
        let mut text = String::new();
        for r in rules {
            text.push_str(&r.to_line());
            text.push('\n');
        }
        atomic_write(&self.path(), text.as_bytes())
    }

    pub fn add(&self, rule: ForwardRule) -> io::Result<bool> {
        if !rule.valid() {
            return Ok(false);
        }
        let mut all = self.list()?;
        if all.iter().any(|r| r.id == rule.id) {
            return Ok(false);
        }
        all.push(rule);
        self.write_all(&all)?;
        Ok(true)
    }

    pub fn remove(&self, id: &str) -> io::Result<bool> {
        let mut all = self.list()?;
        let before = all.len();
        all.retain(|r| r.id != id);
        if all.len() == before {
            return Ok(false);
        }
        self.write_all(&all)?;
        Ok(true)
    }
}

// ───────────────────────── 主机密钥指纹 ─────────────────────────

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct KnownHost {
    pub pattern: String,
    pub key_type: String,
    /// OpenSSH 公钥 blob 的 base64 原文
    pub blob: String,
    pub fingerprint: String,
}

/// 计算 OpenSSH 公钥 blob 的 SHA-256 指纹（`SHA256:xx:xx:...`）。
pub fn fingerprint(blob_base64: &str) -> Option<String> {
    let raw = b64_decode(blob_base64)?;
    if raw.is_empty() {
        return None;
    }
    let digest = crypto::sha256(&raw);
    let mut s = String::from("SHA256:");
    for (i, b) in digest.iter().enumerate() {
        if i > 0 {
            s.push(':');
        }
        s.push_str(&format!("{b:02x}"));
    }
    Some(s)
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum TrustDecision {
    /// 首次见到：由用户确认后信任
    New,
    /// 指纹与已信任记录一致
    Trusted,
    /// 主机密钥变更：必须告警并阻断自动连接
    Changed { expected: String, actual: String },
}

/// known_hosts 内存表 + 持久化（首次信任与变更告警的核心判定）。
pub struct KnownHosts {
    dir: PathBuf,
}

impl KnownHosts {
    pub fn new(dir: impl Into<PathBuf>) -> Self {
        Self { dir: dir.into() }
    }

    fn path(&self) -> PathBuf {
        self.dir.join("known_hosts.tsv")
    }

    pub fn list(&self) -> io::Result<Vec<KnownHost>> {
        let text = match fs::read_to_string(self.path()) {
            Ok(t) => t,
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(Vec::new()),
            Err(e) => return Err(e),
        };
        Ok(parse_tsv(&text, 4)
            .iter()
            .map(|p| KnownHost {
                pattern: p[0].clone(),
                key_type: p[1].clone(),
                blob: p[2].clone(),
                fingerprint: p[3].clone(),
            })
            .collect())
    }

    fn write_all(&self, entries: &[KnownHost]) -> io::Result<()> {
        fs::create_dir_all(&self.dir)?;
        let mut text = String::new();
        for e in entries {
            text.push_str(
                &[
                    escape_field(&e.pattern),
                    escape_field(&e.key_type),
                    escape_field(&e.blob),
                    escape_field(&e.fingerprint),
                ]
                .join("\t"),
            );
            text.push('\n');
        }
        atomic_write(&self.path(), text.as_bytes())
    }

    /// 判定是否可连接。变更时返回 Changed（含新旧指纹），调用方必须告警。
    pub fn check(
        &self,
        host: &str,
        key_type: &str,
        blob_base64: &str,
    ) -> io::Result<TrustDecision> {
        let actual = match fingerprint(blob_base64) {
            Some(f) => f,
            None => return Ok(TrustDecision::New),
        };
        for e in self.list()? {
            if pattern_matches(&e.pattern, host) && e.key_type == key_type {
                return Ok(if e.blob == blob_base64 {
                    TrustDecision::Trusted
                } else {
                    TrustDecision::Changed {
                        expected: e.fingerprint,
                        actual,
                    }
                });
            }
        }
        Ok(TrustDecision::New)
    }

    /// 用户确认首次信任 / 显式接受变更后写入。
    pub fn trust(&self, host: &str, key_type: &str, blob_base64: &str) -> io::Result<()> {
        let fp = fingerprint(blob_base64).unwrap_or_default();
        let mut all = self.list()?;
        all.retain(|e| !(e.pattern == host && e.key_type == key_type));
        all.push(KnownHost {
            pattern: host.to_string(),
            key_type: key_type.to_string(),
            blob: blob_base64.to_string(),
            fingerprint: fp,
        });
        self.write_all(&all)
    }
}

fn pattern_matches(pattern: &str, host: &str) -> bool {
    if let Some(suffix) = pattern.strip_prefix("*.") {
        host.ends_with(suffix) && host.len() > suffix.len()
    } else {
        pattern == host
    }
}

// ───────────────────────── Ed25519 密钥管理 ─────────────────────────

const KEY_MAGIC: &[u8; 9] = b"MOXSHKEY1";
const KEY_AAD: &[u8] = b"moxsh-ssh-private-key-v1";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct KeyMeta {
    pub id: String,
    pub public_key_hex: String,
    pub comment: String,
}

/// Ed25519 密钥库：私钥用口令派生的 AES-256-GCM 密文落盘，公钥/元数据明文。
pub struct KeyStore {
    dir: PathBuf,
}

impl KeyStore {
    pub fn new(dir: impl Into<PathBuf>) -> Self {
        Self { dir: dir.into() }
    }

    fn path(&self, id: &str) -> PathBuf {
        self.dir.join(format!("key-{id}.bin"))
    }

    fn meta_path(&self) -> PathBuf {
        self.dir.join("keys.tsv")
    }

    fn metas(&self) -> io::Result<Vec<KeyMeta>> {
        let text = match fs::read_to_string(self.meta_path()) {
            Ok(t) => t,
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(Vec::new()),
            Err(e) => return Err(e),
        };
        Ok(parse_tsv(&text, 3)
            .iter()
            .map(|p| KeyMeta {
                id: p[0].clone(),
                public_key_hex: p[1].clone(),
                comment: p[2].clone(),
            })
            .collect())
    }

    fn write_metas(&self, metas: &[KeyMeta]) -> io::Result<()> {
        fs::create_dir_all(&self.dir)?;
        let mut text = String::new();
        for m in metas {
            text.push_str(
                &[
                    escape_field(&m.id),
                    escape_field(&m.public_key_hex),
                    escape_field(&m.comment),
                ]
                .join("\t"),
            );
            text.push('\n');
        }
        atomic_write(&self.meta_path(), text.as_bytes())
    }

    /// 生成新密钥（32 字节随机种子即私钥本体），返回公钥 hex。
    pub fn generate(
        &self,
        id: &str,
        comment: &str,
        passphrase: &[u8],
    ) -> io::Result<Option<String>> {
        if id.is_empty() || !valid_id(id) {
            return Ok(None);
        }
        let mut seed = [0u8; 32];
        if !crypto::random_bytes(&mut seed) {
            return Ok(None);
        }
        let pk = ed25519::public_key_from_seed(&seed);
        self.put_seed(id, &seed, &pk, comment, passphrase)?;
        Ok(Some(ed25519::public_key_to_hex(&pk)))
    }

    fn put_seed(
        &self,
        id: &str,
        seed: &[u8; 32],
        pk: &[u8; 32],
        comment: &str,
        passphrase: &[u8],
    ) -> io::Result<()> {
        let mut salt = [0u8; 16];
        let mut nonce = [0u8; 12];
        if !crypto::random_bytes(&mut salt) || !crypto::random_bytes(&mut nonce) {
            return Err(io::Error::new(io::ErrorKind::Other, "随机数不可用"));
        }
        let key = aesgcm::derive_key(passphrase, &salt, 100_000);
        let sealed = aesgcm::seal(&key, Some(&nonce), KEY_AAD, seed)
            .ok_or_else(|| io::Error::new(io::ErrorKind::Other, "加密失败"))?;
        let mut blob = Vec::with_capacity(KEY_MAGIC.len() + 28 + sealed.len());
        blob.extend_from_slice(KEY_MAGIC);
        blob.extend_from_slice(&salt);
        blob.extend_from_slice(&nonce);
        blob.extend_from_slice(&sealed);
        fs::create_dir_all(&self.dir)?;
        atomic_write(&self.path(id), &blob)?;

        let mut metas = self.metas()?;
        metas.retain(|m| m.id != id);
        metas.push(KeyMeta {
            id: id.to_string(),
            public_key_hex: ed25519::public_key_to_hex(pk),
            comment: comment.to_string(),
        });
        self.write_metas(&metas)
    }

    /// 用口令解出私钥种子（签名/派生公钥时使用，用完即清零）。
    pub fn unlock(&self, id: &str, passphrase: &[u8]) -> io::Result<Option<[u8; 32]>> {
        let blob = match fs::read(self.path(id)) {
            Ok(b) => b,
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
            Err(e) => return Err(e),
        };
        if blob.len() < KEY_MAGIC.len() + 28 + 16 || &blob[..9] != KEY_MAGIC {
            return Ok(None);
        }
        let salt = &blob[9..25];
        let nonce: &[u8; 12] = blob[25..37].try_into().unwrap();
        let key = aesgcm::derive_key(passphrase, salt, 100_000);
        let Some(mut seed) = aesgcm::open(&key, nonce, KEY_AAD, &blob[37..]) else {
            return Ok(None);
        };
        if seed.len() != 32 {
            return Ok(None);
        }
        let mut out = [0u8; 32];
        out.copy_from_slice(&seed);
        seed.fill(0);
        Ok(Some(out))
    }

    /// 导入种子（hex），按同一加密格式落盘。
    pub fn import_seed_hex(
        &self,
        id: &str,
        seed_hex: &str,
        comment: &str,
        passphrase: &[u8],
    ) -> io::Result<Option<String>> {
        if !valid_id(id) || seed_hex.len() != 64 {
            return Ok(None);
        }
        let mut seed = [0u8; 32];
        for (i, chunk) in seed_hex.as_bytes().chunks(2).enumerate() {
            let h = (chunk[0] as char).to_digit(16);
            let l = (chunk[1] as char).to_digit(16);
            match (h, l) {
                (Some(h), Some(l)) => seed[i] = ((h as u8) << 4) | l as u8,
                _ => return Ok(None),
            }
        }
        let pk = ed25519::public_key_from_seed(&seed);
        self.put_seed(id, &seed, &pk, comment, passphrase)?;
        seed.fill(0);
        Ok(Some(ed25519::public_key_to_hex(&pk)))
    }

    /// 导出 OpenSSH 公钥行（`ssh-ed25519 AAAA... comment`）。
    pub fn export_openssh_public(&self, id: &str) -> io::Result<Option<String>> {
        let Some(m) = self.metas()?.into_iter().find(|m| m.id == id) else {
            return Ok(None);
        };
        let Some(pk) = ed25519::public_key_from_hex(&m.public_key_hex) else {
            return Ok(None);
        };
        let mut blob = Vec::new();
        blob.extend_from_slice(&11u32.to_be_bytes());
        blob.extend_from_slice(b"ssh-ed25519");
        blob.extend_from_slice(&32u32.to_be_bytes());
        blob.extend_from_slice(&pk);
        Ok(Some(format!(
            "ssh-ed25519 {} {}",
            b64_encode(&blob),
            m.comment
        )))
    }

    /// 导入 OpenSSH 公钥行（只登记公钥，不涉及私钥）。
    pub fn import_openssh_public(&self, id: &str, line: &str) -> io::Result<bool> {
        if !valid_id(id) {
            return Ok(false);
        }
        let mut it = line.split_whitespace();
        let Some(kind) = it.next() else {
            return Ok(false);
        };
        if kind != "ssh-ed25519" {
            return Ok(false);
        }
        let Some(blob) = it.next() else {
            return Ok(false);
        };
        let comment = it.next().unwrap_or("").to_string();
        let Some(raw) = b64_decode(blob) else {
            return Ok(false);
        };
        // blob 结构：len(11) + "ssh-ed25519" + len(32) + 32 字节公钥。
        if raw.len() != 51 || &raw[4..15] != b"ssh-ed25519" {
            return Ok(false);
        }
        if u32::from_be_bytes(raw[..4].try_into().unwrap()) != 11
            || u32::from_be_bytes(raw[15..19].try_into().unwrap()) != 32
        {
            return Ok(false);
        }
        let mut pk = [0u8; 32];
        pk.copy_from_slice(&raw[19..51]);
        let mut metas = self.metas()?;
        metas.retain(|m| m.id != id);
        metas.push(KeyMeta {
            id: id.to_string(),
            public_key_hex: ed25519::public_key_to_hex(&pk),
            comment,
        });
        self.write_metas(&metas)?;
        Ok(true)
    }

    pub fn list(&self) -> io::Result<Vec<KeyMeta>> {
        self.metas()
    }

    pub fn remove(&self, id: &str) -> io::Result<bool> {
        let mut metas = self.metas()?;
        let before = metas.len();
        metas.retain(|m| m.id != id);
        if metas.len() == before {
            return Ok(false);
        }
        self.write_metas(&metas)?;
        let _ = fs::remove_file(self.path(id));
        Ok(true)
    }
}

pub(crate) fn valid_id(id: &str) -> bool {
    !id.is_empty()
        && id.len() <= 64
        && !id.starts_with('.')
        && id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'.' || b == b'_' || b == b'-')
}

/// 便捷入口：用种子对消息签名（上层协议实现调用）。
pub fn sign(seed: &[u8; 32], message: &[u8]) -> [u8; 64] {
    ed25519::sign(seed, message).0
}

/// 便捷入口：验签（上层收到服务端 responded 公钥后调用）。
pub fn verify(public_key_hex: &str, signature: &[u8; 64], message: &[u8]) -> bool {
    let Some(pk) = ed25519::public_key_from_hex(public_key_hex) else {
        return false;
    };
    ed25519::verify(&pk, signature, message)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tmp(tag: &str) -> PathBuf {
        let d = std::env::temp_dir().join(format!("moxsh-ssh-test-{}-{tag}", std::process::id()));
        let _ = fs::remove_dir_all(&d);
        d
    }

    #[test]
    fn base64_roundtrip() {
        for data in [b"".as_slice(), b"a", b"ab", b"abc", b"hello moxsh"] {
            assert_eq!(b64_decode(&b64_encode(data)), Some(data.to_vec()));
        }
        assert_eq!(b64_encode(b"hello"), "aGVsbG8=");
        assert_eq!(b64_decode("aGVsbG8="), Some(b"hello".to_vec()));
        assert_eq!(b64_decode("a"), None);
    }

    #[test]
    fn host_store_crud_and_persistence() {
        let dir = tmp("hosts");
        let store = HostStore::new(&dir);
        assert!(store.list().unwrap().is_empty());
        let h = Host {
            id: "dev".into(),
            alias: "开发机\t主".into(),
            hostname: "example.com".into(),
            port: 2222,
            username: "root".into(),
            key_id: "k1".into(),
        };
        assert!(store.add(h.clone()).unwrap());
        assert!(!store.add(h.clone()).unwrap(), "重复 id 应拒绝");
        assert_eq!(store.get("dev").unwrap(), Some(h.clone()));
        assert_eq!(store.find("example").unwrap().len(), 1);
        let mut changed = h.clone();
        changed.port = 2299;
        assert!(store.update(changed.clone()).unwrap());
        assert_eq!(store.get("dev").unwrap().unwrap().port, 2299);
        // 新实例读同一目录，验证真实落盘而非内存残留。
        let reopened = HostStore::new(&dir);
        assert_eq!(reopened.get("dev").unwrap().unwrap().alias, "开发机\t主");
        assert!(reopened.remove("dev").unwrap());
        assert!(!reopened.remove("dev").unwrap());
        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn host_rejects_invalid() {
        let h = Host {
            id: "".into(),
            alias: "".into(),
            hostname: "h".into(),
            port: 22,
            username: "u".into(),
            key_id: "".into(),
        };
        assert!(!h.valid());
        assert!(!HostStore::new(tmp("badhost")).add(h).unwrap());
    }

    #[test]
    fn forward_rules_validate_and_persist() {
        let dir = tmp("fwd");
        let store = ForwardStore::new(&dir);
        let local = ForwardRule {
            id: "l1".into(),
            kind: ForwardKind::Local,
            listen_host: "127.0.0.1".into(),
            listen_port: 8080,
            target_host: "10.0.0.5".into(),
            target_port: 80,
        };
        let socks = ForwardRule {
            id: "d1".into(),
            kind: ForwardKind::Dynamic,
            listen_host: "127.0.0.1".into(),
            listen_port: 1080,
            target_host: "".into(),
            target_port: 0,
        };
        assert!(store.add(local).unwrap());
        assert!(store.add(socks.clone()).unwrap());
        assert_eq!(ForwardStore::new(&dir).list().unwrap().len(), 2);
        let bad = ForwardRule {
            id: "bad".into(),
            kind: ForwardKind::Dynamic,
            listen_host: "127.0.0.1".into(),
            listen_port: 1081,
            target_host: "x".into(),
            target_port: 22,
        };
        assert!(!bad.valid());
        assert!(!store.add(bad).unwrap());
        assert!(store.remove("d1").unwrap());
        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn fingerprint_is_stable_and_detects_change() {
        let blob = b64_encode(b"fake-key-blob-A");
        let fp = fingerprint(&blob).unwrap();
        assert!(fp.starts_with("SHA256:"));
        assert_eq!(fp.strip_prefix("SHA256:").unwrap().split(':').count(), 32);
        assert_eq!(fingerprint(&blob), Some(fp.clone()));
        assert_ne!(fingerprint(&b64_encode(b"fake-key-blob-B")), Some(fp));
    }

    #[test]
    fn known_hosts_first_trust_and_change_warning() {
        let dir = tmp("known");
        let kh = KnownHosts::new(&dir);
        let blob_a = b64_encode(b"host-key-A");
        let blob_b = b64_encode(b"host-key-B");
        assert_eq!(
            kh.check("example.com", "ssh-ed25519", &blob_a).unwrap(),
            TrustDecision::New
        );
        kh.trust("example.com", "ssh-ed25519", &blob_a).unwrap();
        assert_eq!(
            KnownHosts::new(&dir)
                .check("example.com", "ssh-ed25519", &blob_a)
                .unwrap(),
            TrustDecision::Trusted
        );
        let changed = kh.check("example.com", "ssh-ed25519", &blob_b).unwrap();
        match changed {
            TrustDecision::Changed { expected, actual } => {
                assert!(expected.starts_with("SHA256:"));
                assert!(actual.starts_with("SHA256:"));
                assert_ne!(expected, actual);
            }
            other => panic!("应告警密钥变更，实际 {other:?}"),
        }
        assert!(pattern_matches("*.example.com", "ssh.example.com"));
        assert!(!pattern_matches("*.example.com", "example.com"));
        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn key_generate_unlock_import_export() {
        let dir = tmp("keys");
        let ks = KeyStore::new(&dir);
        let pk_hex = ks.generate("k1", "dev@phone", b"pass").unwrap().unwrap();
        assert_eq!(pk_hex.len(), 64);
        let seed = ks.unlock("k1", b"pass").unwrap().unwrap();
        assert_eq!(
            ed25519::public_key_from_seed(&seed),
            ed25519::public_key_from_hex(&pk_hex).unwrap()
        );
        assert!(
            ks.unlock("k1", b"wrong").unwrap().is_none(),
            "错误口令必须失败"
        );
        let line = ks.export_openssh_public("k1").unwrap().unwrap();
        assert!(line.starts_with("ssh-ed25519 "));
        assert!(ks.import_openssh_public("k2", &line).unwrap());
        assert_eq!(ks.export_openssh_public("k2").unwrap().unwrap(), line);
        assert!(!ks.import_openssh_public("k3", "ssh-rsa AAAA x").unwrap());
        let (sig, _) = ed25519::sign(&seed, b"msg");
        assert!(verify(&pk_hex, &sig, b"msg"));
        assert!(!verify(&pk_hex, &sig, b"other"));
        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn private_key_at_rest_is_encrypted() {
        let dir = tmp("atrest");
        let ks = KeyStore::new(&dir);
        let seed_hex = "11".repeat(32);
        assert!(ks
            .import_seed_hex("k", &seed_hex, "", b"pass")
            .unwrap()
            .is_some());
        let raw = fs::read(ks.path("k")).unwrap();
        let seed: Vec<u8> = (0..32).map(|_| 0x11u8).collect();
        assert!(
            !raw.windows(32).any(|w| w == seed.as_slice()),
            "私钥文件不得出现明文种子"
        );
        assert!(KeyStore::new(&dir).unlock("k", b"pass").unwrap().is_some());
        let _ = fs::remove_dir_all(dir);
    }
}
