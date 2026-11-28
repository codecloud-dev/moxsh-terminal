package com.moxsh.util

import android.content.Context
import android.content.pm.PackageInfo
import android.os.Build
import java.io.File

/**
 * 一键诊断反馈包：崩溃/报错时收集最小复现信息，拼成可直接粘贴的 issue 文本。
 *
 * 设计目标（单人维护最省力）：把「复现成本」压到最低——用户点一下，得到
 * 版本 / 架构 / Android 版本 / 最后 200 行输出 / 相关配置 / 可点击的仓库地址，
 * 粘到 GitHub issue 即可。全程本地生成，不联网、不上传，隐私可控。
 *
 * 用法：
 * ```
 * val text = BugReport.build(ctx, lastOutput = sessionLog, config = mapOf("shell" to "/bin/bash"))
 * // 交给分享面板 / 剪贴板（由调用方决定）
 * ```
 *
 * 隐私边界：
 *  - 默认对输出做脱敏（token / 邮箱 / 手机号 / 含 secret 的行打码）；
 *  - 只收集明确传入的字段，不主动扫描私有目录；
 *  - 生成物留给用户自行决定是否公开，库本身不外发。
 */
object BugReport {

    /** 最多保留的输出行数。 */
    private const val MAX_LINES = 200

    /** issue 模板投递地址（复用官网 /go 导航页，用户自选 GitHub/Gitee）。 */
    private const val ISSUE_NAV = "https://mox-site.pages.dev/go?r=moxsh-terminal"

    /**
     * 生成诊断报告文本。
     *
     * @param lastOutput 终端最近输出（原始文本），可为 null。
     * @param config 需要附带的相关配置键值（如 shell、font、主题）；值会脱敏。
     * @param extra 额外上下文（如崩溃栈），可为 null。
     */
    fun build(
        ctx: Context,
        lastOutput: String? = null,
        config: Map<String, String> = emptyMap(),
        extra: String? = null,
    ): String {
        val sb = StringBuilder()
        sb.appendLine("## Bug 报告 · MoX 终端")
        sb.appendLine()
        sb.appendLine("> 请补充：做了什么 → 期望 → 实际。以下信息自动生成。")
        sb.appendLine()

        sb.appendLine("### 环境")
        sb.appendLine("- 应用版本：${appVersion(ctx)} (code ${versionCode(ctx)})")
        sb.appendLine("- 设备 / 系统：${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine("- ABI：${Build.SUPPORTED_ABIS.joinToString(", ")}")
        sb.appendLine("- 架构：${System.getProperty("os.arch")}")
        sb.appendLine()

        if (config.isNotEmpty()) {
            sb.appendLine("### 相关配置")
            config.toSortedMap().forEach { (k, v) ->
                sb.appendLine("- `$k` = ${redact(v)}")
            }
            sb.appendLine()
        }

        if (!lastOutput.isNullOrEmpty()) {
            val lines = lastOutput.lineSequence().toList()
            val shown = if (lines.size > MAX_LINES) lines.takeLast(MAX_LINES) else lines
            sb.appendLine("### 最后 ${shown.size} 行输出（已脱敏）")
            sb.appendLine("```text")
            shown.forEach { sb.appendLine(redact(it)) }
            sb.appendLine("```")
            sb.appendLine()
        }

        if (!extra.isNullOrEmpty()) {
            sb.appendLine("### 额外上下文")
            sb.appendLine("```text")
            extra.lineSequence().take(MAX_LINES).forEach { sb.appendLine(redact(it)) }
            sb.appendLine("```")
            sb.appendLine()
        }

        sb.appendLine("### 提交")
        sb.appendLine("issue 仓库入口：$ISSUE_NAV")
        return sb.toString()
    }

    @Suppress("DEPRECATION")
    private fun appVersion(ctx: Context): String = try {
        val info: PackageInfo = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        info.versionName ?: "?"
    } catch (_: Exception) {
        "?"
    }

    @Suppress("DEPRECATION")
    private fun versionCode(ctx: Context): Long = try {
        val info: PackageInfo = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong()
    } catch (_: Exception) {
        -1L
    }

    /**
     * 轻量脱敏：token / 邮箱 / 手机号 / 常见 secret 赋值打码。
     * 只做保守的原地替换，不改变可读性；目的是防止用户误把密钥贴进公开 issue。
     */
    fun redact(line: String): String {
        var out = line
        // Bearer / token=xxx / api_key=xxx
        out = Regex("""(?i)(bearer\s+|token\s*[:=]\s*|api[_-]?key\s*[:=]\s*|password\s*[:=]\s*)([A-Za-z0-9._\-]{8,})""")
            .replace(out) { "${it.groupValues[1]}***REDACTED***" }
        // 邮箱
        out = Regex("""[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}""")
            .replace(out, "***@***.***")
        // 中国大陆手机号
        out = Regex("""(?<!\d)1[3-9]\d{9}(?!\d)""").replace(out, "***PHONE***")
        return out
    }
}
