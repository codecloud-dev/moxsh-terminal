package com.moxsh.shared.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Base64

// ─────────────────────────────────────────────────────────────────────────────
// SSH 四能力（多主机 / 端口转发 / 主机指纹 / Ed25519 密钥）的 Kotlin 侧数据契约。
// 文件格式与 Rust `terminal-core/src/ssh.rs` 的 TSV 完全同构，便于将来 JNI 接真传输。
// TODO_JNI：本文件只做配置与判定；真正 SSH 传输由 OpenSSH 客户端经 PTY 执行（app 层）。
// ─────────────────────────────────────────────────────────────────────────────

private val SAFE_FIELD = Regex("^[A-Za-z0-9._@:-]+$")

/** 与 Rust escape_field 一致：非白名单字节按 %xx 编码，保证任意 UTF-8 往返无损。 */
internal fun sshEscapeField(s: String): String = buildString {
    for (b in s.toByteArray(Charsets.UTF_8)) {
        val c = b.toInt() and 0xff
        val ch = c.toChar()
        if (c in 0..127 && (ch.isLetterOrDigit() || ch in "._@:-")) append(ch)
        else append("%%%02x".format(c))
    }
}

internal fun sshUnescapeField(s: String): String {
    val bytes = ByteArrayOutputStream()
    var i = 0
    while (i < s.length) {
        if (s[i] == '%' && i + 2 < s.length) {
            val v = s.substring(i + 1, i + 3).toIntOrNull(16)
            if (v != null) {
                bytes.write(v)
                i += 3
                continue
            }
        }
        bytes.write(s[i].code and 0xff)
        i++
    }
    return String(bytes.toByteArray(), Charsets.UTF_8)
}

private fun splitTsv(text: String, fields: Int): List<List<String>> =
    text.lineSequence()
        .filter { it.isNotBlank() }
        .mapNotNull { line ->
            val parts = line.split('\t').map(::sshUnescapeField)
            parts.takeIf { it.size == fields }
        }.toList()

private fun atomicWrite(path: File, text: String): Boolean = try {
    path.parentFile?.mkdirs()
    val tmp = File(path.path + ".tmp")
    tmp.writeText(text)
    if (path.exists() && !path.delete()) false else tmp.renameTo(path)
} catch (_: Exception) {
    false
}

enum class ForwardKind(val wire: String) {
    LOCAL("local"), REMOTE("remote"), DYNAMIC("dynamic");

    companion object {
        fun parse(s: String): ForwardKind? = entries.firstOrNull { it.wire == s }
    }
}

data class ForwardRule(
    val id: String,
    val kind: ForwardKind,
    val listenHost: String,
    val listenPort: Int,
    val targetHost: String = "",
    val targetPort: Int = 0,
) {
    fun valid(): Boolean = id.isNotBlank() && listenHost.isNotBlank() && listenPort in 1..65535 &&
        when (kind) {
            ForwardKind.LOCAL, ForwardKind.REMOTE -> targetHost.isNotBlank() && targetPort in 1..65535
            ForwardKind.DYNAMIC -> targetHost.isBlank() && targetPort == 0
        }

    fun toLine(): String = listOf(id, kind.wire, listenHost, listenPort.toString(), targetHost, targetPort.toString())
        .joinToString("\t", transform = ::sshEscapeField)

    companion object {
        fun fromLine(line: String): ForwardRule? =
            fromParts(line.split('\t').map(::sshUnescapeField))

        internal fun fromParts(p: List<String>): ForwardRule? {
            if (p.size != 6) return null
            val kind = ForwardKind.parse(p[1]) ?: return null
            return ForwardRule(
                id = p[0], kind = kind, listenHost = p[2],
                listenPort = p[3].toIntOrNull() ?: return null,
                targetHost = p[4], targetPort = p[5].toIntOrNull() ?: return null,
            ).takeIf { it.valid() }
        }
    }
}

data class SshHost(
    val id: String,
    val alias: String,
    val hostname: String,
    val port: Int = 22,
    val username: String = "root",
    val keyId: String = "",
) {
    /** 命令拼接前必须校验：杜绝用户字段注入 shell。 */
    fun valid(): Boolean =
        id.isNotBlank() && id.length <= 64 && SAFE_FIELD.matches(id) &&
            hostname.isNotBlank() && hostname.length <= 253 && SAFE_FIELD.matches(hostname) &&
            username.isNotBlank() && SAFE_FIELD.matches(username) &&
            port in 1..65535 && (keyId.isBlank() || SAFE_FIELD.matches(keyId))

    fun toLine(): String = listOf(id, alias, hostname, port.toString(), username, keyId)
        .joinToString("\t", transform = ::sshEscapeField)

    companion object {
        fun fromLine(line: String): SshHost? {
            val p = line.split('\t').map(::sshUnescapeField)
            if (p.size != 6) return null
            return SshHost(
                id = p[0], alias = p[1], hostname = p[2],
                port = p[3].toIntOrNull() ?: return null,
                username = p[4], keyId = p[5],
            ).takeIf { it.valid() }
        }
    }
}

data class KnownHost(
    val pattern: String,
    val keyType: String,
    val blob: String,
    val fingerprint: String,
)

data class SshKeyMeta(val id: String, val publicKeyHex: String, val comment: String = "")

sealed class TrustDecision {
    data object New : TrustDecision()
    data object Trusted : TrustDecision()
    data class Changed(val expected: String, val actual: String) : TrustDecision()
}

object SshCrypto {
    /** OpenSSH 公钥 blob 的 SHA-256 指纹，格式 `SHA256:aa:bb:…`（与 Rust 一致）。 */
    fun fingerprint(blobBase64: String): String? = try {
        val raw = Base64.getDecoder().decode(blobBase64.trim())
        if (raw.isEmpty()) null
        else "SHA256:" + MessageDigest.getInstance("SHA-256").digest(raw)
            .joinToString(":") { "%02x".format(it.toInt() and 0xff) }
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun matches(pattern: String, host: String): Boolean =
        if (pattern.startsWith("*.")) host.endsWith(pattern.removePrefix("*.")) &&
            host.length > pattern.length - 2
        else pattern == host

    /** 首次信任 / 已信任 / 密钥变更 三态判定。 */
    fun decision(entries: List<KnownHost>, host: String, keyType: String, blob: String): TrustDecision {
        val actual = fingerprint(blob) ?: return TrustDecision.New
        return entries.firstOrNull { matches(it.pattern, host) && it.keyType == keyType }
            ?.let { if (it.blob == blob) TrustDecision.Trusted else TrustDecision.Changed(it.fingerprint, actual) }
            ?: TrustDecision.New
    }
}

object SshCommand {
    private fun quote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /**
     * 构造真实可执行的 ssh 命令行：
     *  - 强制校验 host 字段，避免命令注入；
     *  - StrictHostKeyChecking=yes + 我们自己的 known_hosts，让 Kotlin 侧的信任判定真正生效；
     *  - 端口转发规则直接映射为 -L/-R/-D。
     */
    fun build(
        host: SshHost,
        knownHostsFile: File,
        keyDir: File,
        forwards: List<ForwardRule>,
        strict: Boolean = true,
    ): String {
        require(host.valid()) { "非法的 SSH 主机配置" }
        val args = mutableListOf("ssh", "-p", host.port.toString(),
            "-o", "StrictHostKeyChecking=${if (strict) "yes" else "accept-new"}",
            "-o", "UserKnownHostsFile=${knownHostsFile.absolutePath}")
        if (host.keyId.isNotBlank()) {
            args += listOf("-i", File(keyDir, "key-${host.keyId}").absolutePath)
        }
        forwards.filter { it.valid() }.forEach { r ->
            when (r.kind) {
                ForwardKind.LOCAL -> args += listOf("-L", "${r.listenHost}:${r.listenPort}:${r.targetHost}:${r.targetPort}")
                ForwardKind.REMOTE -> args += listOf("-R", "${r.listenHost}:${r.listenPort}:${r.targetHost}:${r.targetPort}")
                ForwardKind.DYNAMIC -> args += listOf("-D", "${r.listenHost}:${r.listenPort}")
            }
        }
        args += "${host.username}@${host.hostname}"
        return args.joinToString(" ") { quote(it) }
    }
}

/**
 * TSV 持久化（应用私有目录）。路径与 Rust HostStore/ForwardStore/KnownHosts/KeyStore 一致，
 * 另写一份 OpenSSH 格式 known_hosts 供 ssh 客户端本身强制校验。
 */
class SshStore(private val dir: File) {
    private val hostsFile get() = File(dir, "hosts.tsv")
    private val forwardsFile get() = File(dir, "forwards.tsv")
    private val knownFile get() = File(dir, "known_hosts.tsv")
    val opensshKnownFile get() = File(dir, "known_hosts")
    private val keysFile get() = File(dir, "keys.tsv")
    val keyDir get() = File(dir, "keys")

    fun hosts(): List<SshHost> =
        if (!hostsFile.exists()) emptyList()
        else splitTsv(hostsFile.readText(), 6).mapNotNull {
            SshHost(it[0], it[1], it[2], it[3].toIntOrNull() ?: return@mapNotNull null, it[4], it[5])
                .takeIf { h -> h.valid() }
        }

    fun addHost(host: SshHost): Boolean {
        if (!host.valid() || hosts().any { it.id == host.id }) return false
        return writeHosts(hosts() + host)
    }

    fun updateHost(host: SshHost): Boolean {
        if (!host.valid()) return false
        val all = hosts()
        if (all.none { it.id == host.id }) return false
        return writeHosts(all.map { if (it.id == host.id) host else it })
    }

    fun removeHost(id: String): Boolean {
        val all = hosts()
        if (all.none { it.id == id }) return false
        return writeHosts(all.filterNot { it.id == id }) and
            writeForwards(forwards().filterNot { it.id.startsWith("$id:") })
    }

    private fun writeHosts(list: List<SshHost>): Boolean =
        atomicWrite(hostsFile, list.joinToString("\n") { it.toLine() } + if (list.isEmpty()) "" else "\n")

    /** 转发规则 id 用 `hostId:short` 命名，兼容 Rust 的 6 字段格式并天然按主机分组。 */
    fun forwards(hostId: String? = null): List<ForwardRule> =
        if (!forwardsFile.exists()) emptyList()
        else splitTsv(forwardsFile.readText(), 6)
            .mapNotNull { ForwardRule.fromParts(it) }
            .filter { hostId == null || it.id.startsWith("$hostId:") }

    fun addForward(rule: ForwardRule): Boolean {
        if (!rule.valid() || forwards().any { it.id == rule.id }) return false
        return writeForwards(forwards() + rule)
    }

    fun removeForward(id: String): Boolean {
        val all = forwards()
        if (all.none { it.id == id }) return false
        return writeForwards(all.filterNot { it.id == id })
    }

    private fun writeForwards(list: List<ForwardRule>): Boolean =
        atomicWrite(forwardsFile, list.joinToString("\n") { it.toLine() } + if (list.isEmpty()) "" else "\n")

    fun knownHosts(): List<KnownHost> =
        if (!knownFile.exists()) emptyList()
        else splitTsv(knownFile.readText(), 4).map { KnownHost(it[0], it[1], it[2], it[3]) }

    fun decision(host: String, keyType: String, blob: String): TrustDecision =
        SshCrypto.decision(knownHosts(), host, keyType, blob)

    /** 用户首次信任（或显式接受变更）后落盘：TSV 给内核，OpenSSH 格式给 ssh 客户端。 */
    fun trust(host: String, keyType: String, blob: String): Boolean {
        val fp = SshCrypto.fingerprint(blob) ?: return false
        val all = knownHosts().filterNot { it.pattern == host && it.keyType == keyType } +
            KnownHost(host, keyType, blob, fp)
        val tsvOk = atomicWrite(knownFile, all.joinToString("\n") {
            listOf(it.pattern, it.keyType, it.blob, it.fingerprint).joinToString("\t", transform = ::sshEscapeField)
        } + "\n")
        val opensshOk = atomicWrite(opensshKnownFile,
            all.joinToString("\n") { "${it.pattern} ${it.keyType} ${it.blob}" } + "\n")
        return tsvOk && opensshOk
    }

    fun keys(): List<SshKeyMeta> =
        if (!keysFile.exists()) emptyList()
        else splitTsv(keysFile.readText(), 3).map { SshKeyMeta(it[0], it[1], it[2]) }

    fun addKey(meta: SshKeyMeta): Boolean {
        if (meta.id.isBlank() || !SAFE_FIELD.matches(meta.id) || keys().any { it.id == meta.id }) return false
        return atomicWrite(keysFile, (keys() + meta).joinToString("\n") {
            listOf(it.id, it.publicKeyHex, it.comment).joinToString("\t", transform = ::sshEscapeField)
        } + "\n")
    }

    fun removeKey(id: String): Boolean {
        val all = keys()
        if (all.none { it.id == id }) return false
        return atomicWrite(keysFile, all.filterNot { it.id == id }.joinToString("\n") {
            listOf(it.id, it.publicKeyHex, it.comment).joinToString("\t", transform = ::sshEscapeField)
        } + "\n")
    }
}
