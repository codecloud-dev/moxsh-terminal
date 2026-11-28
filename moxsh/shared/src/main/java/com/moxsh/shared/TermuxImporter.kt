package com.moxsh.shared

import java.io.File

/**
 * Termux 迁移导入器（文心 full3:204「一键搬配置和已装包清单」）。
 *
 * 定位：moxsh「全面兼容 Termux」的天然卖点——用户从 Termux 迁来时，
 * 把旧 `~/.termux`（配色 / 字体 / bell / 额外键）与 `$PREFIX` 的已装包清单
 * 扫出来，生成一份可预览、可确认的 [ImportPlan]，再按需应用到 MoX 环境。
 *
 * 隐私与安全：
 *  - 只读用户明确指定的源路径，不主动扫描私有目录；
 *  - 包清单只导名字，不导仓库凭据 / token；
 *  - 全程 runCatching，坏文件 / 缺文件跳过，不阻塞导入其它项。
 *
 * 可单测：所有路径均为入参 [File]，不硬编码 Android 私有目录。
 */
object TermuxImporter {

    /** 扫描结果：配置键值 + 已装包名 + 读取到的问题（供 UI 提示）。 */
    data class ImportPlan(
        /** 终端配色项（colors.properties 的 foreground/background/颜色 0-15）。 */
        val colors: Map<String, String>,
        /** 终端行为项（termux.properties 里我们支持的那几个）。 */
        val prefs: Map<String, String>,
        /** 已装包名（来自 dpkg status 或包清单文件）。 */
        val packages: List<String>,
        /** 源内容里识别到但 MoX 暂不支持的键（提示用户，不静默丢弃）。 */
        val unsupported: List<String>,
    ) {
        val isEmpty: Boolean get() = colors.isEmpty() && prefs.isEmpty() && packages.isEmpty()
    }

    /** termux.properties 里 MoX 支持的键（其余归入 unsupported 提示）。 */
    private val SUPPORTED_PREFS = setOf(
        "bell-character", "back-key", "ctrl-tap", "extra-keys",
        "use-fullscreen-workaround", "enforce-unicode", "allow-external-apps",
    )

    /** colors.properties 里我们支持的颜色键：foreground/background/cursor 与 0..15。 */
    private val COLOR_KEYS = buildSet {
        add("foreground"); add("background"); add("cursor")
        (0..15).forEach { add(it.toString()) }
    }

    /**
     * 扫描旧 Termux 目录，生成导入计划（只读，不修改任何文件）。
     *
     * @param termuxHome 旧 Termux 的 HOME（其 `.termux` 子目录存配色/属性）。
     * @param oldPrefix 旧 Termux 的 PREFIX（其 `var/lib/dpkg/status` 存包清单）。
     */
    fun scan(termuxHome: File, oldPrefix: File): ImportPlan {
        val colors = parseProperties(File(termuxHome, ".termux/colors.properties"))
            .filterKeys { it in COLOR_KEYS }
        val allPrefs = parseProperties(File(termuxHome, ".termux/termux.properties"))
        val prefs = allPrefs.filterKeys { it in SUPPORTED_PREFS }
        val unsupported = allPrefs.keys.filter { it !in SUPPORTED_PREFS }.sorted()

        val packages = readInstalledPackages(oldPrefix)
        return ImportPlan(colors, prefs, packages, unsupported)
    }

    /**
     * 应用导入计划到 MoX 环境。
     *
     * @param moxHome MoX 的 HOME（写 `.termux/colors.properties` / `termux.properties`，保持路径兼容）。
     * @param plan [scan] 得到的计划。
     * @return 实际写入的文件数（0 表示计划为空或全部写失败）。
     */
    fun apply(moxHome: File, plan: ImportPlan): Int {
        if (plan.isEmpty) return 0
        var written = 0
        if (plan.colors.isNotEmpty()) {
            val dir = File(moxHome, ".termux").also { it.mkdirs() }
            if (writeProperties(File(dir, "colors.properties"), plan.colors)) written++
        }
        if (plan.prefs.isNotEmpty()) {
            val dir = File(moxHome, ".termux").also { it.mkdirs() }
            if (writeProperties(File(dir, "termux.properties"), plan.prefs)) written++
        }
        // 包清单写成纯文本供用户/图形包管理器参考（不自动 apt install，避免网络/权限副作用）。
        if (plan.packages.isNotEmpty()) {
            val dir = File(moxHome, ".termux").also { it.mkdirs() }
            if (runCatching {
                File(dir, "migrated-packages.txt").writeText(plan.packages.joinToString("\n") + "\n")
            }.isSuccess) written++
        }
        return written
    }

    /** 从旧 PREFIX 读已装包：优先 dpkg status，回退常见清单文件。 */
    private fun readInstalledPackages(oldPrefix: File): List<String> {
        val status = File(oldPrefix, "var/lib/dpkg/status")
        val fromDpkg = runCatching {
            if (!status.isFile) emptyList()
            else status.readLines()
                .filter { it.startsWith("Package:", ignoreCase = true) }
                .mapNotNull { it.substringAfter(':', "").trim().takeIf { v -> v.isNotEmpty() } }
                .distinct()
                .sorted()
        }.getOrDefault(emptyList())
        if (fromDpkg.isNotEmpty()) return fromDpkg

        // 回退：pkg list-installed 输出格式（包名/版本），只取包名。
        val list = File(oldPrefix, "var/lib/moxsh/installed-packages.txt")
        return runCatching {
            if (!list.isFile) emptyList()
            else list.readLines().map { it.trim().substringBefore('/').substringBefore(' ') }
                .filter { it.isNotEmpty() }.distinct().sorted()
        }.getOrDefault(emptyList())
    }

    /** 解析 `key=value` 属性文件：忽略空行 / 注释 / 无等号行；value 去首尾空白。 */
    private fun parseProperties(file: File): Map<String, String> {
        if (!file.isFile) return emptyMap()
        return runCatching {
            file.readLines().mapNotNull { raw ->
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) return@mapNotNull null
                val eq = line.indexOf('=')
                if (eq <= 0) return@mapNotNull null
                line.substring(0, eq).trim() to line.substring(eq + 1).trim()
            }.toMap()
        }.getOrDefault(emptyMap())
    }

    /** 写 `key=value` 属性文件（覆盖写，值里的 = 已由解析阶段保证不出现在 key）。 */
    private fun writeProperties(file: File, map: Map<String, String>): Boolean = runCatching {
        file.writeText(map.toSortedMap().entries.joinToString("\n") { "${it.key}=${it.value}" } + "\n")
        true
    }.getOrDefault(false)
}
