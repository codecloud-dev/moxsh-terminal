package com.moxsh.shared.core

import java.io.File

/**
 * 保险箱里的「多条凭据」逻辑层（P0）。
 *
 * CredentialVault 封存单个 blob；这里把凭据列表按 JSONL（每行一个扁平 JSON 对象）
 * 序列化后整包封存。每次增/删都「解锁 → 改列表 → 重新封存 → 立刻锁定」，
 * 明文只在调用期间短暂驻留内存，不落盘为明文。
 *
 * 双因素 = 设备属性（[attrs]）+ 本地口令。设备属性来自宿主（Build.MANUFACTURER /
 * MODEL / FINGERPRINT 等），无指纹硬件或 BiometricPrompt 依赖；换设备后
 * unlock 返回 WRONG_DEVICE，需用导出的封包在新设备重新封存。
 */
data class CredentialRecord(
    val id: String,
    val label: String,
    val username: String = "",
    val secret: String = "",
    val updatedAt: Long = 0L,
) {
    fun toFields(): Map<String, String> = mapOf(
        "id" to id, "label" to label, "username" to username,
        "secret" to secret, "updatedAt" to updatedAt.toString(),
    )

    companion object {
        fun fromFields(f: Map<String, String>): CredentialRecord? {
            val id = f["id"]?.takeIf { it.isNotBlank() } ?: return null
            return CredentialRecord(
                id = id,
                label = f["label"] ?: id,
                username = f["username"] ?: "",
                secret = f["secret"] ?: "",
                updatedAt = f["updatedAt"]?.toLongOrNull() ?: 0L,
            )
        }
    }
}

/** 保险箱操作结果：成功 / 双因素拒绝 / 落盘失败。 */
sealed class VaultOutcome<out T> {
    data class Ok<T>(val value: T) : VaultOutcome<T>()
    data class Denied(val result: UnlockResult) : VaultOutcome<Nothing>()
    data object WriteFailed : VaultOutcome<Nothing>()
}

class VaultStore(
    private val file: File,
    private val aead: Aead,
    private val attrs: Map<String, String>,
    iterations: Int = 100_000,
) {
    private val vault = CredentialVault(file, aead, iterations)

    fun hasVault(): Boolean = file.exists()

    /** 仅校验口令/设备，不留下明文（UI 的「打开保险箱」按钮）。 */
    fun verify(passphrase: String): UnlockResult =
        vault.unlock(attrs, passphrase.toByteArray(Charsets.UTF_8)).also { vault.lock() }

    /** 列出凭据（不修改封包）。 */
    fun list(passphrase: String): VaultOutcome<List<CredentialRecord>> =
        withUnlocked(passphrase) { decode(it) }

    /** 新建封包（仅当尚无保险箱）；已有封包用 add。 */
    fun create(passphrase: String): VaultOutcome<Unit> {
        if (hasVault()) return VaultOutcome.WriteFailed
        return writeAll(passphrase, emptyList())
    }

    /** 新增/覆盖一条凭据（同 id 视为更新）。 */
    fun add(passphrase: String, record: CredentialRecord): VaultOutcome<Unit> =
        mutate(passphrase) { list ->
            val updated = record.copy(updatedAt = System.currentTimeMillis())
            list.removeAll { it.id == updated.id }
            list.add(updated)
            true
        }

    /** 按 id 删除凭据。 */
    fun remove(passphrase: String, id: String): VaultOutcome<Unit> =
        mutate(passphrase) { it.removeAll { record -> record.id == id }; true }

    /** 导出为 base64 封包（含设备绑定信息）。 */
    fun exportEnvelope(): String? = vault.exportEnvelope()

    /** 导入封包，导入后本地立即锁定。 */
    fun importEnvelope(text: String): Boolean = vault.importEnvelope(text)

    /** 清空内存明文（页面退出时调用）。 */
    fun lock() = vault.lock()

    private inline fun <T> withUnlocked(
        passphrase: String,
        body: (ByteArray) -> T,
    ): VaultOutcome<T> {
        val r = vault.unlock(attrs, passphrase.toByteArray(Charsets.UTF_8))
        if (r != UnlockResult.SUCCESS) {
            vault.lock()
            return VaultOutcome.Denied(r)
        }
        return try {
            VaultOutcome.Ok(body(vault.peek() ?: return VaultOutcome.WriteFailed))
        } finally {
            vault.lock()
        }
    }

    private fun mutate(
        passphrase: String,
        op: (MutableList<CredentialRecord>) -> Boolean,
    ): VaultOutcome<Unit> {
        val r = vault.unlock(attrs, passphrase.toByteArray(Charsets.UTF_8))
        if (r != UnlockResult.SUCCESS) {
            vault.lock()
            return VaultOutcome.Denied(r)
        }
        return try {
            val plain = vault.peek() ?: return VaultOutcome.WriteFailed
            val list = decode(plain).toMutableList()
            if (!op(list)) return VaultOutcome.WriteFailed
            if (!vault.seal(encode(list), attrs, passphrase.toByteArray(Charsets.UTF_8))) {
                VaultOutcome.WriteFailed
            } else {
                VaultOutcome.Ok(Unit)
            }
        } finally {
            vault.lock()
        }
    }

    private fun writeAll(passphrase: String, records: List<CredentialRecord>): VaultOutcome<Unit> =
        if (vault.seal(encode(records), attrs, passphrase.toByteArray(Charsets.UTF_8))) {
            VaultOutcome.Ok(Unit)
        } else {
            VaultOutcome.WriteFailed
        }

    private fun decode(plain: ByteArray): List<CredentialRecord> =
        String(plain, Charsets.UTF_8).lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { FlatJson.parseObj(it) }
            .mapNotNull { CredentialRecord.fromFields(it) }
            .toList()

    private fun encode(records: List<CredentialRecord>): ByteArray =
        records.joinToString("\n") { FlatJson.obj(it.toFields()) }.toByteArray(Charsets.UTF_8)
}
