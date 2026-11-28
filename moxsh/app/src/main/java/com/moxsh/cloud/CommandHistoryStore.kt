package com.moxsh.cloud

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 命令历史仓库：本地历史（Ctrl-R 搜索）+ 云同步离线队列。
 *
 * 设计：
 *  - 本地历史（filesDir/command_history.jsonl）：每一次 PTY 输入都记录，
 *    与是否登录/是否开启云同步无关；上限 [MAX_LOCAL] 条，丢最旧。
 *  - 云队列（filesDir/cloud_sync_queue.jsonl）：只在「已登录 + 用户开启云同步」时入队，
 *    `{"k":<捕获时间ms>,"v":"<命令行>"}` 的 k 同时作为云端 sync_objects 的 key；
 *    上传成功后整批出队（MVP 语义：队列=未同步，云端=全量），上限 [MAX_PENDING] 条。
 *  - 两者共用过滤规则：控制序列（ESC）/空行/`exit` 不入历史；单行上限 2000 字符。
 *
 * 隐私边界：本地历史只保存在应用私有目录、不联网；云队列仅用户本人 JWT 可读写，
 * 传输走 https。敏感场景（输密码）建议用户关闭云同步开关。
 */
object CommandHistoryStore {

    private const val FILE_NAME = "cloud_sync_queue.jsonl"
    private const val LOCAL_FILE_NAME = "command_history.jsonl"
    private const val MAX_PENDING = 500
    private const val MAX_LOCAL = 1000

    /** 云端 bucket 约定（与同步端点一致）。 */
    const val BUCKET = "termux:history"

    private fun file(ctx: Context) = File(ctx.filesDir, FILE_NAME)
    private fun localFile(ctx: Context) = File(ctx.filesDir, LOCAL_FILE_NAME)

    /** 从 PTY 原始输入提取命令行：本地历史与云队列共用同一套过滤规则。 */
    private fun extractLines(data: ByteArray): List<String> {
        val text = runCatching { String(data, Charsets.UTF_8) }.getOrNull() ?: return emptyList()
        return text.split('\n').mapNotNull { raw ->
            val line = raw.trimEnd('\r').trim()
            if (line.isEmpty() || line.contains('\u001b') || line.startsWith("exit")) null
            else line.take(2000)
        }
    }

    /**
     * 本地历史落盘：不管是否开启云同步都记录，供 Ctrl-R 模糊搜索使用。
     * 写入失败静默忽略（历史不阻塞终端输入主路径）。
     */
    fun recordLocal(ctx: Context, data: ByteArray) {
        val lines = extractLines(data)
        if (lines.isEmpty()) return
        val now = System.currentTimeMillis()
        runCatching {
            localFile(ctx).appendText(
                lines.joinToString("\n") { JSONObject().put("k", now).put("v", it).toString() } + "\n"
            )
        }
        runCatching {
            val f = localFile(ctx)
            val all = f.readLines()
            val kept = all.filter { it.isNotBlank() }.takeLast(MAX_LOCAL)
            if (kept.size != all.size) f.writeText(kept.joinToString("\n") + "\n")
        }
    }

    /** 读取本地历史（时间升序）；供 Ctrl-R 与 UI 预览。 */
    fun local(ctx: Context): List<String> {
        val f = localFile(ctx)
        if (!f.exists()) return emptyList()
        return runCatching {
            f.readLines().filter { it.isNotBlank() }.mapNotNull { line ->
                runCatching { JSONObject(line).getString("v") }.getOrNull()
            }.filter { it.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    /** 合并本地历史与待同步队列（去重、保序、新值在后）。 */
    fun allHistory(ctx: Context): List<String> {
        val merged = LinkedHashMap<String, Unit>()
        local(ctx).forEach { merged[it] = Unit }
        pending(ctx).forEach { merged[it.second] = Unit }
        return merged.keys.toList()
    }

    /**
     * 从 PTY 原始输入中提取命令行并入队。
     * 规则：按 '\n' 切分，取每个完整行；丢弃空行与含 ESC（\u001b）的控制序列片段
     * （方向键/补全产生的转义串不是"命令"）；单行上限 2000 字符截断。
     */
    fun onInput(ctx: Context, data: ByteArray) {
        val lines = extractLines(data)
        if (lines.isEmpty()) return
        val now = System.currentTimeMillis()
        var dirty = false
        for (line in lines) {
            append(ctx, now, line)
            dirty = true
        }
        if (dirty) trimIfNeeded(ctx)
    }

    /** 追加一条；写入失败静默忽略（同步缓冲不阻塞终端输入路径）。 */
    private fun append(ctx: Context, ts: Long, line: String) {
        runCatching {
            val obj = JSONObject().put("k", ts).put("v", line)
            file(ctx).appendText(obj.toString() + "\n")
        }
    }

    /** 读取全部待同步条目（k 升序）。 */
    fun pending(ctx: Context): List<Pair<Long, String>> {
        val f = file(ctx)
        if (!f.exists()) return emptyList()
        return runCatching {
            f.readLines().filter { it.isNotBlank() }.mapNotNull { l ->
                runCatching {
                    val o = JSONObject(l)
                    o.getLong("k") to o.getString("v")
                }.getOrNull()
            }
        }.getOrDefault(emptyList())
    }

    /** 上传成功后丢弃队首 [count] 条（重写文件）。 */
    fun dropSynced(ctx: Context, count: Int) {
        val f = file(ctx)
        if (!f.exists() || count <= 0) return
        runCatching {
            val rest = f.readLines().filter { it.isNotBlank() }.drop(count)
            f.writeText(rest.joinToString("\n") { it } + if (rest.isEmpty()) "" else "\n")
        }
    }

    /** 超上限丢最旧。 */
    private fun trimIfNeeded(ctx: Context) {
        val f = file(ctx)
        runCatching {
            val lines = f.readLines().filter { it.isNotBlank() }
            if (lines.size > MAX_PENDING) {
                f.writeText(lines.takeLast(MAX_PENDING).joinToString("\n") { it } + "\n")
            }
        }
    }

    /** 从云端拉回的历史（k 升序去重合并用）。 */
    fun fromJson(items: JSONArray): List<Pair<Long, String>> = buildList {
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i) ?: continue
            add(o.optLong("updated_at") to (o.optString("value") ?: ""))
        }
    }.filter { it.second.isNotBlank() }
}
