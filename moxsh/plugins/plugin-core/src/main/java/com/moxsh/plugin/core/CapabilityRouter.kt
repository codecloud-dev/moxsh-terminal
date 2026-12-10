package com.moxsh.plugin.core

import org.json.JSONObject

/**
 * 能力路由器（MFP v1 的 Consumer 角色）——「一切听插件」的宿主侧落地。
 *
 * dsh 把能力拆成 Service Definition / Provider / Consumer 三角色：上层只依赖稳定的
 * 插槽 key（如 `command:clear`、`renderer:gpu`、`theme:glass`、`session-backend:ssh`），
 * 不关心背后是官方默认 bundle 还是某个第三方插件。本类就是那个「只认插槽 key」的
 * Consumer：
 *
 * - 插槽当前由 [OFFICIAL_BUNDLE_OWNER] 占据 → [Route.Official]，宿主走内置实现；
 * - 已被第三方插件 replace → [Route.Plugin]，宿主把调用转给该插件进程；
 * - 无实现 → [Route.None]，上层可降级或提示不可用。
 *
 * 路由表可由宿主注入一个「owner 解析器」（通常桥接到 JniFabricRuntime.resolveSlot），
 * 从而在 null（native 不可用）时安全降级为全部走官方实现，不崩、不空转。
 */
class CapabilityRouter(
    private val resolveOwner: (slotKey: String) -> String? = { null },
    private val pluginInvoke: (pluginId: String, method: String, params: String?) -> String? = { _, _, _ -> null },
) {
    companion object {
        const val OFFICIAL_BUNDLE_OWNER = "bundle.official"
    }

    /** 路由结果：官方默认 / 第三方插件 / 无实现。 */
    sealed class Route {
        data class Official(val slotKey: String) : Route()
        data class Plugin(val slotKey: String, val pluginId: String) : Route()
        data class None(val slotKey: String) : Route()
    }

    /** 解析插槽当前由谁提供。 */
    fun route(slotKey: String): Route = when (val owner = resolveOwner(slotKey)) {
        OFFICIAL_BUNDLE_OWNER -> Route.Official(slotKey)
        null, "" -> Route.None(slotKey)
        else -> Route.Plugin(slotKey, owner)
    }

    /** 该能力是否已被第三方替换（UI 用来显示「已由 X 提供」）。 */
    fun isOverridden(slotKey: String): Boolean = route(slotKey) is Route.Plugin

    /**
     * 调用能力：官方默认返回 null（表示宿主走内置）；第三方插件则转发调用并返回其 JSON 结果。
     * 这样上层一处调用即可覆盖「官方/第三方」两种情况。
     */
    fun call(slotKey: String, method: String, paramsJson: String? = null): String? =
        when (val r = route(slotKey)) {
            is Route.Official -> null // 官方实现内置于宿主，无需跨进程
            is Route.None -> null
            is Route.Plugin -> pluginInvoke(r.pluginId, method, paramsJson)
        }

    /** 供调试/设置页展示的路由快照。 */
    fun snapshot(slotKeys: List<String>): JSONObject {
        val out = JSONObject()
        slotKeys.forEach { key ->
            out.put(
                key,
                when (val r = route(key)) {
                    is Route.Official -> "official"
                    is Route.Plugin -> "plugin:${r.pluginId}"
                    is Route.None -> "none"
                },
            )
        }
        return out
    }
}
