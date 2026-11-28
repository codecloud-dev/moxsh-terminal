package com.moxsh.cloud

/**
 * Ctrl-R 命令历史模糊搜索（文心 full1:760「命令历史 Ctrl-R 模糊搜索」）。
 *
 * 纯 Kotlin 标准库实现，零依赖、可单测。采用子序列匹配（subsequence）：
 * 查询字符按顺序出现在候选里即命中，不要求连续——这正是 fzf / 终端 Ctrl-R 的手感。
 *
 * 评分（越高越相关，确定性）：
 *  - 连续匹配段 +3/字符；非连续 +1/字符；
 *  - 匹配起点在词首（行首或空格后）+5；
 *  - 完全相等 +100；前缀匹配 +20；
 *  - 越短候选越高（轻微，避免长命令仅因字符多而刷分）。
 *
 * 返回 [Match.positions] 供 UI 高亮已匹配的字符。
 */
object FuzzyHistory {

    /** 一条命中结果：原始命令 + 得分 + 匹配到的字符下标（0 基）。 */
    data class Match(
        val value: String,
        val score: Int,
        val positions: List<Int>,
    )

    /**
     * 对单条候选做子序列匹配；不匹配返回 null。
     * 大小写不敏感；空白 query 视为不匹配（交由调用方短路）。
     */
    fun match(query: String, candidate: String): Match? {
        val q = query.lowercase()
        val c = candidate.lowercase()
        if (q.isEmpty() || c.isEmpty() || q.length > c.length) return null

        val positions = mutableListOf<Int>()
        var qi = 0
        var score = 0
        var prevMatchedIndex = -2 // 上一个匹配位置，-2 表示尚无
        for (ci in c.indices) {
            if (qi < q.length && c[ci] == q[qi]) {
                positions.add(ci)
                // 连续性加权
                score += if (ci == prevMatchedIndex + 1) 3 else 1
                // 词首加权
                if (ci == 0 || c[ci - 1] == ' ' || c[ci - 1] == '/') score += 5
                prevMatchedIndex = ci
                qi++
                if (qi == q.length) break
            }
        }
        if (qi < q.length) return null // 没匹配完整个 query

        // 整串 / 前缀奖励
        if (c == q) score += 100
        else if (c.startsWith(q)) score += 20
        // 短候选轻微加分（避免超长命令靠字符数堆分）
        score -= (candidate.length / 20).coerceAtMost(20)
        return Match(candidate, score, positions)
    }

    /**
     * 在历史列表里搜索：去重（保留最新，约定输入按时间升序故从尾遍历）、
     * 过滤命中、按得分降序、取前 [limit] 条。
     *
     * @param history 历史命令（时间升序，越靠后越新）。
     * @param query 查询串。
     * @param limit 最多返回条数。
     */
    fun search(history: List<String>, query: String, limit: Int = 20): List<Match> {
        if (query.isBlank() || limit <= 0) return emptyList()
        // 从尾到头遍历保证同一命令保留最新一次；用 LinkedHashMap 保序并覆盖。
        val newestFirst = LinkedHashMap<String, Unit>()
        for (i in history.indices.reversed()) {
            val line = history[i]
            if (line.isBlank()) continue
            newestFirst.putIfAbsent(line, Unit)
        }
        return newestFirst.keys
            .mapNotNull { match(query, it) }
            .sortedWith(compareByDescending<Match> { it.score }.thenBy { it.value.length })
            .take(limit)
    }
}
