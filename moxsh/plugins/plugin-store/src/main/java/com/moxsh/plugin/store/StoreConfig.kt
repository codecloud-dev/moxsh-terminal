package com.moxsh.plugin.store

/**
 * 商店云源入口配置。默认使用公开域名，本地开发可通过 MOX_STORE_BASE_URL 覆盖。
 */
object StoreConfig {
    const val DEFAULT_BASE_URL = "https://store.moxsh.app/v1"

    /** 去掉尾部斜杠，避免拼接出双斜杠路径；空值回退默认地址。 */
    fun normalizeBaseUrl(value: String?): String =
        (value?.trim().takeUnless { it.isNullOrEmpty() } ?: DEFAULT_BASE_URL).trimEnd('/')
}
