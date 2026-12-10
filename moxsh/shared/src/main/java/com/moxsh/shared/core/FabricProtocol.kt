package com.moxsh.shared.core

/**
 * 插件织物协议（MFP v1）的 Kotlin 侧契约校验——与 Rust `fabric.rs` 同规则。
 * 只依赖 JVM 标准库，便于脱离 Android 自测；商店 UI 用它做「官方槽位不可替换」判定。
 */
object FabricProtocol {
    /** 唯一信任锚：官方市场，UI 上不可卸载/不可替换。 */
    const val OFFICIAL_MARKET_ID = "market.official"
    /** 官方默认 bundle 的 owner：它占据的插槽是内置功能默认实现，可被替换。 */
    const val OFFICIAL_BUNDLE_OWNER = "bundle.official"

    /**
     * 协议 §5：唯一保留 id 前缀是官方市场 `market.*`。
     * dsh 式「一切皆插件」：`kernel.*` 已不再是保留前缀——内核自带功能以官方
     * 默认 bundle 的形式注册进同一插槽表，第三方可 replace 覆盖。
     */
    fun isReservedId(id: String): Boolean = id.startsWith("market.")

    /** 协议 §0/§3：仅官方市场信任锚插槽不可替换；其余（含官方 bundle）皆可替换。 */
    fun isReservedSlot(slot: String): Boolean =
        slot == "provider:$OFFICIAL_MARKET_ID" || slot.split(':').any { it == OFFICIAL_MARKET_ID }

    /** 与 Rust Contribution::slot_key 一致：ui 用 slot，其余用 name。 */
    fun slotKey(type: String, name: String, slot: String?): String =
        "$type:${if (type == "ui") (slot ?: name) else name}"

    /**
     * 第三方安装前置校验：返回空串表示允许，否则返回错误码（对齐协议 §7）。
     * [replacedTargets] 为每条 contribution 声称替换的槽位 key。
     */
    fun validateThirdParty(id: String, replacedTargets: List<String>): String =
        when {
            isReservedId(id) -> "ERR_RESERVED_SLOT"
            replacedTargets.any { isReservedSlot(it) } -> "ERR_RESERVED_SLOT"
            else -> ""
        }

    /**
     * 该条目在 UI 上是否应灰化禁用。
     * 唯一不可变的是官方市场信任锚；官方默认 bundle 的插槽虽由内核提供，
     * 但可被第三方替换，故不在不可变之列。
     */
    fun immutableSlot(id: String): Boolean = id == OFFICIAL_MARKET_ID || isReservedId(id)
}
