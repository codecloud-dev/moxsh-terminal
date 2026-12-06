//! Ed25519 非对称签名：验签、密钥派生与签名。
//!
//! 选用经过审计的实现（ed25519-dalek），不自行实现公钥密码学。
//! 对称 HMAC 仍保留用于既有 IPC 握手，但插件/包签名验签统一走本模块的
//! 公钥验签：公钥可随 App 分发，私钥永不下发，泄露公钥无法伪造签名。

use ed25519_dalek::{ed25519::Signature, Signer, SigningKey, VerifyingKey};

/// 验签：公钥 32 字节、签名 64 字节、消息任意长度。任何解析失败返回 false。
pub fn verify(public_key: &[u8; 32], signature: &[u8; 64], message: &[u8]) -> bool {
    let Ok(vk) = VerifyingKey::from_bytes(public_key) else {
        return false;
    };
    let sig = Signature::from_bytes(signature);
    // strict：S 必须规范编码；拒绝可塑性签名。
    vk.verify_strict(message, &sig).is_ok()
}

/// 从 32 字节种子派生公钥（种子即私钥本体，须加密落盘）。
pub fn public_key_from_seed(seed: &[u8; 32]) -> [u8; 32] {
    SigningKey::from_bytes(seed).verifying_key().to_bytes()
}

/// 用种子对消息签名，返回（签名, 公钥）。
pub fn sign(seed: &[u8; 32], message: &[u8]) -> ([u8; 64], [u8; 32]) {
    let sk = SigningKey::from_bytes(seed);
    let pk = sk.verifying_key().to_bytes();
    (sk.sign(message).to_bytes(), pk)
}

/// 解析 64 位十六进制公钥字符串（大小写不敏感）。
pub fn public_key_from_hex(s: &str) -> Option<[u8; 32]> {
    let s = s.trim();
    if s.len() != 64 {
        return None;
    }
    let mut out = [0u8; 32];
    for (i, chunk) in s.as_bytes().chunks(2).enumerate() {
        let hi = (chunk[0] as char).to_digit(16)? as u8;
        let lo = (chunk[1] as char).to_digit(16)? as u8;
        out[i] = (hi << 4) | lo;
    }
    Some(out)
}

/// 公钥转小写十六进制（供 BuildConfig / 配置文件注入）。
pub fn public_key_to_hex(key: &[u8; 32]) -> String {
    let mut s = String::with_capacity(64);
    for b in key {
        s.push_str(&format!("{b:02x}"));
    }
    s
}

#[cfg(test)]
mod tests {
    use super::*;

    /// RFC 8032 TEST 1：seed 与公钥/签名均为标准向量，验证与实现互通。
    #[test]
    fn rfc8032_test1_verify_and_sign() {
        let seed = hex32("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60");
        let pk = hex32("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a");
        let sig = hex64("e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b");
        assert_eq!(public_key_from_seed(&seed), pk);
        assert!(verify(&pk, &sig, b""));
        let (own_sig, own_pk) = sign(&seed, b"");
        assert_eq!(own_pk, pk);
        assert_eq!(own_sig, sig, "确定性签名应与 RFC 向量一致");
    }

    /// 消息被篡改 / 公钥不匹配 / 签名畸形一律拒绝。
    #[test]
    fn rejects_wrong_message_key_and_signature() {
        let seed = [7u8; 32];
        let (sig, pk) = sign(&seed, b"original");
        assert!(verify(&pk, &sig, b"original"));
        assert!(!verify(&pk, &sig, b"tampered"));
        let mut wrong_pk = pk;
        wrong_pk[0] ^= 1;
        assert!(!verify(&wrong_pk, &sig, b"original"));
        let mut wrong_sig = sig;
        wrong_sig[10] ^= 1;
        assert!(!verify(&pk, &wrong_sig, b"original"));
    }

    #[test]
    fn hex_roundtrip_and_rejects_malformed() {
        let key = [0xabu8; 32];
        let hex = public_key_to_hex(&key);
        assert_eq!(hex.len(), 64);
        assert_eq!(public_key_from_hex(&hex), Some(key));
        assert_eq!(public_key_from_hex(&hex.to_uppercase()), Some(key));
        assert_eq!(public_key_from_hex("abcd"), None);
        assert_eq!(public_key_from_hex(&"z".repeat(64)), None);
    }

    fn hex32(s: &str) -> [u8; 32] {
        let v = hex(s);
        v.try_into().unwrap()
    }

    fn hex64(s: &str) -> [u8; 64] {
        let v = hex(s);
        v.try_into().unwrap()
    }

    fn hex(s: &str) -> Vec<u8> {
        s.as_bytes()
            .chunks(2)
            .map(|c| {
                let h = (c[0] as char).to_digit(16).unwrap() as u8;
                let l = (c[1] as char).to_digit(16).unwrap() as u8;
                (h << 4) | l
            })
            .collect()
    }
}
