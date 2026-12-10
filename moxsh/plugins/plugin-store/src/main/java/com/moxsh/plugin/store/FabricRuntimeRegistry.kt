package com.moxsh.plugin.store

import android.content.Context

/**
 * 进程唯一的插件织物运行时注册表。
 *
 * 商店 UI 与宿主能力路由器必须共享**同一个** FabricRuntime 实例——否则商店里
 * 「安装并注册」的插件，路由器却查不到 owner，替换就不会生效（旧实现的隐患）。
 *
 * 优先真 JNI（Rust 拉起外部进程）；native 不可用时退化到本地实现，此时
 * [resolveOwner] 恒返回 null，路由器安全降级为「全部走官方内置」，不崩。
 */
object FabricRuntimeRegistry {
    @Volatile
    private var runtime: FabricRuntimePort? = null

    /** 取得（或首次创建）共享运行时。 */
    fun get(context: Context): FabricRuntimePort {
        return runtime ?: synchronized(this) {
            runtime ?: (JniFabricRuntime().takeIf { it.available } ?: LocalFabricRuntime(context))
                .also { runtime = it }
        }
    }

    /** 是否已持有 JNI 真运行时（用于 UI 提示与外部插件能力是否可用）。 */
    fun isNative(): Boolean = runtime is JniFabricRuntime
}
