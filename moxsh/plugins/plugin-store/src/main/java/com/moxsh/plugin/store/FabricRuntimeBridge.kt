package com.moxsh.plugin.store

import android.content.Context
import com.moxsh.shared.core.FabricProtocol
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 商店 → 插件织物运行时的 Kotlin 侧接口约定（MFP v1）。
 *
 * 本文件给出稳定接口 + 本地假实现。生产路径见 [JniFabricRuntime]（真实 Rust
 * FabricRuntime 经 `moxsh_fabric_*` JNI 拉起外部子进程）；native 不可用时回退到
 * [LocalFabricRuntime]。本接口本身不声明 native 方法，保持可测试与可替换。
 */
interface FabricRuntimePort {
    /** 已注册插件 id（按注册顺序）。 */
    fun registered(): List<String>

    /** 安装并注册；manifest 必填 runtime/entry/contributes 按协议 §5 校验。 */
    fun install(manifest: FabricPluginManifest, packageDir: File): FabricResult

    /** 卸载/撤销注册；官方市场保留槽位一律拒绝。 */
    fun unregister(id: String): FabricResult

    /** 是否可卸载/可替换（market.official 恒 false）。 */
    fun mutable(id: String): Boolean = !FabricProtocol.immutableSlot(id)
}

data class FabricResult(val ok: Boolean, val code: String = "", val message: String = "")

/** 一条 contribution 的 UI 展示模型（字段对齐协议 §3/§6）。 */
data class FabricContribution(
    val type: String,
    val name: String,
    val title: String = "",
    val slot: String = "",
    val replace: String = "",
) {
    val display: String
        get() = buildString {
            append(type).append(':').append(if (type == "ui") slot.ifBlank { name } else name)
            if (title.isNotBlank()) append(" · ").append(title)
            if (replace.isNotBlank()) append(" · 替换 ").append(replace)
        }
}

/** plugin.json（v2）展示模型。 */
data class FabricPluginManifest(
    val id: String,
    val name: String,
    val version: String,
    val runtime: String,
    val entry: String,
    val contributes: List<FabricContribution>,
    val replaceable: Boolean,
    val permissions: List<String>,
    val schemaVersion: String,
)

object FabricManifestParser {
    /** 解析 plugin.json；失败返回 null（UI 明确提示清单非法，不静默安装）。 */
    fun parse(text: String): FabricPluginManifest? {
        return try {
            val o = JSONObject(text)
            val id = o.optString("id", "")
            val name = o.optString("name", "")
            val version = o.optString("version", "")
            if (id.isBlank() || name.isBlank() || version.isBlank()) return null
            val contributes = mutableListOf<FabricContribution>()
            val arr = o.optJSONArray("contributes")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val c = arr.optJSONObject(i) ?: continue
                    val type = c.optString("type", "")
                    val slot = c.optString("slot", "")
                    val cname = c.optString("name", "").ifBlank { slot }
                    if (type.isBlank() || cname.isBlank()) continue
                    val replace = when (val r = c.opt("replace")) {
                        is Boolean -> if (r) "同名实现" else ""
                        is String -> r
                        else -> ""
                    }
                    contributes += FabricContribution(type, cname, c.optString("title", ""), slot, replace)
                }
            }
            FabricPluginManifest(
                id = id, name = name, version = version,
                runtime = o.optString("runtime", ""), entry = o.optString("entry", ""),
                contributes = contributes,
                replaceable = o.optBoolean("replaceable", true),
                permissions = o.optJSONArray("permissions")?.let { pa ->
                    (0 until pa.length()).mapNotNull { pa.optString(it, "").takeIf { s -> s.isNotBlank() } }
                }.orEmpty(),
                schemaVersion = o.optString("schemaVersion", ""),
            )
        } catch (_: Exception) {
            null
        }
    }

    /** 从已安装包目录读 plugin.json（v2 清单）；无清单返回 null（v1 插件按旧路径）。 */
    fun fromPackageDir(dir: File): FabricPluginManifest? {
        val f = File(dir, "plugin.json")
        return if (f.isFile) parse(f.readText()) else null
    }
}

/**
 * 本地回退实现：只做「注册槽位」与「可逆撤销」的语义模拟，不启动子进程。
 * 生产路径是 [JniFabricRuntime]（真拉起外部插件）；仅当 native 库不可用时
 * （如纯 JVM 单测）回退到这里，保证商店 UI 仍可点、可验证。
 *
 * 协议铁律在此层强制：market.* / kernel.* 保留 id 不可注册，
 * 对 market.official 的 unregister/replace 返回 ERR_RESERVED_SLOT。
 */
class LocalFabricRuntime(private val context: Context) : FabricRuntimePort {
    private val prefs = context.getSharedPreferences("moxsh_fabric", Context.MODE_PRIVATE)
    private val registeredIdsKey = "registered_ids"

    override fun registered(): List<String> =
        prefs.getString(registeredIdsKey, "").orEmpty()
            .split('\n').filter { it.isNotBlank() }

    override fun install(manifest: FabricPluginManifest, packageDir: File): FabricResult {
        val replaced = manifest.contributes.mapNotNull { c ->
            c.replace.takeIf { it.isNotBlank() }?.let { FabricProtocol.slotKey(c.type, c.name, c.slot) }
        }
        val err = FabricProtocol.validateThirdParty(manifest.id, replaced)
        if (err.isNotEmpty()) return FabricResult(false, err, "保留槽位不可替换")
        if (manifest.runtime.isBlank() || manifest.entry.isBlank()) {
            return FabricResult(false, "ERR_BAD_MANIFEST", "外部语言插件必须声明 runtime 与 entry")
        }
        if (manifest.contributes.isEmpty()) {
            return FabricResult(false, "ERR_BAD_MANIFEST", "contributes 不能为空")
        }
        val entry = File(packageDir, manifest.entry)
        if (!entry.isFile) {
            return FabricResult(false, "ERR_BAD_MANIFEST", "入口文件不存在：${manifest.entry}")
        }
        val ids = registered().toMutableList()
        if (manifest.id in ids) {
            return FabricResult(false, "ERR_ALREADY", "插件已注册：${manifest.id}")
        }
        ids += manifest.id
        // 本地回退：仅持久化槽位记录。真实进程/撤销栈由 JniFabricRuntime 承担。
        prefs.edit().putString(registeredIdsKey, ids.joinToString("\n")).apply()
        return FabricResult(true, "", "已注册 ${manifest.id}（${manifest.contributes.size} 个能力插槽）")
    }

    override fun unregister(id: String): FabricResult {
        if (!mutable(id)) return FabricResult(false, "ERR_RESERVED_SLOT", "官方市场/内核槽位不可卸载")
        val ids = registered().toMutableList()
        if (id !in ids) return FabricResult(false, "ERR_NOT_FOUND", "插件未注册：$id")
        ids.remove(id)
        // 本地回退：仅移除槽位记录。真实逆序撤销由 JniFabricRuntime 承担。
        prefs.edit().putString(registeredIdsKey, ids.joinToString("\n")).apply()
        return FabricResult(true, "", "已撤销 $id 的全部 contributes")
    }
}
