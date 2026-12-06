package com.moxsh.shared.core

import java.io.File
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 密钥与凭据保险箱（P0）：本地加密落盘 + 设备指纹双因素解锁 + 导入导出。
 *
 * AEAD 算法由 [Aead] 注入——生产实现走 Rust `aesgcm` 的 JNI 桥接（同一份
 * AES-256-GCM 实现），JVM 自测用确定性桩验证封包/解包/双因素状态机。
 * 这里只负责"密钥派生 + 上下文绑定 + 格式化 + 解锁判定"，不重复实现密码学原语。
 */

/** 认证加密接口；返回 null 表示认证失败或参数非法。 */
interface Aead {
    fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray?
    fun open(key: ByteArray, nonce: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray?
}

/** 设备指纹：把设备属性规范化后做 FNV-1a 64 位摘要，属性任一变化即失配。 */
object DeviceFingerprint {
    fun derive(attrs: Map<String, String>): String {
        val canon = attrs.filterValues { it.isNotBlank() }
            .toSortedMap()
            .entries.joinToString("\u0001") { "${it.key}=${it.value}" }
        var h = 0xcbf29ce484222325UL
        for (b in canon.toByteArray(Charsets.UTF_8)) {
            h = (h xor b.toULong()) * 0x100000001b3UL
        }
        return h.toString(16).padStart(16, '0')
    }

    fun matches(expected: String, attrs: Map<String, String>): Boolean =
        derive(attrs) == expected
}

/** PBKDF2-HMAC-SHA256（标准算法，注入迭代次数便于测试）。 */
internal fun pbkdf2Sha256(password: ByteArray, salt: ByteArray, iterations: Int, outLen: Int): ByteArray {
    require(iterations > 0 && outLen > 0)
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(password, "HmacSHA256"))
    val out = ByteArray(outLen)
    var offset = 0
    var block = 1
    while (offset < outLen) {
        mac.update(salt)
        mac.update(byteArrayOf(
            (block ushr 24).toByte(), (block ushr 16).toByte(),
            (block ushr 8).toByte(), block.toByte(),
        ))
        var u = mac.doFinal()
        val t = u.copyOf()
        repeat(iterations - 1) {
            u = mac.doFinal(u)
            for (i in t.indices) t[i] = (t[i].toInt() xor u[i].toInt()).toByte()
        }
        val n = minOf(t.size, outLen - offset)
        System.arraycopy(t, 0, out, offset, n)
        offset += n
        block++
    }
    return out
}

enum class UnlockResult {
    SUCCESS,
    NO_VAULT,
    WRONG_DEVICE,
    WRONG_PASSPHRASE,
    CORRUPT,
}

/**
 * 保险箱：单个密文 blob 落盘为 [file]，封包绑定设备指纹与版本。
 * 解锁必须同时满足"当前设备属性匹配 + 口令正确"两个条件。
 */
class CredentialVault(
    private val file: File,
    private val aead: Aead,
    private val iterations: Int = 100_000,
) {
    private companion object {
        val MAGIC = "MOXSHVLT1".toByteArray(Charsets.US_ASCII) // 9 字节
        const val VERSION: Byte = 1
        const val SALT_LEN = 16
        const val NONCE_LEN = 12
        const val FP_LEN = 16 // FNV-1a 64 的 hex 长度
        const val HEADER = 9 + 1 + FP_LEN + SALT_LEN + NONCE_LEN
        val RNG = SecureRandom()
    }

    @Volatile
    private var plaintext: ByteArray? = null

    fun isUnlocked(): Boolean = plaintext != null

    /** 锁定：立即清零内存中的明文。 */
    fun lock() {
        plaintext?.fill(0)
        plaintext = null
    }

    /** 取走明文副本；未解锁返回 null。 */
    fun peek(): ByteArray? = plaintext?.copyOf()

    /** 用设备属性 + 口令封存一段凭据；返回是否成功落盘。 */
    fun seal(secret: ByteArray, attrs: Map<String, String>, passphrase: ByteArray): Boolean {
        val fp = DeviceFingerprint.derive(attrs).toByteArray(Charsets.US_ASCII)
        val salt = ByteArray(SALT_LEN).also { RNG.nextBytes(it) }
        val nonce = ByteArray(NONCE_LEN).also { RNG.nextBytes(it) }
        val aad = MAGIC + byteArrayOf(VERSION) + fp
        val key = pbkdf2Sha256(passphrase, salt, iterations, 32)
        val sealed = aead.seal(key, nonce, aad, secret) ?: return false
        val blob = ByteArray(HEADER + sealed.size)
        var p = 0
        System.arraycopy(MAGIC, 0, blob, p, MAGIC.size); p += MAGIC.size
        blob[p++] = VERSION
        System.arraycopy(fp, 0, blob, p, FP_LEN); p += FP_LEN
        System.arraycopy(salt, 0, blob, p, SALT_LEN); p += SALT_LEN
        System.arraycopy(nonce, 0, blob, p, NONCE_LEN); p += NONCE_LEN
        System.arraycopy(sealed, 0, blob, p, sealed.size)
        return try {
            file.parentFile?.mkdirs()
            val tmp = File(file.path + ".tmp")
            tmp.writeBytes(blob)
            if (file.exists() && !file.delete()) return false
            tmp.renameTo(file)
        } catch (_: Exception) {
            false
        }
    }

    /** 双因素解锁：设备属性必须与封存时一致，且口令正确。 */
    fun unlock(attrs: Map<String, String>, passphrase: ByteArray): UnlockResult {
        val blob = if (file.exists()) file.readBytes() else return UnlockResult.NO_VAULT
        if (blob.size < HEADER + 16) return UnlockResult.CORRUPT
        if (!blob.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)
            || blob[MAGIC.size] != VERSION
        ) return UnlockResult.CORRUPT

        val fp = String(blob, MAGIC.size + 1, FP_LEN, Charsets.US_ASCII)
        if (!DeviceFingerprint.matches(fp, attrs)) return UnlockResult.WRONG_DEVICE

        val salt = blob.copyOfRange(MAGIC.size + 1 + FP_LEN, MAGIC.size + 1 + FP_LEN + SALT_LEN)
        val nonceFrom = MAGIC.size + 1 + FP_LEN + SALT_LEN
        val nonce = blob.copyOfRange(nonceFrom, nonceFrom + NONCE_LEN)
        val aad = MAGIC + byteArrayOf(VERSION) + fp.toByteArray(Charsets.US_ASCII)
        val key = pbkdf2Sha256(passphrase, salt, iterations, 32)
        val plain = aead.open(key, nonce, aad, blob.copyOfRange(HEADER, blob.size))
            ?: return UnlockResult.WRONG_PASSPHRASE
        plaintext?.fill(0)
        plaintext = plain
        return UnlockResult.SUCCESS
    }

    /** 导出为可分享的 base64 封包（含设备绑定信息，仅在新设备重新封存时可导入）。 */
    fun exportEnvelope(): String? =
        if (file.exists()) Base64.getEncoder().encodeToString(file.readBytes()) else null

    /** 导入封包：校验 magic/版本/长度后覆盖本地 blob。 */
    fun importEnvelope(text: String): Boolean = try {
        val blob = Base64.getDecoder().decode(text.trim())
        if (blob.size < HEADER + 16) false
        else if (!blob.copyOfRange(0, MAGIC.size).contentEquals(MAGIC) || blob[MAGIC.size] != VERSION) false
        else {
            file.parentFile?.mkdirs()
            file.writeBytes(blob)
            lock()
            true
        }
    } catch (_: IllegalArgumentException) {
        false
    }
}

/** 生产 AEAD 桥接占位：由 app 层注入对 Rust `aesgcm` 的 JNI 封装。 */
internal class Sha256XorAeadForTest : Aead {
    private fun tag(key: ByteArray, aad: ByteArray, nonce: ByteArray, body: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        mac.update(aad)
        mac.update(nonce)
        return mac.doFinal(body)
    }

    override fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray? {
        val mask = pbkdf2Sha256(key, nonce, 1, plaintext.size)
        val cipher = ByteArray(plaintext.size) { (plaintext[it].toInt() xor mask[it].toInt()).toByte() }
        return cipher + tag(key, aad, nonce, cipher)
    }

    override fun open(key: ByteArray, nonce: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray? {
        if (sealed.size < 32) return null
        val body = sealed.copyOfRange(0, sealed.size - 32)
        val tag = sealed.copyOfRange(sealed.size - 32, sealed.size)
        if (!tag.contentEquals(tag(key, aad, nonce, body))) return null
        val mask = pbkdf2Sha256(key, nonce, 1, body.size)
        return ByteArray(body.size) { (body[it].toInt() xor mask[it].toInt()).toByte() }
    }
}
