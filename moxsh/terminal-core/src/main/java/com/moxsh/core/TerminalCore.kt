package com.moxsh.core

/**
 * 终端内核 JNI 桥接（L3 自研 Rust 内核的 Kotlin 入口）。
 * 对应 terminal-core/cpp/bridge.cpp 转发的 Rust C-ABI（moxsh_*）。
 *
 * 加载顺序：先加载 Rust 内核 cdylib `moxshcore`（内含 C++ 桥接与 NEON 汇编），
 * 再由 bridge.cpp 的 JNI 入口进入 Rust 逻辑。
 *
 * Cell 跨语言二进制布局（小端，每格 16 字节）：
 *   code: u32 (4) | fg: u32 (4) | bg: u32 (4) | attrs: u16 (2)
 * Kotlin 侧用 ByteBuffer.order(LITTLE_ENDIAN) 按此结构读取。
 */
class TerminalCore {

    companion object {
        init {
            System.loadLibrary("moxshcore")
        }

        /** Cell 字节布局：code(4) + fg(4) + bg(4) + attrs(2) = 16 字节。 */
        const val CELL_SIZE = 16

        private val pasteBridge by lazy { TerminalCore() }

        /**
         * 按内核实现包装粘贴文本（?2004）。native 不可用时退化为等价的安全拼接：
         * 剔除文本里的 ESC，防止粘贴内容夹带结束标记或控制序列。
         */
        fun wrapPaste(text: String, enabled: Boolean): ByteArray {
            val bytes = try {
                val buf = ByteArray(text.toByteArray(Charsets.UTF_8).size + 32)
                val n = pasteBridge.nativePasteWrap(text, enabled, buf)
                if (n > 1) buf.copyOf(n - 1) else null
            } catch (_: UnsatisfiedLinkError) {
                null
            }
            if (bytes != null) return bytes
            val clean = text.filter { it != '\u001b' }
            return if (enabled) "\u001b[200~$clean\u001b[201~".toByteArray(Charsets.UTF_8)
            else clean.toByteArray(Charsets.UTF_8)
        }
    }

    external fun nativeOpenPty(cmd: String, cols: Int, rows: Int): Long
    external fun nativePump(sess: Long, buf: ByteArray): Int
    external fun nativeWrite(sess: Long, buf: ByteArray): Int
    external fun nativeResize(sess: Long, cols: Int, rows: Int): Int
    external fun nativeClose(sess: Long)
    external fun nativeSessionExitStatus(sess: Long): Int
    external fun nativeScreenRows(sess: Long): Int
    external fun nativeScreenCols(sess: Long): Int
    external fun nativeTotalRows(sess: Long): Int
    external fun nativeCopyCells(sess: Long, startRow: Int, count: Int, buf: ByteArray): Int
    external fun nativeInputModes(sess: Long): Int
    external fun nativeCwd(sess: Long, buf: ByteArray): Int
    external fun nativeClipboardTake(sess: Long, buf: ByteArray): Int
    external fun nativeHyperlinkAt(sess: Long, absRow: Int, col: Int, buf: ByteArray): Int
    /** 取走一个鼠标事件：int[5]={kind,button,modifiers,col,row}；无事件 null。 */
    external fun nativeTakeMouseEvent(sess: Long): IntArray?
    external fun nativeShellMarkCount(sess: Long): Int
    /** int[4]={kind,exitCode,row,col}；exitCode=Int.MIN_VALUE 表示无退出码。 */
    external fun nativeShellMarkAt(sess: Long, index: Int): IntArray?
    /** 括号粘贴包裹（内核唯一实现），写入 buf，返回所需字节数（含 NUL）。 */
    external fun nativePasteWrap(text: String, enabled: Boolean, buf: ByteArray): Int
    external fun nativeCastStart(sess: Long, path: String): Int
    external fun nativeCastStop(sess: Long): Int
    external fun nativeCastRecording(sess: Long): Int
    external fun nativeInjectOutput(sess: Long, buf: ByteArray): Int

    // ── 插件织物（MFP v1）：外部语言插件进程由 Rust 内核拉起并握手 ──
    /** 创建运行时句柄，失败返回 0；调用方须用 nativeFabricDestroy 释放。 */
    external fun nativeFabricCreate(): Long
    external fun nativeFabricDestroy(rt: Long)
    /** 注册 manifest JSON（附加 packageRoot 注入包根）；返回 0=OK，负数为错误码。 */
    external fun nativeFabricRegister(rt: Long, manifestJson: String): Int
    /** 启动插件进程并握手；返回 0=OK。 */
    external fun nativeFabricEnable(rt: Long, pluginId: String): Int
    /** 逆序撤销贡献并回收进程；返回 0=OK。 */
    external fun nativeFabricDisable(rt: Long, pluginId: String): Int
    /** 调用插件方法，返回 JSON 字符串；失败返回空串。params 可为 null。 */
    external fun nativeFabricInvoke(rt: Long, pluginId: String, method: String, params: String?): String
    /** 列出全部能力插槽的 JSON 数组字符串。 */
    external fun nativeFabricListSlots(rt: Long): String
    /** 解析插槽当前 owner（"bundle.official" 或第三方插件 id）；无实现为空串。 */
    external fun nativeFabricResolveSlot(rt: Long, slotKey: String): String
    /** 按插槽调用当前生效 provider；返回 JSON 字符串，失败为空串。 */
    external fun nativeFabricInvokeSlot(rt: Long, slotKey: String, method: String, params: String?): String

    /** 打开一个终端会话；失败返回 null。 */
    fun open(command: String, cols: Int, rows: Int): Session? {
        val ptr = nativeOpenPty(command, cols, rows)
        return if (ptr != 0L) Session(this, ptr, command, cols, rows) else null
    }

    /** SGR 1006 鼠标事件（内核解码后透传给 App，内核不解释点击意图）。 */
    data class MouseEvent(
        val kind: Int,      // 0=按下 1=抬起 2=移动/滚动
        val button: Int,    // 0=左 1=中 2=右；滚动时为方向
        val modifiers: Int, // 1=Shift 2=Alt 4=Ctrl
        val col: Int,
        val row: Int,
    )

    /** OSC 133 shell 集成标记（App 可做“点命令跳到输出”）。 */
    data class ShellMark(
        val kind: Char,
        val exitCode: Int?,
        val row: Int,
        val col: Int,
    )

    /** 单个终端会话的 Kotlin 句柄（多会话由调用方管理列表）。 */
    class Session(
        private val core: TerminalCore,
        val ptr: Long,
        val command: String,
        var cols: Int,
        var rows: Int,
    ) {
        private val pumpBuf = ByteArray(1 shl 16)

        /** 从 PTY 拉取一次输出并驱动 VT 解析；返回读取字节数（0=EOF，-1=错误）。 */
        fun pump(): Int = core.nativePump(ptr, pumpBuf)

        /** 写入键盘/输入字节，返回写入字节数（-1=错误）。 */
        fun write(data: ByteArray): Int = core.nativeWrite(ptr, data)

        /** 更新窗口尺寸（cols/rows 联动更新）。 */
        fun resize(cols: Int, rows: Int) {
            core.nativeResize(ptr, cols, rows)
            this.cols = cols
            this.rows = rows
        }

        fun close() = core.nativeClose(ptr)

        /**
         * 非阻塞轮询子进程退出状态（WNOHANG 收割）。
         * @return `>=0` 已退出（信号退出为 128+sig）；`-1` 仍在运行；`-2` 空指针。
         * 幂等：收割后重复调用返回同一退出码。
         */
        fun exitStatus(): Int = core.nativeSessionExitStatus(ptr)

        /** 总行数 = 可见行 + 历史回滚行，供滚动视图定位。 */
        val totalRows: Int get() = core.nativeTotalRows(ptr)

        /** 把绝对行 [startRow, startRow+count) 的单元格复制到 out（每行 cols*16 字节）。 */
        fun copyCells(startRow: Int, count: Int, out: ByteArray): Int =
            core.nativeCopyCells(ptr, startRow, count, out)

        // ---- 输入模式 / OSC 数据上报（内核 → UI 输入层）------------------------

        /** 输入模式位掩码（bit0 鼠标 / bit1 SGR / bit2 urxvt / bit3 括号粘贴 / bit4 备用屏）。 */
        fun inputModes(): Int = core.nativeInputModes(ptr)

        /** 程序是否要求鼠标上报（?1000/1002/1003）。UI 据此把点击编码成鼠标序列。 */
        fun wantsMouse(): Boolean = inputModes() and 1 != 0

        /** 程序是否要求括号粘贴（?2004）。UI 粘贴时应用 \x1b[200~...\x1b[201~ 包裹。 */
        fun wantsBracketedPaste(): Boolean = inputModes() and 8 != 0

        /** 读取 OSC 7 上报的当前工作目录（无则空串）。 */
        fun cwd(): String = readStringGetter { core.nativeCwd(ptr, it) }

        /** 取走 OSC 52 请求写入的剪贴板内容（消费语义；无则 null）。 */
        fun takeClipboard(): String? = readStringGetter { core.nativeClipboardTake(ptr, it) }
            .takeIf { it.isNotEmpty() }

        /** OSC 8 超链接命中（绝对行号 + 0 基列号）；无命中返回 null。 */
        fun hyperlinkAt(absRow: Int, col: Int): String? =
            readStringGetter { core.nativeHyperlinkAt(ptr, absRow, col, it) }
                .takeIf { it.isNotEmpty() }

        /** 取走一个已从 PTY 输出解码的鼠标事件（消费语义）；无事件返回 null。 */
        fun takeMouseEvent(): MouseEvent? =
            core.nativeTakeMouseEvent(ptr)?.let { a ->
                if (a.size >= 5) MouseEvent(a[0], a[1], a[2], a[3], a[4]) else null
            }

        /** OSC 133 shell 集成标记（逐条读取，供 UI 做命令/输出分段导航）。 */
        fun shellMarks(): List<ShellMark> {
            val count = core.nativeShellMarkCount(ptr).coerceAtLeast(0)
            return (0 until count).mapNotNull { i ->
                core.nativeShellMarkAt(ptr, i)?.let { a ->
                    if (a.size >= 4) {
                        ShellMark(
                            a[0].toChar(),
                            a[1].takeIf { it != Int.MIN_VALUE },
                            a[2], a[3],
                        )
                    } else null
                }
            }
        }

        /** 开始 / 结束 asciinema v2 录制，返回 0 成功。 */
        fun startCast(path: String): Int = core.nativeCastStart(ptr, path)
        fun stopCast(): Int = core.nativeCastStop(ptr)
        fun castRecording(): Boolean = core.nativeCastRecording(ptr) == 1

        /** 回放：把字节喂给屏幕（不经 PTY），驱动重绘由调用方负责。 */
        fun injectOutput(bytes: ByteArray): Int = core.nativeInjectOutput(ptr, bytes)

        /**
         * 字符串型 native getter 的通用读法：两段式——先小缓冲探测，
         * 若返回 0（无内容或缓冲不足）则用 8KiB 重试一次仍不足则放弃。
         * 取第一个 NUL 以前的字节按 UTF-8 解码。
         */
        private inline fun readStringGetter(get: (ByteArray) -> Int): String {
            val buf = ByteArray(8192)
            val n = get(buf)
            if (n <= 1) return "" // 0/1：仅 NUL 或空
            val len = minOf(n - 1, buf.size)
            return String(buf, 0, len, Charsets.UTF_8)
        }
    }
}
