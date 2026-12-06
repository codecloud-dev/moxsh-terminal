package com.moxsh.shared.core

import java.io.File

/**
 * 配置跨端同步（P1）：会话/主题/镜像源/快捷键打包同步。
 * 只定义 [SyncTransport] 接口与本地实现，不接任何外部服务。
 * 冲突策略：按 revisedAt 取新（last-writer-wins），平局时 device 字典序小者胜，保证两端收敛。
 */

data class SyncBundle(
    val sessions: List<SessionSnapshot> = emptyList(),
    val theme: Map<String, String> = emptyMap(),
    val mirrors: List<String> = emptyList(),
    val shortcuts: Map<String, String> = emptyMap(),
    val revisedAt: Long = 0L,
    val device: String = "",
)

/** 简单可往返的字段转义（%xx），避免用户数据里的分隔符破坏行格式。 */
private fun esc(s: String): String = buildString(s.length) {
    for (byte in s.toByteArray(Charsets.UTF_8)) {
        val c = byte.toInt() and 0xff
        if (c in 0x41..0x5A || c in 0x61..0x7A || c in 0x30..0x39 ||
            c == 0x2E || c == 0x5F || c == 0x2D || c == 0x3A || c == 0x40
        ) {
            append(c.toChar())
        } else {
            append('%').append("%02x".format(c))
        }
    }
}

private fun unesc(s: String): String {
    val b = s.toByteArray(Charsets.US_ASCII)
    val out = ByteArrayOutputStreamCompat()
    var i = 0
    while (i < b.size) {
        if (b[i] == '%'.code.toByte() && i + 2 < b.size) {
            val hex = String(b, i + 1, 2, Charsets.US_ASCII)
            val v = hex.toIntOrNull(16)
            if (v != null) {
                out.add(v.toByte())
                i += 3
                continue
            }
        }
        out.add(b[i])
        i++
    }
    return String(out.toByteArray(), Charsets.UTF_8)
}

private class ByteArrayOutputStreamCompat {
    private val buf = mutableListOf<Byte>()
    fun add(b: Byte) { buf.add(b) }
    fun toByteArray(): ByteArray = ByteArray(buf.size) { buf[it] }
}

internal object BundleCodec {
    fun encode(b: SyncBundle): String = buildString {
        append("MOXSHCFG1\n")
        append("R\t").append(b.revisedAt).append('\n')
        append("D\t").append(esc(b.device)).append('\n')
        b.sessions.forEach { s ->
            append("S\t").append(s.id).append('\t').append(esc(FlatJson.obj(s.toFields()))).append('\n')
        }
        b.theme.entries.sortedBy { it.key }.forEach { (k, v) ->
            append("T\t").append(esc(k)).append('\t').append(esc(v)).append('\n')
        }
        b.mirrors.forEach { append("M\t").append(esc(it)).append('\n') }
        b.shortcuts.entries.sortedBy { it.key }.forEach { (k, v) ->
            append("K\t").append(esc(k)).append('\t').append(esc(v)).append('\n')
        }
    }

    fun decode(text: String): SyncBundle? {
        val lines = text.lines().filter { it.isNotEmpty() }
        if (lines.firstOrNull() != "MOXSHCFG1") return null
        var revised = 0L
        var device = ""
        val sessions = mutableListOf<SessionSnapshot>()
        val theme = LinkedHashMap<String, String>()
        val mirrors = mutableListOf<String>()
        val shortcuts = LinkedHashMap<String, String>()
        lines.drop(1).forEach { line ->
            val p = line.split('\t')
            when (p[0]) {
                "R" -> revised = p.getOrNull(1)?.toLongOrNull() ?: revised
                "D" -> device = p.getOrNull(1)?.let { unesc(it) } ?: ""
                "S" -> {
                    val f = FlatJson.parseObj(p.getOrNull(2)?.let { unesc(it) }.orEmpty())
                    f?.let { SessionSnapshot.fromFields(it) }?.let { sessions.add(it) }
                }
                "T" -> if (p.size >= 3) theme[unesc(p[1])] = unesc(p[2])
                "M" -> if (p.size >= 2) mirrors.add(unesc(p[1]))
                "K" -> if (p.size >= 3) shortcuts[unesc(p[1])] = unesc(p[2])
            }
        }
        return SyncBundle(sessions, theme, mirrors, shortcuts, revised, device)
    }
}

/** 同步传输接口：生产可替换为云端实现，本仓只给本地实现。 */
interface SyncTransport {
    fun push(bundle: SyncBundle): Boolean
    fun pull(): SyncBundle?
}

/** 本地实现：应用私有目录下的单文件，原子写。 */
class LocalSyncTransport(private val file: File) : SyncTransport {
    override fun push(bundle: SyncBundle): Boolean {
        return try {
            file.parentFile?.mkdirs()
            val tmp = File(file.path + ".tmp")
            tmp.writeText(BundleCodec.encode(bundle))
            if (file.exists() && !file.delete()) return false
            tmp.renameTo(file)
        } catch (_: Exception) {
            false
        }
    }

    override fun pull(): SyncBundle? =
        if (file.exists()) BundleCodec.decode(file.readText()) else null
}

/** 同步门面：合并本地与远端 bundle，冲突按 revisedAt/device 收敛。 */
class ConfigSync(
    private val transport: SyncTransport,
    private val device: String,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private var local: SyncBundle = SyncBundle(device = device)

    fun localBundle(): SyncBundle = local

    /** 更新本地待同步内容（revisedAt 自动推进）。 */
    fun update(
        sessions: List<SessionSnapshot> = local.sessions,
        theme: Map<String, String> = local.theme,
        mirrors: List<String> = local.mirrors,
        shortcuts: Map<String, String> = local.shortcuts,
    ) {
        local = local.copy(
            sessions = sessions, theme = theme, mirrors = mirrors,
            shortcuts = shortcuts, revisedAt = nowMs(), device = device,
        )
    }

    /** 与远端同步：胜者写入本地并推送到传输层，返回最终 bundle。 */
    fun sync(): SyncBundle {
        val remote = transport.pull()
        if (remote != null && remote.winsOver(local)) {
            local = remote.copy(device = device)
        } else {
            local = local.copy(revisedAt = maxOf(local.revisedAt, nowMs()))
        }
        transport.push(local)
        return local
    }

    private fun SyncBundle.winsOver(other: SyncBundle): Boolean =
        revisedAt > other.revisedAt ||
            (revisedAt == other.revisedAt && device < other.device)
}
