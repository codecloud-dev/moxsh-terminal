package com.moxsh.plugin.store

import android.content.Context
import com.moxsh.core.TerminalCore
import com.moxsh.shared.core.FabricProtocol
import org.json.JSONObject
import java.io.File

/**
 * 插件织物的真实 JNI 运行时（MFP v1）。
 *
 * 把 Rust `terminal-core/src/fabric.rs` 的 `moxsh_fabric_*` C-ABI 经 JNI 暴露给商店：
 * 外部进程（Python / Shell / Node…）由内核真正拉起、5s 握手、注册 contributes；
 * 禁用/崩溃时由内核撤销栈逆序回收。保留 id 前缀 `market.` / `kernel.` 恒不可替换。
 *
 * 与 [LocalFabricRuntime] 的差别：后者只持久化槽位记录（无子进程），用于无 native
 * 库的环境自测；本类是生产路径。构造时若 native 不可用（如单元测试桩环境），
 * [available] 为 false，调用方应回退到本地实现。
 */
class JniFabricRuntime : FabricRuntimePort {
    private val core = TerminalCore()
    private val rt = core.nativeFabricCreate()
    private val ids = mutableListOf<String>()

    /** native 运行时是否可用（句柄非 0）。 */
    val available: Boolean get() = rt != 0L

    override fun registered(): List<String> = synchronized(ids) { ids.toList() }

    override fun install(manifest: FabricPluginManifest, packageDir: File): FabricResult {
        if (!available) return FabricResult(false, "ERR_NOT_READY", "织物内核未就绪")
        // 保留槽位在 Kotlin 侧先挡一道（Rust 侧会再挡，双保险）。
        val replaced = manifest.contributes.mapNotNull { c ->
            c.replace.takeIf { it.isNotBlank() }?.let { FabricProtocol.slotKey(c.type, c.name, c.slot) }
        }
        val err = FabricProtocol.validateThirdParty(manifest.id, replaced)
        if (err.isNotEmpty()) return FabricResult(false, err, "保留槽位不可替换")

        val manifestFile = File(packageDir, "plugin.json")
        if (!manifestFile.isFile) return FabricResult(false, "ERR_BAD_MANIFEST", "缺 plugin.json")
        // 注入绝对包根：让清单里的相对 entry 解析到已安装目录（Rust resolve_entry 消费）。
        val json = try {
            val obj = JSONObject(manifestFile.readText())
            obj.put("packageRoot", packageDir.absolutePath)
            obj.toString()
        } catch (_: Exception) {
            return FabricResult(false, "ERR_BAD_MANIFEST", "plugin.json 非法")
        }

        return when (val rc = core.nativeFabricRegister(rt, json)) {
            0 -> when (val en = core.nativeFabricEnable(rt, manifest.id)) {
                0 -> {
                    synchronized(ids) { if (manifest.id !in ids) ids += manifest.id }
                    FabricResult(true, message = "已启动 ${manifest.id}（${manifest.contributes.size} 个插槽）")
                }
                else -> FabricResult(false, codeOf(en), "插件进程握手失败")
            }
            else -> FabricResult(false, codeOf(rc), "清单注册失败")
        }
    }

    override fun unregister(id: String): FabricResult {
        if (!mutable(id)) return FabricResult(false, "ERR_RESERVED_SLOT", "官方市场/内核槽位不可卸载")
        if (!available) return FabricResult(false, "ERR_NOT_READY", "织物内核未就绪")
        return when (val rc = core.nativeFabricDisable(rt, id)) {
            0 -> {
                synchronized(ids) { ids.remove(id) }
                FabricResult(true, message = "已撤销 $id 的全部 contributes")
            }
            else -> FabricResult(false, codeOf(rc), "撤销注册失败")
        }
    }

    /** 调用已启用插件的方法，返回 JSON 文本；失败返回 null。 */
    fun invoke(pluginId: String, method: String, params: String? = null): String? {
        if (!available) return null
        val out = core.nativeFabricInvoke(rt, pluginId, method, params)
        return out.takeIf { it.isNotBlank() }
    }

    /** 当前全部能力插槽的 JSON 数组文本。 */
    fun listSlots(): String = if (available) core.nativeFabricListSlots(rt) else "[]"

    /**
     * 解析插槽当前 owner：返回 `"bundle.official"`（官方默认实现）或第三方插件 id，
     * 插槽无实现返回 null。上层据此决定是走内置还是把调用转给插件。
     */
    fun resolveSlot(slotKey: String): String? {
        if (!available) return null
        return core.nativeFabricResolveSlot(rt, slotKey).takeIf { it.isNotBlank() }
    }

    /**
     * 按插槽调用当前生效 provider。官方默认返回 `{"official":true,...}`（宿主走内置），
     * 第三方替换后转发到插件进程。失败返回 null。
     */
    fun invokeSlot(slotKey: String, method: String, params: String? = null): String? {
        if (!available) return null
        return core.nativeFabricInvokeSlot(rt, slotKey, method, params).takeIf { it.isNotBlank() }
    }

    /** 释放运行时（回收全部插件子进程）；调用后本实例不可再用。 */
    fun destroy() {
        if (available) core.nativeFabricDestroy(rt)
    }

    private fun codeOf(rc: Int): String = when (rc) {
        -1 -> "ERR_RESERVED_SLOT"
        -2 -> "ERR_PERMISSION"
        -3 -> "ERR_TIMEOUT"
        -4 -> "ERR_FAULTED"
        -5 -> "ERR_BAD_MANIFEST"
        -6 -> "ERR_INVALID_ARG"
        -7 -> "ERR_NOT_FOUND"
        -99 -> "ERR_PANIC"
        else -> "ERR_UNKNOWN($rc)"
    }
}
