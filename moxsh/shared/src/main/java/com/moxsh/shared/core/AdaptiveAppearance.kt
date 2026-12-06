package com.moxsh.shared.core

import java.io.File

/**
 * 大屏/折叠屏适配、外观可分享、无障碍与国际化（P2）的核心逻辑。
 * 均为纯 JVM 数据/状态机，UI 层只需读取这些状态。
 */

/** 分栏状态：折叠/展开切换时保留会话分配与比例，保证连续。 */
data class PaneState(
    val split: Boolean = false,
    val primaryId: Long = -1L,
    val secondaryId: Long = -1L,
    val expanded: Boolean = false,
    val ratio: Float = 0.5f,
) {
    fun toFields(): Map<String, String> = mapOf(
        "split" to split.toString(), "primaryId" to primaryId.toString(),
        "secondaryId" to secondaryId.toString(), "expanded" to expanded.toString(),
        "ratio" to ratio.toString(),
    )

    companion object {
        fun fromFields(f: Map<String, String>): PaneState = try {
            PaneState(
                split = f["split"]?.toBoolean() ?: false,
                primaryId = f["primaryId"]?.toLong() ?: -1L,
                secondaryId = f["secondaryId"]?.toLong() ?: -1L,
                expanded = f["expanded"]?.toBoolean() ?: false,
                ratio = (f["ratio"]?.toFloat() ?: 0.5f).coerceIn(0.1f, 0.9f),
            )
        } catch (_: NumberFormatException) {
            PaneState()
        }
    }
}

class LayoutStore(private val file: File) {
    fun save(state: PaneState): Boolean = try {
        file.parentFile?.mkdirs()
        file.writeText(FlatJson.obj(state.toFields()) + "\n")
        true
    } catch (_: Exception) {
        false
    }

    fun load(): PaneState =
        if (file.exists()) FlatJson.parseObj(file.readText().trim())?.let { PaneState.fromFields(it) } ?: PaneState()
        else PaneState()

    /**
     * 折叠状态变化：小屏（folded）退化为单栏但记住原 secondary；
     * 重新展开时恢复分栏与比例，会话分配不丢。
     */
    fun onFoldChanged(state: PaneState, folded: Boolean): PaneState =
        if (folded) state.copy(split = false, expanded = false)
        else state.copy(split = state.secondaryId > 0, ratio = state.ratio.coerceIn(0.1f, 0.9f))
}

/** 配色方案：颜色值限定 #RRGGBB / #RRGGBBAA，键名白名单外丢弃。 */
class ThemeBundle(val colors: Map<String, String>) {
    companion object {
        private val KEY = Regex("^(background|foreground|cursor|selection|ansi[0-9]|ansi1[0-5])$")
        private val VALUE = Regex("^#(?:[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$")

        fun fromJson(text: String): ThemeBundle? {
            val fields = FlatJson.parseObj(text) ?: return null
            val clean = fields.filterKeys { KEY.matches(it) }.filterValues { VALUE.matches(it) }
            if (clean.isEmpty()) return null
            return ThemeBundle(clean)
        }
    }

    fun toJson(): String = FlatJson.obj(colors)
}

enum class FontKind { TTF, OTF }

/** 字体导入：按文件头魔数识别 TTF/OTF，不信任扩展名。 */
object FontImport {
    fun sniff(header: ByteArray): FontKind? {
        if (header.size < 4) return null
        val magic = String(header, 0, 4, Charsets.US_ASCII)
        return when (magic) {
            "OTTO" -> FontKind.OTF
            "\u0000\u0001\u0000\u0000", "true" -> FontKind.TTF
            else -> null
        }
    }

    fun isFont(header: ByteArray): Boolean = sniff(header) != null
}

/** 无障碍偏好：TalkBack 提示、降动效、高对比、语言。 */
data class AccessibilityPrefs(
    val talkBackHints: Boolean = true,
    val reducedMotion: Boolean = false,
    val highContrast: Boolean = false,
    val locale: String = "zh",
) {
    fun toFields(): Map<String, String> = mapOf(
        "talkBackHints" to talkBackHints.toString(),
        "reducedMotion" to reducedMotion.toString(),
        "highContrast" to highContrast.toString(),
        "locale" to locale,
    )

    companion object {
        fun fromFields(f: Map<String, String>): AccessibilityPrefs = AccessibilityPrefs(
            talkBackHints = f["talkBackHints"]?.toBoolean() ?: true,
            reducedMotion = f["reducedMotion"]?.toBoolean() ?: false,
            highContrast = f["highContrast"]?.toBoolean() ?: false,
            locale = if (f["locale"] == "en") "en" else "zh",
        )
    }
}

/** 中英双语：仅承载 UI 文案键，不依赖 Android Resources，便于自测。 */
object Strings {
    private const val ZH = "zh"
    private val zh = mapOf(
        "sessions" to "会话", "new_session" to "新建会话",
        "settings" to "设置", "palette" to "命令面板",
        "connect" to "连接", "disconnect" to "断开",
    )
    private val en = mapOf(
        "sessions" to "Sessions", "new_session" to "New session",
        "settings" to "Settings", "palette" to "Command palette",
        "connect" to "Connect", "disconnect" to "Disconnect",
    )

    fun get(key: String, locale: String = ZH): String =
        (if (locale == "en") en else zh)[key] ?: key

    fun supportedLocales(): List<String> = listOf(ZH, "en")
}
