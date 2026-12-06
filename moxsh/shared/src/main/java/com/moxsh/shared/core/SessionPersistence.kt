package com.moxsh.shared.core

import java.io.File

/**
 * 会话状态持久化与增量刷新（P0 保活与秒级恢复的本地实现）。
 *
 * 仅依赖 JVM 标准库，便于用嵌入式 Kotlin 编译器做 JVM 自测（见
 * scripts/run-core-logic-tests.sh）。文件格式为 JSONL，每行一个扁平 JSON 对象；
 * 写入走临时文件 + rename，避免进程被杀时留下半截记录。
 */

/** 扁平 JSON 编解码（只支持 string->string，够本模块持久化与主题导入用）。 */
object FlatJson {
    fun escape(s: String): String = buildString(s.length + 8) {
        for (c in s) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
        }
    }

    fun obj(fields: Map<String, String>): String =
        fields.entries.joinToString(",", "{", "}") { "\"${it.key}\":\"${escape(it.value)}\"" }

    fun parseObj(text: String): Map<String, String>? {
        val t = text.trim()
        if (t.length < 2 || t.first() != '{' || t.last() != '}') return null
        val body = t.substring(1, t.length - 1)
        val out = HashMap<String, String>()
        var i = 0

        fun skipWs() {
            while (i < body.length && body[i].isWhitespace()) i++
        }
        fun readString(): String? {
            skipWs()
            if (i >= body.length || body[i] != '"') return null
            i++
            val sb = StringBuilder()
            while (i < body.length) {
                val c = body[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= body.length) return null
                        when (body[i++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'u' -> {
                                if (i + 4 > body.length) return null
                                val hex = body.substring(i, i + 4)
                                val cp = hex.toIntOrNull(16) ?: return null
                                sb.append(cp.toChar())
                                i += 4
                            }
                            else -> return null
                        }
                    }
                    else -> sb.append(c)
                }
            }
            return null
        }

        while (i < body.length) {
            skipWs()
            if (i >= body.length) break
            val key = readString() ?: return null
            skipWs()
            if (i >= body.length || body[i] != ':') return null
            i++
            val value = readString() ?: return null
            out[key] = value
            skipWs()
            if (i >= body.length) break
            if (body[i] != ',') return null
            i++
        }
        return out
    }
}

/** 会话快照：秒级恢复时从磁盘重建的最小状态。 */
data class SessionSnapshot(
    val id: Long,
    val title: String,
    val command: String,
    val cols: Int,
    val rows: Int,
    val cwd: String = "",
    val group: String = "",
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
) {
    fun toFields(): Map<String, String> = mapOf(
        "id" to id.toString(), "title" to title, "command" to command,
        "cols" to cols.toString(), "rows" to rows.toString(), "cwd" to cwd,
        "group" to group, "createdAt" to createdAt.toString(),
        "updatedAt" to updatedAt.toString(),
    )

    companion object {
        fun fromFields(f: Map<String, String>): SessionSnapshot? {
            return try {
                SessionSnapshot(
                    id = f["id"]?.toLong() ?: return null,
                    title = f["title"] ?: return null,
                    command = f["command"] ?: return null,
                    cols = f["cols"]?.toInt() ?: return null,
                    rows = f["rows"]?.toInt() ?: return null,
                    cwd = f["cwd"] ?: "",
                    group = f["group"] ?: "",
                    createdAt = f["createdAt"]?.toLong() ?: 0L,
                    updatedAt = f["updatedAt"]?.toLong() ?: 0L,
                )
            } catch (_: NumberFormatException) {
                null
            }
        }
    }
}

/** 增量刷新结果：只把变化交给 UI，避免每次全量重绘。 */
data class SessionDelta(
    val added: List<SessionSnapshot> = emptyList(),
    val updated: List<SessionSnapshot> = emptyList(),
    val removed: List<Long> = emptyList(),
) {
    val isEmpty: Boolean get() = added.isEmpty() && updated.isEmpty() && removed.isEmpty()
}

/**
 * 会话状态本地存储。所有操作先改内存缓存再整表落盘（原子 rename），
 * [diff] / [apply] 提供增量刷新语义。
 */
class SessionStore(private val dir: File) {
    private val file get() = File(dir, "sessions.jsonl")
    private val tmp get() = File(dir, "sessions.jsonl.tmp")
    private var cache: MutableMap<Long, SessionSnapshot> = LinkedHashMap()

    init {
        reload()
    }

    fun reload(): List<SessionSnapshot> {
        val next = LinkedHashMap<Long, SessionSnapshot>()
        if (file.exists()) {
            file.readLines().forEach { line ->
                if (line.isBlank()) return@forEach
                FlatJson.parseObj(line)?.let { SessionSnapshot.fromFields(it) }?.let { next[it.id] = it }
            }
        }
        cache = next
        return snapshot()
    }

    fun snapshot(): List<SessionSnapshot> = cache.values.toList()

    fun get(id: Long): SessionSnapshot? = cache[id]

    /** 新增或更新；内容无变化时不落盘。 */
    fun upsert(s: SessionSnapshot): Boolean {
        if (cache[s.id] == s) return false
        cache[s.id] = s
        return flush()
    }

    fun remove(id: Long): Boolean {
        if (cache.remove(id) == null) return false
        return flush()
    }

    /** 计算期望状态相对当前缓存的增量（用于秒级恢复的局部刷新）。 */
    fun diff(desired: List<SessionSnapshot>): SessionDelta {
        val ids = desired.map { it.id }.toSet()
        return SessionDelta(
            added = desired.filter { it.id !in cache },
            updated = desired.filter { cache[it.id] != null && cache[it.id] != it },
            removed = cache.keys.filter { it !in ids },
        )
    }

    /** 应用增量并落盘；空增量不写盘。 */
    fun apply(delta: SessionDelta): Boolean {
        delta.removed.forEach { cache.remove(it) }
        (delta.added + delta.updated).forEach { cache[it.id] = it }
        return if (delta.isEmpty) false else flush()
    }

    private fun flush(): Boolean {
        return try {
            dir.mkdirs()
            val text = buildString {
                cache.values.forEach { append(FlatJson.obj(it.toFields())).append('\n') }
            }
            tmp.writeText(text)
            if (file.exists() && !file.delete()) return false
            tmp.renameTo(file)
        } catch (_: Exception) {
            false
        }
    }
}

/**
 * 令牌静默续期：只持有"当前令牌 + 到期时刻"，到期前 [refreshSkewMs] 内触发
 * 注入的续期回调；续期失败不抛异常，交给上层决定是否退登录。
 */
class TokenKeeper(
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val refreshSkewMs: Long = 30_000L,
) {
    @Volatile
    private var token: String = ""

    @Volatile
    private var expiresAt: Long = 0L

    fun install(newToken: String, newExpiresAt: Long) {
        token = newToken
        expiresAt = newExpiresAt
    }

    fun current(): String = token

    fun isExpired(now: Long = nowMs()): Boolean = now >= expiresAt

    /** 是否进入静默续期窗口（到期前 skew 内，且尚未过期）。 */
    fun shouldRefresh(now: Long = nowMs()): Boolean =
        token.isNotEmpty() && now in (expiresAt - refreshSkewMs) until expiresAt

    /**
     * 静默续期。返回是否拿到有效新令牌；[refresher] 返回 null/空串视为失败。
     * 续期成功后自动 install，调用方无感。
     */
    fun renew(refresher: (String) -> Pair<String, Long>?): Boolean {
        if (token.isEmpty()) return false
        val next = runCatching { refresher(token) }.getOrNull() ?: return false
        if (next.first.isEmpty()) return false
        install(next.first, next.second)
        return true
    }
}
