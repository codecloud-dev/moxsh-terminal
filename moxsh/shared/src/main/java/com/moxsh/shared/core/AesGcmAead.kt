package com.moxsh.shared.core

import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 保险箱的生产 AEAD：AES-256-GCM / 128-bit tag（JCE 标准算法，无第三方依赖）。
 *
 * CredentialVault 只定义 [Aead] 接口与封包格式；真正加解密由这里注入。
 * 与 Rust `terminal-core/src/aesgcm.rs` 的 AES-256-GCM 是同一算法族，
 * 封包布局（magic/version/设备指纹/salt/nonce/ciphertext+tag）由 CredentialVault 统一。
 */
class AesGcmAead : Aead {
    override fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray? =
        try {
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                updateAAD(aad)
            }.doFinal(plaintext)
        } catch (_: GeneralSecurityException) {
            null
        }

    override fun open(key: ByteArray, nonce: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray? =
        try {
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                updateAAD(aad)
            }.doFinal(sealed)
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null // nonce 长度非法等
        }
}
