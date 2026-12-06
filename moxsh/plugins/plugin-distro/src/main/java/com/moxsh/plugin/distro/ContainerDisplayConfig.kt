package com.moxsh.plugin.distro

/**
 * 容器画面显示的连接配置（纯 Kotlin，零 Android / Compose 依赖，便于 JVM 单测）。
 *
 * 用途：把 moxsh-proot 容器内部运行的图形桌面（XFCE / LXQt / KDE / MATE）
 * 以画面形式显示到终端 App 内嵌视图。画面源是容器内的 noVNC 服务
 * （websockify 把 VNC 转成 WebSocket），终端内嵌 WebView 直接打开 vnc.html。
 * 这是画面通道，不是容器管理界面；管理界面由发行版管理 / TUI 控制台负责。
 *
 * 设计约束：
 * - 只连回环地址（127.0.0.1），不把容器画面暴露到局域网，避免未授权访问。
 * - 端口走容器 VNC 配方约定：display 默认 :2 → VNC 5902 → noVNC 36080。
 * - 密码只在内存构造 URL 查询串，不落盘、不打日志。
 */
object ContainerDisplayConfig {
    /** 默认 noVNC 端口（与 recipes/novnc.sh 的 MOX_NOVNC_PORT 一致）。 */
    const val DEFAULT_NOVNC_PORT = 36080

    /** 回环主机：画面只在设备本地显示。 */
    const val LOOPBACK_HOST = "127.0.0.1"

    /** noVNC 页面路径。 */
    const val VNC_PAGE = "vnc.html"

    private val PORT_RE = Regex("^\\d+$")

    /**
     * 构造 noVNC 画面地址。
     * @param port noVNC 端口；null/空用默认值。
     * @param password VNC 密码；非空时作为 autoconnect 的密码参数。
     * @param scale 缩放模式（0 适应 / 1 拉伸 / 2 原尺寸）；非法回落 0。
     */
    fun buildUrl(port: Int?, password: String?, scale: Int = 0): String {
        val p = normalizePort(port)
        val q = ArrayList<String>()
        q.add("autoconnect=1")
        q.add("resize=remote")
        q.add("scale=$scale")
        if (!password.isNullOrEmpty()) {
            q.add("password=" + encodeQuery(password))
        }
        return "http://$LOOPBACK_HOST:$p/$VNC_PAGE?" + q.joinToString("&")
    }

    /** 端口归一：合法 1..65535 用原值，否则回落默认端口。 */
    fun normalizePort(port: Int?): Int = when {
        port == null -> DEFAULT_NOVNC_PORT
        port in 1..65535 -> port
        else -> DEFAULT_NOVNC_PORT
    }

    /** 解析字符串端口（支持环境变量），非法回落默认端口。 */
    fun parsePort(raw: String?): Int {
        if (raw.isNullOrBlank() || !PORT_RE.matches(raw.trim())) return DEFAULT_NOVNC_PORT
        return normalizePort(raw.trim().toIntOrNull())
    }

    /** 最小 query 编码：按 UTF-8 字节转义，避免引入 java.net 依赖。 */
    fun encodeQuery(s: String): String {
        val b = StringBuilder()
        for (byte in s.toByteArray(Charsets.UTF_8)) {
            val v = byte.toInt() and 0xFF
            val c = v.toChar()
            when {
                c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in "-_.~" -> b.append(c)
                c == ' ' -> b.append('+')
                c == '&' -> b.append("%26")
                c == '=' -> b.append("%3D")
                c == '?' -> b.append("%3F")
                c == '#' -> b.append("%23")
                c == '%' -> b.append("%25")
                else -> b.append('%').append(String.format("%02X", v))
            }
        }
        return b.toString()
    }

    /** 断言地址只指向回环，防止被改成本地代理之外的主机。 */
    fun isLoopBackUrl(url: String): Boolean = url.startsWith("http://$LOOPBACK_HOST:")

    /**
     * 把 VNC display 号映射到 noVNC 端口。
     * display :2 → VNC 5902 → noVNC 36080（配方默认 36080，display 变化不自动改桥接端口，
     * 这里只为诊断提示用，返回默认端口值）。
     */
    fun vncPortOfDisplay(display: Int?): Int {
        val d = display ?: 2
        return if (d in 0..99) 5900 + d else 5902
    }
}
