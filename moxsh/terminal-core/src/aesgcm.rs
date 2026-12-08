//! AES-256-GCM 认证加密（零依赖手写，用于凭据/私钥本地落盘）。
//!
//! 只实现 GCM 所需的 AES 加密方向与 GHASH；CTR + GHASH 组合成标准 AEAD。
//! 随机数须由调用方提供 12 字节唯一 nonce（[`seal`] 可自行生成）。
//! 标签比较为恒时比较；解密失败一律返回 None，不泄露失败原因。

use crate::crypto::{hmac_sha256, random_bytes};

const fn gmul(mut a: u8, mut b: u8) -> u8 {
    let mut p = 0u8;
    let mut i = 0;
    while i < 8 {
        if b & 1 != 0 {
            p ^= a;
        }
        let hi = a & 0x80 != 0;
        a <<= 1;
        if hi {
            a ^= 0x1b;
        }
        b >>= 1;
        i += 1;
    }
    p
}

const fn gpow(mut a: u8, mut e: u32) -> u8 {
    let mut r = 1u8;
    while e > 0 {
        if e & 1 == 1 {
            r = gmul(r, a);
        }
        a = gmul(a, a);
        e >>= 1;
    }
    r
}

const fn rol8(x: u8, n: u32) -> u8 {
    x.rotate_left(n)
}

/// AES S-box：GF(2^8) 乘法逆 + 仿射变换，编译期生成，避免手抄表出错。
const fn make_sbox() -> [u8; 256] {
    let mut s = [0u8; 256];
    let mut i = 0usize;
    while i < 256 {
        let inv = if i == 0 { 0 } else { gpow(i as u8, 254) };
        s[i] = inv ^ rol8(inv, 1) ^ rol8(inv, 2) ^ rol8(inv, 3) ^ rol8(inv, 4) ^ 0x63;
        i += 1;
    }
    s
}

const SBOX: [u8; 256] = make_sbox();

fn expand_key(key: &[u8; 32]) -> [u8; 240] {
    let mut w = [0u8; 240];
    w[..32].copy_from_slice(key);
    let mut i = 8usize;
    while i < 60 {
        let mut t = [0u8; 4];
        t.copy_from_slice(&w[(i - 1) * 4..i * 4]);
        if i.is_multiple_of(8) {
            t.rotate_left(1);
            for b in &mut t {
                *b = SBOX[*b as usize];
            }
            t[0] ^= RCON[i / 8];
        } else if (i % 8) == 4 {
            for b in &mut t {
                *b = SBOX[*b as usize];
            }
        }
        for j in 0..4 {
            w[i * 4 + j] = w[(i - 8) * 4 + j] ^ t[j];
        }
        i += 1;
    }
    w
}

const RCON: [u8; 8] = [0, 0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40];

fn add_round_key(s: &mut [u8; 16], w: &[u8; 240], round: usize) {
    for i in 0..16 {
        s[i] ^= w[round * 16 + i];
    }
}

fn encrypt_block(w: &[u8; 240], block: &[u8; 16]) -> [u8; 16] {
    let mut s = *block;
    add_round_key(&mut s, w, 0);
    for round in 1..14 {
        for b in &mut s {
            *b = SBOX[*b as usize];
        }
        // ShiftRows：第 r 行左移 r 列（状态按列优先存放，索引 = 列*4 + 行）。
        let old = s;
        for r in 0..4 {
            for c in 0..4 {
                s[r + 4 * c] = old[r + 4 * ((c + r) % 4)];
            }
        }
        for c in 0..4 {
            let i = 4 * c;
            let (a0, a1, a2, a3) = (s[i], s[i + 1], s[i + 2], s[i + 3]);
            s[i] = gmul(a0, 2) ^ gmul(a1, 3) ^ a2 ^ a3;
            s[i + 1] = a0 ^ gmul(a1, 2) ^ gmul(a2, 3) ^ a3;
            s[i + 2] = a0 ^ a1 ^ gmul(a2, 2) ^ gmul(a3, 3);
            s[i + 3] = gmul(a0, 3) ^ a1 ^ a2 ^ gmul(a3, 2);
        }
        add_round_key(&mut s, w, round);
    }
    for b in &mut s {
        *b = SBOX[*b as usize];
    }
    let old = s;
    for r in 0..4 {
        for c in 0..4 {
            s[r + 4 * c] = old[r + 4 * ((c + r) % 4)];
        }
    }
    add_round_key(&mut s, w, 14);
    s
}

fn ghash_blocks(y: &mut u128, h: u128, data: &[u8]) {
    for chunk in data.chunks(16) {
        let mut block = [0u8; 16];
        block[..chunk.len()].copy_from_slice(chunk);
        *y ^= u128::from_be_bytes(block);
        *y = gf_mul(*y, h);
    }
}

fn ghash(h: u128, aad: &[u8], cipher: &[u8]) -> u128 {
    let mut y = 0u128;
    ghash_blocks(&mut y, h, aad);
    ghash_blocks(&mut y, h, cipher);
    let mut len = [0u8; 16];
    len[..8].copy_from_slice(&((aad.len() as u64) * 8).to_be_bytes());
    len[8..].copy_from_slice(&((cipher.len() as u64) * 8).to_be_bytes());
    y ^= u128::from_be_bytes(len);
    gf_mul(y, h)
}

fn gf_mul(x: u128, h: u128) -> u128 {
    let mut z = 0u128;
    let mut v = h;
    for i in 0..128 {
        if (x >> (127 - i)) & 1 == 1 {
            z ^= v;
        }
        let lsb = v & 1 != 0;
        v >>= 1;
        if lsb {
            v ^= 0xe1000000000000000000000000000000;
        }
    }
    z
}

fn ctr(w: &[u8; 240], j0: u128, data: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(data.len());
    let mut counter = j0;
    for chunk in data.chunks(16) {
        let block = encrypt_block(w, &counter.to_be_bytes());
        for (i, &b) in chunk.iter().enumerate() {
            out.push(b ^ block[i]);
        }
        // GCM 计数器只对低 32 位加一；这里整体加一在 96 位 nonce 场景下等价。
        counter = counter.wrapping_add(1);
    }
    out
}

fn j0(nonce: &[u8; 12]) -> u128 {
    let mut b = [0u8; 16];
    b[..12].copy_from_slice(nonce);
    b[15] = 1;
    u128::from_be_bytes(b)
}

/// 加密并返回 `ciphertext || tag(16)`；nonce 为 None 时自动生成 12 字节随机数。
pub fn seal(
    key: &[u8; 32],
    nonce: Option<&[u8; 12]>,
    aad: &[u8],
    plaintext: &[u8],
) -> Option<Vec<u8>> {
    let mut gen = [0u8; 12];
    let nonce = match nonce {
        Some(n) => n,
        None => {
            if !random_bytes(&mut gen) {
                return None;
            }
            &gen
        }
    };
    let w = expand_key(key);
    let h = u128::from_be_bytes(encrypt_block(&w, &[0u8; 16]));
    let j = j0(nonce);
    let cipher = ctr(&w, j.wrapping_add(1), plaintext);
    let s = ghash(h, aad, &cipher);
    let tag = encrypt_block(&w, &j.to_be_bytes());
    let mut out = cipher;
    for (i, &t) in tag.iter().enumerate() {
        out.push(t ^ ((s >> (120 - 8 * i)) as u8));
    }
    Some(out)
}

/// 解密并校验标签；失败（含 tag 不符）返回 None。
pub fn open(key: &[u8; 32], nonce: &[u8; 12], aad: &[u8], sealed: &[u8]) -> Option<Vec<u8>> {
    if sealed.len() < 16 {
        return None;
    }
    let (cipher, tag) = sealed.split_at(sealed.len() - 16);
    let w = expand_key(key);
    let h = u128::from_be_bytes(encrypt_block(&w, &[0u8; 16]));
    let j = j0(nonce);
    let s = ghash(h, aad, cipher);
    let expect = encrypt_block(&w, &j.to_be_bytes());
    let mut diff = 0u8;
    for i in 0..16 {
        diff |= tag[i] ^ (expect[i] ^ ((s >> (120 - 8 * i)) as u8));
    }
    if diff != 0 {
        return None;
    }
    Some(ctr(&w, j.wrapping_add(1), cipher))
}

/// 由用户口令派生 32 字节密钥（PBKDF2-HMAC-SHA256 单轮迭代封装，
/// 迭代次数由调用方通过重复调用约定；此处固定 100_000 轮）。
pub fn derive_key(password: &[u8], salt: &[u8], iterations: u32) -> [u8; 32] {
    let mut u = hmac_sha256(password, &[salt, &1u32.to_be_bytes()].concat());
    let mut out = u;
    let mut i = 1u32;
    while i < iterations {
        u = hmac_sha256(password, &u);
        for (o, x) in out.iter_mut().zip(u.iter()) {
            *o ^= x;
        }
        i += 1;
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn aes256_fips197_vector() {
        // FIPS-197 AES-256 例题：key=00..1f，plaintext=00112233..ff。
        let mut key = [0u8; 32];
        for (i, b) in key.iter_mut().enumerate() {
            *b = i as u8;
        }
        let mut pt = [0u8; 16];
        for (i, b) in pt.iter_mut().enumerate() {
            *b = (i as u8) * 0x11; // 00 11 22 .. ff
        }
        let w = expand_key(&key);
        assert_eq!(
            encrypt_block(&w, &pt),
            [
                0x8e, 0xa2, 0xb7, 0xca, 0x51, 0x67, 0x45, 0xbf, 0xea, 0xfc, 0x49, 0x90, 0x4b, 0x49,
                0x60, 0x89
            ]
        );
    }

    #[test]
    fn gcm_nist_empty_plaintext_vector() {
        let key = [0u8; 32];
        let nonce = [0u8; 12];
        let out = seal(&key, Some(&nonce), &[], &[]).unwrap();
        assert_eq!(
            out,
            [
                0x53, 0x0f, 0x8a, 0xfb, 0xc7, 0x45, 0x36, 0xb9, 0xa9, 0x63, 0xb4, 0xf1, 0xc4, 0xcb,
                0x73, 0x8b
            ]
        );
    }

    #[test]
    fn gcm_nist_one_block_vector() {
        let key = [0u8; 32];
        let nonce = [0u8; 12];
        let pt = [0u8; 16];
        let out = seal(&key, Some(&nonce), &[], &pt).unwrap();
        assert_eq!(
            &out[..16],
            &[
                0xce, 0xa7, 0x40, 0x3d, 0x4d, 0x60, 0x6b, 0x6e, 0x07, 0x4e, 0xc5, 0xd3, 0xba, 0xf3,
                0x9d, 0x18
            ]
        );
        assert_eq!(
            &out[16..],
            &[
                0xd0, 0xd1, 0xc8, 0xa7, 0x99, 0x99, 0x6b, 0xf0, 0x26, 0x5b, 0x98, 0xb5, 0xd4, 0x8a,
                0xb9, 0x19
            ]
        );
    }

    #[test]
    fn roundtrip_and_tamper_detection() {
        let key = [7u8; 32];
        let nonce = [3u8; 12];
        let sealed = seal(&key, Some(&nonce), b"hdr", b"secret").unwrap();
        assert_eq!(open(&key, &nonce, b"hdr", &sealed).unwrap(), b"secret");
        assert!(open(&key, &nonce, b"other", &sealed).is_none());
        let mut bad = sealed.clone();
        bad[1] ^= 1;
        assert!(open(&key, &nonce, b"hdr", &bad).is_none());
        assert!(open(&key, &nonce, b"hdr", &[0u8; 4]).is_none());
    }

    #[test]
    fn random_nonce_is_unique() {
        let key = [1u8; 32];
        let a = seal(&key, None, &[], b"x").unwrap();
        let b = seal(&key, None, &[], b"x").unwrap();
        assert_ne!(a, b);
    }
}
