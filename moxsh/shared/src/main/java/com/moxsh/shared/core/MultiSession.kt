package com.moxsh.shared.core

/**
 * 多会话管理（P1）：命名/分组、上下文独立、跨会话注入公共上下文、断线恢复历史。
 * 纯 JVM 逻辑，不持有 PTY 句柄——生命周期仍由 ExecutionEngine 管理，本类只管元数据。
 */

data class SessionMeta(
    val id: Long,
    val name: String,
    val group: String = "",
    val command: String = "",
)

class SessionRegistry(private val maxHistory: Int = 200) {
    private val metas = LinkedHashMap<Long, SessionMeta>()
    private val contexts = HashMap<Long, MutableMap<String, String>>()
    private val common = LinkedHashMap<String, String>()
    private val histories = HashMap<Long, ArrayDeque<String>>()

    fun register(id: Long, name: String, group: String = "", command: String = ""): Boolean {
        if (id <= 0 || name.isBlank() || metas.containsKey(id)) return false
        metas[id] = SessionMeta(id, name.trim(), group.trim(), command)
        contexts[id] = LinkedHashMap()
        histories[id] = ArrayDeque()
        return true
    }

    fun rename(id: Long, name: String): Boolean {
        val m = metas[id] ?: return false
        if (name.isBlank()) return false
        metas[id] = m.copy(name = name.trim())
        return true
    }

    fun moveToGroup(id: Long, group: String): Boolean {
        val m = metas[id] ?: return false
        metas[id] = m.copy(group = group.trim())
        return true
    }

    fun get(id: Long): SessionMeta? = metas[id]

    fun list(group: String? = null): List<SessionMeta> =
        metas.values.filter { group == null || it.group == group }.toList()

    fun groups(): List<String> = metas.values.map { it.group }.filter { it.isNotEmpty() }.distinct().sorted()

    /** 公共上下文：写入后对所有会话生效，会话级同名键可覆盖。 */
    fun setCommon(key: String, value: String) {
        if (key.isNotEmpty()) common[key] = value
    }

    fun removeCommon(key: String): Boolean = common.remove(key) != null

    fun commonContext(): Map<String, String> = common.toMap()

    /** 会话级上下文（仅本会话可见）。 */
    fun setContext(id: Long, key: String, value: String) {
        if (key.isEmpty()) return
        contexts.getOrPut(id) { LinkedHashMap() }[key] = value
    }

    fun context(id: Long): Map<String, String> = contexts[id]?.toMap().orEmpty()

    /** 生效上下文 = 公共上下文 + 会话级覆盖（后者优先）。 */
    fun effectiveContext(id: Long): Map<String, String> =
        (common + contexts[id].orEmpty()).toMap()

    /** 断线恢复：追加一行输出，超出上限丢弃最旧。 */
    fun appendLine(id: Long, line: String) {
        val q = histories.getOrPut(id) { ArrayDeque() }
        q.addLast(line)
        while (q.size > maxHistory) q.removeFirst()
    }

    fun history(id: Long, last: Int = 50): List<String> {
        val q = histories[id] ?: return emptyList()
        return q.takeLast(last.coerceAtLeast(0))
    }

    fun clearHistory(id: Long) {
        histories[id]?.clear()
    }

    fun remove(id: Long): Boolean {
        metas.remove(id) ?: return false
        contexts.remove(id)
        histories.remove(id)
        return true
    }
}
