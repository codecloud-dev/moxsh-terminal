package com.moxsh.ui.terminal

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.moxsh.shared.ExecutionEngine
import com.moxsh.ui.component.GlassSurface
import com.moxsh.ui.component.GlassTokens
import kotlinx.coroutines.delay
import org.json.JSONArray
import java.io.File

/** asciinema v2 `.cast` 的端侧回放（零依赖解析 + 时间轴注入屏幕）。 */
object CastReplay {
    data class Event(val time: Double, val kind: Char, val data: String)

    /** 容错解析：坏行跳过；只认 v2 的 `[t,"o"|"i"|"r", data]`。 */
    fun parse(text: String): List<Event> = buildList {
        text.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith('[') }
            .forEach { line ->
                runCatching {
                    val arr = JSONArray(line)
                    if (arr.length() < 3) return@runCatching
                    val t = arr.getDouble(0)
                    val kind = arr.getString(1).firstOrNull() ?: return@runCatching
                    val data = arr.getString(2)
                    add(Event(t, kind, data))
                }
            }
    }.sortedBy { it.time }

    /**
     * 按原始时间轴回放：只把 `o` 输出事件注入屏幕；`i` 不写回 PTY（避免污染 shell），
     * `r` 仅通过回调上报，不真的 resize 当前会话。
     */
    suspend fun play(
        sessionId: Long,
        events: List<Event>,
        onEvent: (Event) -> Unit = {},
    ) {
        var last = 0.0
        for (event in events) {
            val wait = ((event.time - last) * 1000).toLong().coerceAtLeast(0)
            if (wait > 0) delay(wait)
            when (event.kind) {
                'o' -> ExecutionEngine.injectOutput(
                    sessionId,
                    event.data.toByteArray(Charsets.UTF_8),
                )
                else -> Unit
            }
            last = event.time
            onEvent(event)
        }
    }
}

/** 选择本地录制的对话框：列出应用外部文档目录下的 `.cast` 文件。 */
@Composable
fun CastReplayDialog(
    files: List<File>,
    onReplay: (File) -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        GlassSurface(Modifier.fillMaxWidth().padding(16.dp)) {
            Text("选择要回放的录制", color = GlassTokens.onGlass, fontSize = 16.sp)
            Spacer(Modifier.height(8.dp))
            if (files.isEmpty()) {
                Text(
                    "还没有录制。点终端标签栏的 ⏺ 开始录一段。",
                    color = GlassTokens.onGlassDim,
                    fontSize = 12.sp,
                )
            } else {
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(files) { file ->
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clickable { onReplay(file) }
                                .padding(vertical = 8.dp),
                        ) {
                            Text(file.name, color = GlassTokens.onGlass, fontSize = 13.sp)
                            Text(
                                "${file.length() / 1024} KiB",
                                color = GlassTokens.onGlassDim,
                                fontSize = 11.sp,
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "回放只渲染输出，不会向 shell 重发输入。",
                color = GlassTokens.onGlassDim,
                fontSize = 11.sp,
            )
        }
    }
}
