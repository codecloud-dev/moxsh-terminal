package com.moxsh.ui.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.util.Base64
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moxsh.cloud.CommandHistoryStore
import com.moxsh.core.TerminalCore
import com.moxsh.shared.ExecutionEngine
import com.moxsh.ui.component.ClearContentSurface
import java.nio.ByteBuffer
import java.nio.ByteOrder

// ---------------------------------------------------------------------------
// 跨语言单元格契约（对齐 terminal-core TerminalCore.CELL_SIZE = 16，小端）：
//   offset 0 : code  u32 —— Unicode 码点；0 表示空格/宽字符 continuation（不绘制）
//   offset 4 : fg    u32 —— 前景色编码（见 cellColor：0=默认，1..255=色板，其余=ARGB 直读）
//   offset 8 : bg    u32 —— 背景色编码（0=默认透明，透出玻璃底色）
//   offset 12: attrs u16 —— 位标志：bit0 bold / bit1 italic / bit2 underline / bit3 inverse
//   offset 14: （2 字节对齐填充）
// ---------------------------------------------------------------------------

private const val ATTR_BOLD = 0x0001
private const val ATTR_ITALIC = 0x0002
private const val ATTR_UNDERLINE = 0x0004
private const val ATTR_INVERSE = 0x0008

/** 默认前景（近白）；0 号前景色时使用。toInt() 非编译期常量，故 val。 */
private val DEFAULT_FG = 0xFFE8ECEE.toInt()

/** 默认背景（透明）；0 号背景色时不填充矩形，让玻璃底色透出。 */
private const val DEFAULT_BG = 0x00000000

/** 捏合缩放的字号上下限（sp）。 */
private const val FONT_MIN = 8f
private const val FONT_MAX = 32f

/**
 * IME 哨兵字符（零宽空格）：受控输入框永远保持 1 个字符在末尾，
 * 使退格总能"删掉"它并触发 onValueChange（否则空文本时 IME 退格不会回调）。
 */
private const val IME_SENTINEL = "\u200b"

/** ANSI 1..15 基础色板（1=黑；0 保留为"默认色"哨兵，故整体偏移 1 位，共 15 项）。 */
private val ANSI16 = intArrayOf(
    0xFF2E3436.toInt(), // 1  black
    0xFFCC0000.toInt(), // 2  red
    0xFF4E9A06.toInt(), // 3  green
    0xFFC4A000.toInt(), // 4  yellow
    0xFF3465A4.toInt(), // 5  blue
    0xFF75507B.toInt(), // 6  magenta
    0xFF06989A.toInt(), // 7  cyan
    0xFFD3D7CF.toInt(), // 8  white
    0xFF555753.toInt(), // 9  bright black
    0xFFEF2929.toInt(), // 10 bright red
    0xFF8AE234.toInt(), // 11 bright green
    0xFFFCE94F.toInt(), // 12 bright yellow
    0xFF729FCF.toInt(), // 13 bright blue
    0xFFAD7FA8.toInt(), // 14 bright magenta
    0xFF34E2E2.toInt(), // 15 bright cyan
)

/** 6x6x6 色立方的灰阶档位（xterm 标准）。 */
private val CUBE_LEVELS = intArrayOf(0, 95, 135, 175, 215, 255)

/**
 * 解析内核颜色编码为 ARGB Int。
 * 约定：0 = 默认色（返回 null，由调用方用默认色兜底）；
 *       1..15 = 基础 16 色；16..231 = 6x6x6 色立方；232..255 = 灰阶；
 *       其余（>255）按 0xAARRGGBB/0xRRGGBB 直读。
 */
private fun cellColor(v: Int): Int? = when {
    v <= 0 -> null
    v <= 15 -> ANSI16[v - 1]
    v <= 231 -> {
        val n = v - 16
        val r = CUBE_LEVELS[n / 36]
        val g = CUBE_LEVELS[(n % 36) / 6]
        val b = CUBE_LEVELS[n % 6]
        0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
    }
    v <= 255 -> {
        val g = 8 + (v - 232) * 10
        0xFF000000.toInt() or (g shl 16) or (g shl 8) or g
    }
    else -> v // 内核直接写 ARGB 的高位编码
}

/** 把字符串写入会话 PTY（UTF-8）。空串与无效会话静默忽略。 */
internal fun sendToSession(sessionId: Long, s: String) {
    if (sessionId <= 0L || s.isEmpty()) return
    ExecutionEngine.write(sessionId, s.toByteArray(Charsets.UTF_8))
}

/**
 * 取走内核从 PTY 输出里解码出的鼠标上报事件（App 侧消费点）。
 *
 * 内核只负责把 SGR 1006 上报序列解码成事件并入队，不解释语义；这些事件是
 * 「程序侧发来的鼠标反馈」，不能再编码回 PTY（否则形成回环）。App 在每次
 * 输入事件处理前 drain 一次，避免有界队列积压丢旧事件。返回列表供 UI 做
 * 光标/选择反馈，当前只保留最后已知坐标，纯函数便于单测。
 */
internal fun drainMouseEventsForApp(sessionId: Long): List<TerminalCore.MouseEvent> {
    if (sessionId <= 0L) return emptyList()
    val drained = mutableListOf<TerminalCore.MouseEvent>()
    while (true) {
        drained += ExecutionEngine.takeMouseEvent(sessionId) ?: break
    }
    return drained
}

/**
 * 取走内核从 OSC 52 请求捕获的剪贴板内容（`52;c;<base64>` 的 base64 原文），
 * 解码后写入系统剪贴板——这是该通路在 App 侧的真实消费点。
 *
 * 内核只负责解析并入单槽、`take` 后清空；与鼠标上报同层处理，每帧 drain 一次，
 * 避免新内容被旧内容覆盖。解码失败 / 无系统服务一律静默忽略，不影响输入主路径。
 *
 * @return 是否确实写入了系统剪贴板。
 */
internal fun drainClipboardForApp(sessionId: Long, context: Context): Boolean {
    if (sessionId <= 0L) return false
    val payload = ExecutionEngine.takeClipboard(sessionId) ?: return false
    val text = runCatching {
        String(Base64.decode(payload, Base64.NO_WRAP), Charsets.UTF_8)
    }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return false
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        ?: return false
    manager.setPrimaryClip(ClipData.newPlainText("moxsh-osc52", text))
    return true
}

/** OSC 133 标记的可读标签（A/B/C/D 语义见 session.rs::mark_shell）。 */
private fun shellMarkLabel(kind: Char): String = when (kind) {
    'A' -> "提示符"
    'B' -> "命令开始"
    'C' -> "输出开始"
    'D' -> "命令完成"
    else -> "标记 $kind"
}

/** App 侧消费鼠标上报后的状态：最后已知坐标，供 UI 光标反馈使用。 */
internal data class AppMouseState(val col: Int, val row: Int)

internal fun appStateFromMouse(events: List<TerminalCore.MouseEvent>): AppMouseState? =
    events.lastOrNull()?.let { AppMouseState(it.col, it.row) }

// 鼠标修饰键 SGR 编码位（xterm）：Shift=1 Meta(Alt)=2 Ctrl=4，再加 8 表示拖动。
private const val MOUSE_MOD_SHIFT = 1
private const val MOUSE_MOD_ALT = 2
private const val MOUSE_MOD_CTRL = 4

/**
 * SGR 1006 鼠标事件编码（纯函数，可单测）：`ESC [ < Cb ; Cx ; Cy M/m`。
 *
 * @param button 0=左键 1=中键 2=右键。
 * @param col 1 基列号（xterm 约定）；@param row 1 基行号。
 * @param press true=按下(M) / false=释放(m)。
 * @param shift/alt/ctrl 修饰键。
 */
internal fun sgrMouse(button: Int, col: Int, row: Int, press: Boolean,
                      shift: Boolean = false, alt: Boolean = false, ctrl: Boolean = false): String {
    var cb = button
    if (shift) cb += MOUSE_MOD_SHIFT
    if (alt) cb += MOUSE_MOD_ALT
    if (ctrl) cb += MOUSE_MOD_CTRL
    val c = col.coerceAtLeast(1)
    val r = row.coerceAtLeast(1)
    return "\u001b[<$cb;${c};${r}${if (press) 'M' else 'm'}"
}

/** OSC 8 链接只放行常见安全 scheme，避免终端输出诱导打开 `file:` / 自定义敏感协议。 */
private fun safeLinkScheme(uri: String): Boolean = when (uri.substringBefore(':', "").lowercase()) {
    "http", "https", "mailto", "tel" -> true
    else -> false
}

/**
 * 终端渲染屏（app 侧真实终端）。
 *
 * 职责：
 *  1. 渲染：由视图尺寸与字号换算 cols/rows，经 [ExecutionEngine.copyCells] 复制可见区
 *     （含滚动历史），Compose Canvas 逐格绘制（小端 16 字节 Cell 解析）。
 *  2. 滚动：纵向手势映射 startRow = totalRows - visibleRows - scrollOffset；
 *     新输出到来时若 scrollOffset=0 自动贴底跟随，回看历史时视口冻结。
 *  3. 尺寸联动：cols/rows 变化（含捏合字号）自动 [ExecutionEngine.resize]。
 *  4. 输入：隐藏受控输入框捕获软键盘（哨兵机制保证退格可达），
 *     物理键盘走 onPreviewKeyEvent，均转 VT 序列经 [ExecutionEngine.write] 写入。
 *  5. 修饰键：Ctrl/Alt 由底部 ExtraKeys 玻璃栏切换态，作用于下一个字符后回调复位。
 *
 * 会话生命周期：会话创建与 startPump 由上层（MainActivity）持有，
 * 本组件只做 resize 联动与渲染，避免标签切换时重复创建/销毁会话。
 *
 * @param sessionId ExecutionEngine 会话句柄（>0 有效）。
 * @param tick      泵重绘信号：泵循环每读到新输出即自增，驱动本 Canvas 失效重绘。
 * @param fontSizeSp 当前字号（sp），捏合缩放时回调 [onFontSizeChange]。
 * @param ctrlActive/altActive ExtraKeys 修饰态。
 * @param onModifiersConsumed 修饰键被实际消耗（作用于某字符）后回调，参数为 (消耗了Ctrl, 消耗了Alt)。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TerminalScreen(
    sessionId: Long,
    tick: Long,
    fontSizeSp: Float,
    onFontSizeChange: (Float) -> Unit,
    ctrlActive: Boolean,
    altActive: Boolean,
    onModifiersConsumed: (usedCtrl: Boolean, usedAlt: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val ctx = LocalContext.current
    val fontSizePx = with(density) { fontSizeSp.sp.toPx() }

    // Ctrl-R 历史面板（打开时冻结终端输入，选中命令回填 PTY）。
    var historyOpen by remember { mutableStateOf(false) }

    // OSC 133 分段标记：按帧读取内核累计的标记，供「点标记跳到对应绝对行」导航。
    var shellMarks by remember { mutableStateOf(emptyList<TerminalCore.ShellMark>()) }
    var markNavOpen by remember { mutableStateOf(false) }

    // 等宽 Paint：cell 尺寸由真实字形 advance/fontSpacing 测量，保证 cols/rows 与绘制一致
    val paint = remember(fontSizePx) {
        Paint().apply {
            typeface = Typeface.MONOSPACE
            textSize = fontSizePx
            isAntiAlias = true
        }
    }
    val cellW = remember(fontSizePx) { paint.measureText("W") }
    val cellH = remember(fontSizePx) { paint.fontSpacing }

    // 视图像素尺寸 -> 终端网格
    var viewW by remember { mutableStateOf(0) }
    var viewH by remember { mutableStateOf(0) }
    val cols = if (cellW > 0f && viewW > 0) (viewW / cellW).toInt().coerceIn(2, 500) else 0
    val rows = if (cellH > 0f && viewH > 0) (viewH / cellH).toInt().coerceIn(2, 200) else 0

    // 网格变化（布局完成/旋转/捏合字号）同步内核窗口尺寸（触发 SIGWINCH）
    LaunchedEffect(sessionId, cols, rows) {
        if (sessionId > 0L && cols > 0 && rows > 0) {
            ExecutionEngine.resize(sessionId, cols, rows)
        }
    }

    // OSC 52 剪贴板 / OSC 133 标记：App 侧消费点（与鼠标 drain 同层）。
    LaunchedEffect(sessionId, tick) {
        if (sessionId <= 0L) return@LaunchedEffect
        drainClipboardForApp(sessionId, ctx)
    }
    // shell 标记是随会话增长的累计数组；每帧拉全量会在主线程产生 N+1 次 JNI 调用，
    // 按 15 帧（约 120ms）节流一次，导航面板响应仍足够快。
    LaunchedEffect(sessionId, tick / 15L) {
        if (sessionId <= 0L) return@LaunchedEffect
        shellMarks = ExecutionEngine.shellMarks(sessionId)
    }

    // 回滚偏移：0 = 贴底（跟随最新输出），>0 = 回看历史（历史冻结视口）
    var scrollOffset by remember { mutableStateOf(0) }

    // 可见区单元格缓冲：rows 行 * cols 列 * 16 字节（CELL_SIZE）
    val buf = remember(cols, rows) {
        if (cols > 0 && rows > 0) ByteArray(rows * cols * TerminalCore.CELL_SIZE) else ByteArray(0)
    }

    // ---- 输入管线 ----------------------------------------------------------
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    var ime by remember {
        mutableStateOf(TextFieldValue(text = IME_SENTINEL, selection = TextRange(IME_SENTINEL.length)))
    }

    /** 发送一个字符：应用 Ctrl/Alt 修饰态，生效后回调复位。 */
    fun sendChar(ch: Char) {
        when {
            // Ctrl-R：本地命令历史模糊搜索（ExtraKeys 的 Ctrl 修饰路径）
            ctrlActive && ch.equals('r', ignoreCase = true) -> {
                historyOpen = true
                onModifiersConsumed(true, false)
            }
            // 回车统一映射 CR（VT 语义）
            ch == '\n' || ch == '\r' -> sendToSession(sessionId, "\r")
            // Ctrl 修饰：字符与 0x1f 位与得控制码（Ctrl+C=0x03 等）
            ctrlActive && ch.code in 0x20..0x7E -> {
                sendToSession(sessionId, (ch.code and 0x1f).toChar().toString())
                onModifiersConsumed(true, false)
            }
            // Alt 修饰：ESC 前缀（Meta 语义）
            altActive -> {
                sendToSession(sessionId, "\u001b" + ch)
                onModifiersConsumed(false, true)
            }
            else -> sendToSession(sessionId, ch.toString())
        }
    }

    // 手势闭包里读到的最新字号（pointerInput 闭包随 fontSizeSp 变化用最新值）
    val currentFontSize by rememberUpdatedState(fontSizeSp)
    // 修饰键闭包读最新态（mouse 编码需带 Ctrl/Alt 位）
    val currentCtrl by rememberUpdatedState(ctrlActive)
    val currentAlt by rememberUpdatedState(altActive)

    // 内容层：终端正文必须 100% 清晰可读——用完全不透明的 ClearContentSurface，
    // 禁止玻璃、禁止顶部高光/移动光泽盖住文字（WWDC25：玻璃只进导航/悬浮层）。
    ClearContentSurface(modifier) {
        Box(
            Modifier
                .fillMaxSize()
                .onSizeChanged { viewW = it.width; viewH = it.height }
                // 双指捏合调字号；单指拖动/双指平移做回滚（pan.y>0 下滑看历史）
                .pointerInput(cellH, fontSizeSp) {
                    // 回调签名：(centroid, pan, zoom, rotation)
                    detectTransformGestures { _, pan, zoom, _ ->
                        if (zoom != 1f) {
                            val next = (currentFontSize * zoom).coerceIn(FONT_MIN, FONT_MAX)
                            if (next != currentFontSize) onFontSizeChange(next)
                        }
                        if (cellH > 0f && pan.y != 0f) {
                            scrollOffset += (pan.y / cellH).toInt()
                        }
                    }
                }
                // 点按：程序开启鼠标上报(?1000)时按 SGR 1006 编码点击发回 PTY；
                //       否则抓焦点并拉起软键盘（普通终端文本输入）。
                .pointerInput(sessionId, cellW, cellH) {
                    detectTapGestures { off ->
                        if (sessionId <= 0L || cellW <= 0f || cellH <= 0f) return@detectTapGestures
                        // App 侧消费内核已解码的鼠标上报（程序反馈），不回送 PTY、防队列积压。
                        drainMouseEventsForApp(sessionId)
                        val visCol = (off.x / cellW).toInt()
                        val visRow = (off.y / cellH).toInt()
                        // 与 Canvas 绘制使用同一套映射：绝对行 = startRow + 可见行号。
                        val total = ExecutionEngine.totalRows(sessionId)
                        val maxOffset = (total - rows).coerceAtLeast(0)
                        val startRow = (total - rows - scrollOffset.coerceIn(0, maxOffset)).coerceAtLeast(0)
                        val link = ExecutionEngine.hyperlinkAt(sessionId, startRow + visRow, visCol)
                        when {
                            // OSC 8 超链接优先于鼠标模式（现代终端的点击语义）。
                            link != null && safeLinkScheme(link) -> runCatching {
                                ctx.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(link))
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                            ExecutionEngine.wantsMouse(sessionId) -> {
                                // 视口像素 → 1 基行列（与渲染映射一致：可见区第一行=1）
                                val col = visCol + 1
                                val row = visRow + 1
                                val seq = sgrMouse(
                                    button = 0, col = col, row = row, press = true,
                                    alt = currentAlt, ctrl = currentCtrl,
                                ) + sgrMouse(
                                    button = 0, col = col, row = row, press = false,
                                    alt = currentAlt, ctrl = currentCtrl,
                                )
                                sendToSession(sessionId, seq)
                                // 鼠标模式多半是 vim/htop 等全屏程序，不弹软键盘。
                            }
                            else -> {
                                focusRequester.requestFocus()
                                keyboard?.show()
                            }
                        }
                    }
                }
                // 物理键盘：终端语义拦截（方向键/退格/回车/Tab/ESC 转 VT 序列）
                .onPreviewKeyEvent { ev ->
                    if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (ev.key) {
                        Key.DirectionUp -> { sendToSession(sessionId, "\u001b[A"); true }
                        Key.DirectionDown -> { sendToSession(sessionId, "\u001b[B"); true }
                        Key.DirectionRight -> { sendToSession(sessionId, "\u001b[C"); true }
                        Key.DirectionLeft -> { sendToSession(sessionId, "\u001b[D"); true }
                        Key.Backspace -> { sendToSession(sessionId, "\u007f"); true }
                        Key.Enter, Key.NumPadEnter -> { sendToSession(sessionId, "\r"); true }
                        Key.Tab -> { sendToSession(sessionId, "\t"); true }
                        Key.Escape -> { sendToSession(sessionId, "\u001b"); true }
                        // 物理键盘 Ctrl-R：弹出历史搜索，不把 0x12 写进 PTY
                        Key.R -> if (ev.isCtrlPressed) {
                            historyOpen = true
                            true
                        } else false
                        else -> false // 其余按键交给焦点系统/输入框
                    }
                }
        ) {
            // ---- Canvas 渲染：逐格解析 16 字节 Cell 并绘制 ----
            Canvas(Modifier.matchParentSize()) {
                // 引用 tick：泵每读到新输出 tick 自增 -> 重组 -> 本 draw lambda 更新并失效重绘
                @Suppress("UNUSED_VARIABLE") val frameNo = tick
                if (sessionId <= 0L || cols <= 0 || rows <= 0 || buf.isEmpty()) return@Canvas

                val total = ExecutionEngine.totalRows(sessionId)
                val maxOffset = (total - rows).coerceAtLeast(0)
                val offset = scrollOffset.coerceIn(0, maxOffset)
                // 纵向滚动映射：startRow = totalRows - visibleRows - scrollOffset
                val startRow = (total - rows - offset).coerceAtLeast(0)

                val n = ExecutionEngine.copyCells(sessionId, startRow, rows, buf)
                if (n <= 0) return@Canvas

                val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
                val baseline = -paint.ascent() // 行内基线偏移（ascent 为负）

                for (r in 0 until rows) {
                    val rowTop = r * cellH
                    for (c in 0 until cols) {
                        if (!bb.hasRemaining()) break
                        val code = bb.int
                        val fg = bb.int
                        val bg = bb.int
                        val attrs = bb.short.toInt() and 0xFFFF

                        // 空格 / 宽字符 continuation（内核已把 emoji 等合单格）不重复绘制
                        if (code == 0) continue

                        var fgInt = cellColor(fg) ?: DEFAULT_FG
                        var bgInt = cellColor(bg) ?: DEFAULT_BG
                        if (attrs and ATTR_INVERSE != 0) {
                            val t = fgInt; fgInt = bgInt; bgInt = t
                            if (bgInt == DEFAULT_BG) {
                                // 反显且双方皆默认：底用默认前景、字用深色
                                bgInt = DEFAULT_FG
                                fgInt = 0xFF14161A.toInt()
                            }
                        }

                        // 背景（默认透明不填充，透出玻璃底色）
                        if (bgInt != DEFAULT_BG) {
                            drawRect(
                                color = Color(bgInt),
                                topLeft = Offset(c * cellW, rowTop),
                                size = Size(cellW, cellH),
                            )
                        }

                        // 字形属性（bold/italic/underline）
                        paint.color = fgInt
                        paint.isFakeBoldText = attrs and ATTR_BOLD != 0
                        paint.textSkewX = if (attrs and ATTR_ITALIC != 0) -0.25f else 0f
                        paint.isUnderlineText = attrs and ATTR_UNDERLINE != 0

                        // code 为 Unicode 码点（含增补平面），toChars 处理代理对。
                        // P1 修复：内核对非法 UTF-8 序列可能产出越界/代理区码点，
                        // toChars 直接抛 IllegalArgumentException 崩掉渲染线程；
                        // 越界一律回退 U+FFFD 替换符。
                        val text = if (code in 1..Character.MAX_CODE_POINT &&
                            !Character.isSurrogate(code.toChar()) || code > 0xFFFF
                        ) {
                            runCatching { String(Character.toChars(code)) }.getOrDefault("\uFFFD")
                        } else {
                            "\uFFFD"
                        }
                        drawIntoCanvas { it.nativeCanvas.drawText(text, c * cellW, rowTop + baseline, paint) }
                    }
                }
            }

            // OSC 133 分段导航：右上角轻量入口，列出最近标记，点击跳到对应绝对行。
            if (shellMarks.isNotEmpty()) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .background(Color(0x99000000), RoundedCornerShape(8.dp))
                        .clickable { markNavOpen = !markNavOpen }
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = "⌘ ${shellMarks.size} · ${shellMarkLabel(shellMarks.last().kind)}",
                        color = Color.White,
                        fontSize = 11.sp,
                    )
                }
                if (markNavOpen) {
                    val total = ExecutionEngine.totalRows(sessionId)
                    val maxOff = (total - rows).coerceAtLeast(0)
                    Column(
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = 40.dp, end = 8.dp)
                            .background(Color(0xE6000000), RoundedCornerShape(8.dp))
                            .padding(4.dp),
                    ) {
                        shellMarks.takeLast(30).asReversed().forEach { mark ->
                            val exit = mark.exitCode?.let { " · exit $it" } ?: ""
                            Text(
                                text = "${shellMarkLabel(mark.kind)} · 行 ${mark.row + 1}$exit",
                                color = Color.White,
                                fontSize = 12.sp,
                                modifier = Modifier
                                    .clickable {
                                        scrollOffset = (total - rows - mark.row).coerceIn(0, maxOff)
                                        markNavOpen = false
                                    }
                                    .padding(horizontal = 8.dp, vertical = 5.dp),
                            )
                        }
                    }
                }
            }

            // ---- 隐藏受控输入框：捕获软键盘 ----
            // 哨兵机制：value 恒为 1 个零宽字符且光标钉在末尾，
            // 长度减少 => 退格（发 \x7f）；长度增加 => 追加字符逐个发送。
            BasicTextField(
                value = ime,
                onValueChange = { new ->
                    val oldLen = ime.text.length
                    val newLen = new.text.length
                    when {
                        newLen < oldLen -> repeat(oldLen - newLen) { sendToSession(sessionId, "\u007f") }
                        newLen > oldLen -> new.text.substring(oldLen).forEach(::sendChar)
                    }
                    // 立即重置回哨兵，等待下一次输入
                    ime = TextFieldValue(text = IME_SENTINEL, selection = TextRange(IME_SENTINEL.length))
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { sendToSession(sessionId, "\r") }),
                maxLines = 1,
                textStyle = TextStyle(color = Color.Transparent, fontSize = 1.sp),
                modifier = Modifier
                    .size(1.dp)
                    .focusRequester(focusRequester),
            )

            // Ctrl-R 历史面板：只读取本地历史，不联网；选中即回填 PTY 并执行。
            if (historyOpen) {
                HistorySearchSheet(
                    history = remember(ctx, historyOpen) { CommandHistoryStore.allHistory(ctx) },
                    onDismiss = { historyOpen = false },
                    onPick = { cmd ->
                        historyOpen = false
                        keyboard?.hide()
                        sendToSession(sessionId, cmd + "\r")
                    },
                )
            }
        }
    }
}
