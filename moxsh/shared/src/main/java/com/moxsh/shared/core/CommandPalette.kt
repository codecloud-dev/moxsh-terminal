package com.moxsh.shared.core

/**
 * 全局命令面板（P1）：对会话/发行版/命令做模糊搜索，`!` 直通 shell，
 * `/clear` 与 `/compact` 为内置动作。纯 JVM 逻辑，便于自测。
 */

enum class PaletteKind { SESSION, DISTRO, COMMAND, ACTION }

data class PaletteEntry(
    val id: String,
    val label: String,
    val kind: PaletteKind,
    val hint: String = "",
)

data class PaletteHit(val entry: PaletteEntry, val score: Int)

/** 模糊匹配：子序列命中 + 连续/词首/前缀加分，完全不匹配返回 null。 */
object Fuzzy {
    fun match(query: String, text: String): Int? {
        if (query.isEmpty()) return 0
        val q = query.trim().lowercase()
        if (q.isEmpty()) return 0
        val t = text.lowercase()
        var qi = 0
        var score = 0
        var prev = -2
        var streak = 0
        for (i in t.indices) {
            if (qi < q.length && t[i] == q[qi]) {
                score += 10
                if (prev == i - 1) {
                    streak++
                    score += 5 + streak * 2
                } else {
                    streak = 0
                }
                if (i == 0 || t[i - 1] in " /-_.") score += 8
                prev = i
                qi++
                if (qi == q.length) break
            }
        }
        if (qi < q.length) return null
        if (t.contains(q)) score += 30
        if (t.startsWith(q)) score += 20
        score -= (t.length - q.length) / 4
        return score
    }
}

sealed class PaletteAction {
    data class Passthrough(val command: String) : PaletteAction()
    data class Launch(val entry: PaletteEntry) : PaletteAction()
    data object Clear : PaletteAction()
    data object Compact : PaletteAction()
    data object None : PaletteAction()
}

/** 命令面板：维护一个可更新的目录，对外提供搜索与输入解析。 */
class CommandPalette(entries: List<PaletteEntry> = emptyList()) {
    @Volatile
    private var catalog: List<PaletteEntry> = entries.toList()

    fun update(entries: List<PaletteEntry>) {
        catalog = entries.toList()
    }

    /** 按得分降序返回至多 [limit] 条命中。 */
    fun search(query: String, limit: Int = 20): List<PaletteHit> {
        if (limit <= 0) return emptyList()
        return catalog.mapNotNull { e ->
            val base = Fuzzy.match(query, e.label) ?: Fuzzy.match(query, e.id) ?: return@mapNotNull null
            // 类别权重：会话 > 命令 > 发行版 > 动作，避免同类打平时顺序不稳定。
            val kindBonus = when (e.kind) {
                PaletteKind.SESSION -> 12
                PaletteKind.COMMAND -> 8
                PaletteKind.DISTRO -> 4
                PaletteKind.ACTION -> 0
            }
            PaletteHit(e, base + kindBonus)
        }.sortedWith(compareByDescending<PaletteHit> { it.score }.thenBy { it.entry.id })
            .take(limit)
    }

    /**
     * 解析一次面板输入：
     * - `!cmd` → 直通 shell（去掉前导 !）
     * - `/clear` `/compact` → 内置动作
     * - 其它 → 精确 id/label 优先，否则取模糊搜索第一名
     */
    fun resolve(input: String): PaletteAction {
        val s = input.trim()
        if (s.isEmpty()) return PaletteAction.None
        if (s.startsWith("!")) {
            val cmd = s.removePrefix("!").trim()
            return if (cmd.isEmpty()) PaletteAction.None else PaletteAction.Passthrough(cmd)
        }
        when (s.lowercase()) {
            "/clear" -> return PaletteAction.Clear
            "/compact" -> return PaletteAction.Compact
        }
        catalog.firstOrNull { it.id.equals(s, true) || it.label.equals(s, true) }
            ?.let { return PaletteAction.Launch(it) }
        return search(s, 1).firstOrNull()?.entry?.let { PaletteAction.Launch(it) }
            ?: PaletteAction.None
    }
}
